package org.tegro.yamp.data.download

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * The keep rule and what follows from it (docs/downloads.md): a file stays while an account has a member row for it or a
 * signed-in account likes it; an implicit loss moves Yandex MP3 / AAC and Jellyfin files into the Playback cache and deletes
 * the rest, an explicit removal and a sign-out only delete; a likes list that could not be read keeps the file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadCleanupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tracks = File(context.filesDir, "tracks")
    private val anna = AccountId.yandex("301")
    private val boris = AccountId.yandex("302")
    private val home = AccountId.jellyfin("srv1", "u1")

    private var type = "audio/mpeg"
    private val server = Interceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(200) { (it * 3).toByte() }.toResponseBody(type.toMediaType())).build()
    }

    private val accounts = FakeDownloadAccounts(yandex = listOf(anna, boris), jellyfin = listOf(home))
    private val likes = FakeLikes()
    private val cache = FakeCache()
    private val leaving = mutableSetOf<AccountId>()
    private lateinit var index: DownloadIndex
    private lateinit var downloads: TrackDownloadManager
    private lateinit var cleanup: DownloadCleanup

    @Before
    fun setUp() {
        tracks.deleteRecursively()
        index = inMemoryDownloadIndex(context)
        downloads = TrackDownloadManager(context, HttpOnlyClients(OkHttpClient.Builder().addInterceptor(server).build()), index = index)
        cleanup = cleanupOf(index, downloads, likes, accounts, cache) { it in leaving }
    }

    private fun snapshot(id: String) = TrackSnapshot("yandex:track:$id", "Track $id", "Band")

    /** A Yandex file fetched as MP3 by [by], held by the likes of [likedBy]. */
    private suspend fun yandex(id: String, by: AccountId = anna, likedBy: List<AccountId> = listOf(by), quality: StreamQuality = StreamQuality("mp3", 320)) {
        assertTrue(
            downloads.downloadTrack(
                id, "https://files.example/$id", quality, account = by, likedBy = likedBy, snapshot = snapshot(id),
                storedKey = if (quality.isLossless) null else "${by.value}|$id|${quality.codec}-${quality.bitrateKbps}"
            )
        )
    }

    private fun present(id: String) = File(tracks, "$id.mp3").exists()

    private fun row(id: String) = runBlocking { index.rowsOf(listOf(id)) }.singleOrNull()

    private fun members(account: AccountId, type: String = Downloads.LIKES) = runBlocking {
        index.locked { origin(account.value, type, "")?.let { memberIds(it.id) }.orEmpty() }
    }

    // --- an account that must sign in again (D126) ---

    @Test
    fun whileAnAccountIsLockedNoAutomaticCleanupDeletesAFileAndTheUsersRemovalsStill() = runBlocking {
        yandex("1")
        yandex("2")
        yandex("3", likedBy = emptyList())
        var held = true
        cleanup.held = { held }

        cleanup.unliked(anna, "1")
        cleanup.reconcileLikes(anna, emptyList())
        cleanup.settleLeftovers()

        assertTrue(present("1") && present("2") && present("3"))

        // The user's own Remove works, and takes only what it names: the rows the lock held back stay
        cleanup.removeLikes(anna)
        assertTrue("3 has no member and may be a locked account's", present("3"))

        held = false
        cleanup.settleLeftovers()
        assertFalse(present("1") || present("2") || present("3"))
    }

    // --- a file the player has open (5a-6, step 8) ---

    private class FakePlaying(var ids: Set<String>) : PlayingTracks {
        override fun now() = ids
        override val changes = kotlinx.coroutines.flow.emptyFlow<Set<String>>()
    }

    @Test
    fun aFileThePlayerHasOpenOrIsAboutToOpenIsDeletedOnlyWhenTheTrackLeaves() = runBlocking {
        yandex("1")
        yandex("2")
        val playing = FakePlaying(setOf("1"))
        cleanup.playing = playing

        val result = cleanup.removeAll()

        assertEquals(1, result.deferred)
        assertEquals(1, result.deleted)
        assertTrue("the playing file and its row stay (so a crash finds them as a leftover)", present("1") && row("1") != null)
        assertFalse(present("2"))
        assertEquals(setOf("1"), cleanup.deferredNow())

        playing.ids = emptySet()
        cleanup.finishDeferred()

        assertFalse(present("1"))
        assertNull(row("1"))
        assertEquals(emptySet<String>(), cleanup.deferredNow())
    }

    @Test
    fun aDeferredDeleteDoesNothingWhenSomethingHoldsTheTrackAgainByThen() = runBlocking {
        yandex("1")
        cleanup.playing = FakePlaying(setOf("1"))
        cleanup.removeAll()
        index.ensureOrigin(DownloadHold(anna.value, Downloads.SONG, "yandex:track:1", "T", null), null, null)
            .let { index.addMembers(it, listOf(DownloadTrack("1", "yandex:track:1", "T", "A")), queue = false, requeue = false) }

        cleanup.finishDeferred(emptySet())

        assertTrue("held again: the file stays", present("1"))
    }

    // --- the keep rule ---

    @Test
    fun aFileStaysWhileAnotherAccountHasAMemberRowForIt() = runBlocking {
        yandex("1", likedBy = listOf(anna, boris))

        val result = cleanup.unliked(anna, "1")

        assertEquals(CleanupResult(kept = 1), result)
        assertTrue(present("1"))
        assertEquals(listOf("1"), members(boris))
        assertEquals(emptyList<String>(), members(anna))
        assertTrue("the badge stays", index.isDownloaded("1"))
    }

    @Test
    fun aFileStaysWhileAnotherSignedInAccountLikesItEvenWithNoMemberRow() = runBlocking {
        likes.lists[boris] = listOf("1")
        yandex("1", likedBy = listOf(anna))

        cleanup.unliked(anna, "1")

        assertTrue(present("1"))
        assertEquals("a row with no member, held by a like alone", listOf("1"), index.rowsWithoutMembers().map { it.trackId })
        assertTrue(cache.imported.isEmpty())
    }

    @Test
    fun theLikeOfTheAccountThatRemovesDoesNotCount() = runBlocking {
        likes.lists[anna] = listOf("1")
        yandex("1", likedBy = listOf(anna))

        // A removes its Likes item: its own heart must not keep the file, or the removal would free nothing
        val origin = index.likesOrigin(anna)!!
        cleanup.removeOrigin(anna, origin.id)

        assertFalse(present("1"))
    }

    @Test
    fun aLikesListThatCouldNotBeReadKeepsTheFile() = runBlocking {
        likes.lists[boris] = null
        yandex("1", likedBy = listOf(anna))

        val unlike = cleanup.unliked(anna, "1")
        val signOut = cleanup.removeAccount(anna)

        assertTrue(present("1"))
        assertEquals(1, unlike.kept)
        assertEquals(1, signOut.kept)
        assertTrue(cache.imported.isEmpty())
    }

    @Test
    fun anAccountThatIsLeavingHoldsNothingWithItsLikes() = runBlocking {
        likes.lists[boris] = listOf("1")
        yandex("1", likedBy = listOf(anna))
        leaving += boris

        cleanup.unliked(anna, "1")

        assertFalse(present("1"))
    }

    @Test
    fun aFileThatNothingHoldsIsAnImplicitLossAndMovesIntoTheCacheOfTheAccountThatHeldItLast() = runBlocking {
        yandex("1", by = anna, likedBy = listOf(anna))

        val result = cleanup.unliked(anna, "1")

        assertEquals(CleanupResult(moved = 1), result)
        val moved = cache.imported.single()
        assertEquals(anna.value, moved.account)
        assertEquals("mp3-320", moved.quality)
        assertEquals("1", moved.trackId)
        assertEquals("Track 1", moved.snapshot?.title)
        assertEquals("the same bytes, as the network sent them", 200, moved.bytes.size)
        assertFalse(present("1"))
        assertNull(row("1"))
        assertFalse(index.isDownloaded("1"))
        assertTrue(downloads.getLocalTrackFile("1") == null)
    }

    @Test
    fun aYandexFlacIsDeletedNeverImported() = runBlocking {
        yandex("1", quality = StreamQuality("flac", 1411))
        assertNull("the caller gives no key for a FLAC", row("1")!!.cacheKey)
        // A stream that said MP3 but sent FLAC: the manager does not trust the key either
        type = "audio/flac"
        assertTrue(downloads.downloadTrack("2", "https://files.example/2", StreamQuality("mp3", 320), account = anna, likedBy = listOf(anna), storedKey = "yandex:301|2|mp3-320"))
        assertNull(row("2")!!.cacheKey)

        val first = cleanup.unliked(anna, "1")
        val second = cleanup.unliked(anna, "2")

        assertEquals(CleanupResult(deleted = 1), first)
        assertEquals(CleanupResult(deleted = 1), second)
        assertTrue(cache.imported.isEmpty())
        assertFalse(present("1") || present("2"))
    }

    @Test
    fun theFileIsDeletedWhenTheCacheIsOffTheImportFailsOrTheAccountIsGone() = runBlocking {
        cache.enabled = false
        yandex("1")
        assertEquals(1, cleanup.unliked(anna, "1").deleted)

        cache.enabled = true
        cache.succeeds = false
        yandex("2")
        assertEquals("a failed import deletes", 1, cleanup.unliked(anna, "2").deleted)

        cache.succeeds = true
        yandex("3", by = boris, likedBy = listOf(boris))
        accounts.yandex = listOf(anna)
        assertEquals("not signed in any more: nobody to cache it for", 1, cleanup.unliked(boris, "3").deleted)

        assertTrue(cache.imported.isEmpty())
        assertTrue(listOf("1", "2", "3").none(::present))
    }

    @Test
    fun aJellyfinFileMovesIntoTheCacheUnderItsKey() = runBlocking {
        assertTrue(
            downloads.downloadTrack(
                "jf1", "https://jf.example/a", account = home, owner = home, snapshot = TrackSnapshot("jellyfin@srv1:track:jf1", "Jelly", "Band"),
                storedKey = "${home.value}|jf1|direct"
            )
        )
        assertEquals(setOf(home.value), downloads.ownersOf("jf1"))

        val result = cleanup.unliked(home, "jf1")

        assertEquals(1, result.moved)
        assertEquals("direct", cache.imported.single().quality)
        assertEquals(home.value, cache.imported.single().account)
        assertEquals(emptySet<String>(), downloads.ownersOf("jf1"))
    }

    // --- a Jellyfin favourite holds its file (5b, D110 decision 3) ---

    /**
     * A Jellyfin file no download item holds: fetched for [home], whose likes member row (the favourites download) is taken off, so
     * that only its favourite, read from the mirror, can keep it.
     */
    private suspend fun jellyfinFile(id: String) {
        assertTrue(
            downloads.downloadTrack(
                id, "https://jf.example/$id", account = home, owner = home,
                snapshot = TrackSnapshot("jellyfin@srv1:track:$id", "Jelly $id", "Band"), storedKey = "${home.value}|$id|direct"
            )
        )
        index.removeLike(home, id)
        assertTrue("held by nothing but a favourite", index.rowsWithoutMembers().any { it.trackId == id })
    }

    @Test
    fun aFavouritedJellyfinTrackKeepsItsFile() = runBlocking {
        jellyfinFile("jf1")
        likes.lists[home] = listOf("jf1")

        val result = cleanup.settleTrack("jf1")

        assertEquals(CleanupResult(kept = 1), result)
        assertTrue(present("jf1"))
        assertTrue(cache.imported.isEmpty())

        // Control: the same file with no favourite is let go
        likes.lists[home] = emptyList()
        assertEquals(1, cleanup.settleTrack("jf1").moved)
    }

    @Test
    fun anUnfavouriteReleasesItAsAnUnlikeDoes() = runBlocking {
        jellyfinFile("jf1")
        likes.lists[home] = listOf("jf1")
        assertEquals(CleanupResult(kept = 1), cleanup.settleTrack("jf1"))

        // The heart tap: the mirror no longer has it, and the same path as Yandex's unlike runs
        likes.lists[home] = emptyList()
        val result = cleanup.unliked(home, "jf1")

        assertEquals(1, result.moved)
        assertFalse(present("jf1"))
        assertEquals(home.value, cache.imported.single().account)
    }

    @Test
    fun theFavouriteOfAnotherJellyfinAccountStillHoldsTheFile() = runBlocking {
        val partner = AccountId.jellyfin("srv1", "u2")
        accounts.jellyfin = listOf(home, partner)
        jellyfinFile("jf1")
        likes.lists[home] = emptyList()
        likes.lists[partner] = listOf("jf1")

        assertEquals(CleanupResult(kept = 1), cleanup.unliked(home, "jf1"))
        assertTrue(present("jf1"))

        likes.lists[partner] = emptyList()
        assertEquals(1, cleanup.settleTrack("jf1").moved)
    }

    @Test
    fun aFileAlsoHeldByADownloadMemberStaysWhenTheFavouriteGoes() = runBlocking {
        jellyfinFile("jf1")
        index.ensureOrigin(DownloadHold(home.value, Downloads.SONG, "jellyfin@srv1:track:jf1", "T", null), null, null)
            .let { index.addMembers(it, listOf(DownloadTrack("jf1", "jellyfin@srv1:track:jf1", "T", "A")), queue = false, requeue = false) }
        likes.lists[home] = emptyList()

        val result = cleanup.unliked(home, "jf1")

        assertEquals(CleanupResult(kept = 1), result)
        assertTrue(present("jf1"))
    }

    @Test
    fun anUnreadableFavouriteMirrorReleasesNothingNotEvenAYandexFile() = runBlocking {
        jellyfinFile("jf1")
        yandex("1")
        likes.lists[home] = null

        assertEquals("the mirror was never read: it may hold it", CleanupResult(kept = 1), cleanup.settleTrack("jf1"))
        assertEquals(CleanupResult(kept = 1), cleanup.unliked(anna, "1"))

        assertTrue(present("jf1") && present("1"))
        assertTrue(cache.imported.isEmpty())

        // Once it can be read, the rule applies again
        likes.lists[home] = emptyList()
        val result = cleanup.settleTrack("jf1")
        assertEquals(result.toString(), 1, result.moved)
    }

    // --- explicit removal, sign-out, «Remove all», «Очистить» ---

    @Test
    fun anExplicitRemovalDeletesAndNeverImports() = runBlocking {
        yandex("1")
        yandex("2", likedBy = listOf(anna, boris))
        val origin = index.likesOrigin(anna)!!

        val result = cleanup.removeOrigin(anna, origin.id)

        assertEquals(CleanupResult(deleted = 1), result)
        assertFalse(present("1"))
        assertTrue("held by B's likes download", present("2"))
        assertTrue(cache.imported.isEmpty())
    }

    @Test
    fun aSignOutDeletesWhatNoOtherAccountHoldsOrLikesAndNeverImports() = runBlocking {
        likes.lists[boris] = listOf("3")
        yandex("1", likedBy = listOf(anna))
        yandex("2", likedBy = listOf(anna, boris))
        yandex("3", likedBy = listOf(anna))
        leaving += anna

        val result = cleanup.removeAccount(anna)

        assertEquals(CleanupResult(kept = 1, deleted = 1), result)
        assertFalse(present("1"))
        assertTrue("B has a member row for it", present("2"))
        assertTrue("B likes it", present("3"))
        assertTrue(cache.imported.isEmpty())
        assertEquals(listOf(boris.value), runBlocking { index.locked { origins() } }.map { it.account })
    }

    @Test
    fun aSignOutOfAJellyfinAccountKeepsWhatAnotherUserOfTheServerSaved() = runBlocking {
        val partner = AccountId.jellyfin("srv1", "u2")
        accounts.jellyfin = listOf(home, partner)
        downloads.downloadTrack("shared", "https://jf.example/a", owner = home, snapshot = TrackSnapshot("jellyfin@srv1:track:shared", "S", ""), account = home)
        downloads.downloadTrack("shared", "https://jf.example/a", owner = partner, account = partner)
        downloads.downloadTrack("mine", "https://jf.example/b", owner = home, snapshot = TrackSnapshot("jellyfin@srv1:track:mine", "M", ""), account = home)
        accounts.jellyfin = listOf(partner)

        cleanup.removeAccount(home)

        assertFalse(present("mine"))
        assertTrue(present("shared"))
        assertEquals(setOf(partner.value), downloads.ownersOf("shared"))
    }

    @Test
    fun removeAllDeletesEveryFileWhateverLikesOrOriginsHoldIt() = runBlocking {
        likes.lists[boris] = listOf("1", "2")
        yandex("1", likedBy = listOf(anna, boris))
        yandex("2", likedBy = listOf(anna))

        cleanup.removeAll()

        assertFalse(present("1"))
        assertFalse(present("2"))
        assertEquals(emptySet<String>(), index.downloadedIds.value)
        assertEquals(0L, index.sizeBytes.value)
        assertTrue(runBlocking { index.locked { origins() } }.isEmpty())
    }

    @Test
    fun clearingTheLikesDownloadKeepsWhatAnotherAccountLikes() = runBlocking {
        likes.lists[boris] = listOf("2")
        yandex("1", likedBy = listOf(anna))
        yandex("2", likedBy = listOf(anna))

        cleanup.removeLikes(anna)

        assertFalse(present("1"))
        assertTrue(present("2"))
        assertTrue(cache.imported.isEmpty())
    }

    // --- likes reconcile ---

    @Test
    fun aFreshLikesListTakesOnlyWhatIsNoLongerLikedOutOfTheLikesDownloadAndNeverAddsOrTouchesManualMembers() = runBlocking {
        yandex("1")
        yandex("2")
        yandex("3")
        // The single song of 3 that the user downloaded beside the likes
        index.locked {
            val song = ensureOrigin(DownloadHold(anna.value, Downloads.SONG, "yandex:track:3", "Track 3"), null, null, 1L)
            setMembers(song, listOf(DownloadTrack("3", "yandex:track:3", "Track 3")), 2L, queue = false)
        }

        val result = cleanup.reconcileLikes(anna, listOf(DownloadTrack("1", "yandex:track:1", "Track 1"), DownloadTrack("9", "yandex:track:9", "Track 9")))

        assertEquals(listOf("1"), members(anna))
        assertFalse("unliked elsewhere: an implicit loss", present("2"))
        assertEquals(listOf("2"), cache.imported.map { it.trackId })
        assertTrue("held by a single song of its own", present("3"))
        assertNull("a new like is not added: the fetch does that", row("9"))
        assertEquals(1, result.moved)
    }

    // --- leftovers at startup ---

    @Test
    fun aLeftoverRowWithNoMemberAndNoLikeIsAnImplicitLossAtStartup() = runBlocking {
        yandex("1")
        yandex("2")
        // A removal cut short: the member went, the file and the row did not
        index.removeLike(anna, "1")
        index.removeLike(anna, "2")
        likes.lists[boris] = listOf("2")

        val result = cleanup.settleLeftovers()

        assertEquals(CleanupResult(kept = 1, moved = 1), result)
        assertFalse(present("1"))
        assertEquals(listOf("1"), cache.imported.map { it.trackId })
        assertTrue("liked by B", present("2"))
    }

    @Test
    fun aQueuedRowNothingWantsGoesAndNothingIsFetchedForIt() = runBlocking {
        index.locked {
            val album = ensureOrigin(DownloadHold(anna.value, Downloads.ALBUM, "yandex:album:5", "Album"), null, null, 1L)
            setMembers(album, listOf(DownloadTrack("5", "yandex:track:5", "Five")), 2L, queue = true)
            removeOrigin(album)
        }
        assertNotNull(row("5"))

        cleanup.settleLeftovers()

        assertNull(row("5"))
    }

    @Test
    fun aCleanupKilledBetweenTheCacheAndTheDeleteFinishesAtTheNextStartWithoutDuplicates() = runBlocking {
        yandex("1")
        index.removeLike(anna, "1")
        var killOnce = true
        val files = object : DownloadFiles {
            override suspend fun delete(trackId: String) {
                if (killOnce) {
                    killOnce = false
                    error("killed")
                }
                downloads.deleteFiles(trackId)
            }

            override fun plain(trackId: String) = downloads.plainFile(trackId)
        }
        val fragile = DownloadCleanup(index, files, cache, likes, accounts) { false }

        assertTrue(runCatching { fragile.settleLeftovers() }.isFailure)
        assertTrue("the file and its row wait", present("1") && row("1") != null)

        fragile.settleLeftovers()

        assertFalse(present("1"))
        assertNull(row("1"))
        assertEquals("moved again, one entry", listOf("1", "1"), cache.imported.map { it.trackId })
    }

    // --- what the manager records ---

    @Test
    fun aFileThatWasThereAlreadyOnlyGainsTheAccountsReasonAndKeepsItsBytesAndKey() = runBlocking {
        yandex("1", by = anna, likedBy = listOf(anna))
        val before = row("1")!!

        // B likes it too: the already downloaded file is not fetched again
        type = "audio/flac"
        assertTrue(downloads.downloadTrack("1", "https://files.example/1", StreamQuality("flac", 1411), account = boris, likedBy = listOf(boris), storedKey = "yandex:302|1|flac-1411"))

        val after = row("1")!!
        assertEquals(before.bytes, after.bytes)
        assertEquals(before.cacheKey, after.cacheKey)
        assertEquals(listOf("1"), members(boris))
        assertArrayEquals(ByteArray(200) { (it * 3).toByte() }, File(tracks, "1.mp3").readBytes())
    }

    @Test
    fun aFailedFetchLeavesNoRowAndNoMember() = runBlocking {
        val failing = TrackDownloadManager(
            context, HttpOnlyClients(OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(500).message("").body("".toResponseBody()).build()
            }.build()),
            index = index
        )

        assertFalse(failing.downloadTrack("1", "https://files.example/1", account = anna, likedBy = listOf(anna)))

        assertNull(row("1"))
        assertEquals(emptyList<String>(), members(anna))
    }
}
