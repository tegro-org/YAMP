package org.tegro.yamp.data.download

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File
import kotlin.random.Random

/**
 * The backfill on the b431 layout (files, `.quality` and `.owner` sidecars): the same set is reported, every liked file
 * joins its account's likes download, orphans get a row with no member for the startup cleanup to decide, and a run that
 * is killed or repeated duplicates and loses nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadIndexBackfillTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tracks = File(context.filesDir, "tracks")
    private val cardRoot = File(context.cacheDir, "fake_card_backfill")
    private val key = Random(3).nextBytes(32)

    private val anna = AccountId.yandex("301")
    private val boris = AccountId.yandex("302")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val partner = AccountId.jellyfin("srv1", "u2")

    private val accounts = FakeDownloadAccounts(yandex = listOf(anna, boris), jellyfin = listOf(home, partner))
    private val likes = FakeLikes()
    private lateinit var index: DownloadIndex
    private lateinit var downloads: TrackDownloadManager

    @Before
    fun setUp() {
        tracks.deleteRecursively()
        cardRoot.deleteRecursively()
        likes.lists[anna] = listOf("1", "3")
        likes.lists[boris] = listOf("2", "3")
        build(cardPresent = false)
    }

    private fun build(cardPresent: Boolean) {
        index = inMemoryDownloadIndex(context) { cardPresent }
        downloads = managerOver(index, cardPresent)
    }

    private val server = okhttp3.Interceptor { chain ->
        okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(64) { 5 }.toResponseBody("audio/mpeg".toMediaTypeOrNull())).build()
    }

    private fun managerOver(index: DownloadIndex, cardPresent: Boolean) = TrackDownloadManager(
        context, HttpOnlyClients(OkHttpClient.Builder().addInterceptor(server).build()),
        if (cardPresent) testCard(context, cardRoot.apply { mkdirs() }, key) else CardStorage(context, kotlinx.coroutines.flow.flowOf(true), { key }, { null }),
        index = index
    )

    private fun file(id: String, quality: String? = null, owner: String? = null, bytes: Int = 64) {
        tracks.mkdirs()
        File(tracks, "$id.mp3").writeBytes(ByteArray(bytes) { 7 })
        quality?.let { File(tracks, "$id.quality").writeText(it) }
        owner?.let { File(tracks, "$id.owner").writeText(it) }
    }

    private fun backfill(snapshots: Map<String, TrackSnapshot> = emptyMap()) = backfillOf(index, downloads, likes, accounts, snapshots)

    private fun rows() = runBlocking { index.locked { downloadRows() } }.associateBy { it.trackId }

    private fun members(account: AccountId, type: String = Downloads.LIKES) = runBlocking {
        index.locked { origin(account.value, type, "")?.let { memberIds(it.id) }.orEmpty() }
    }

    private fun run(b: DownloadIndexBackfill = backfill()) = runBlocking { b.run() }

    @Test
    fun aYandexFileJoinsTheLikesDownloadOfEveryAccountThatLikesItAndAnOrphanHasNoMember() {
        file("1", "mp3:320")
        file("2", "aac:192")
        file("3", "flac:1411", bytes = 90)
        file("9", "mp3:128")

        val result = run()

        assertEquals(BackfillResult(seen = 4, adopted = 4, liked = 3, orphans = 1), result)
        assertEquals(listOf("1", "3"), members(anna))
        assertEquals(listOf("3", "2").sorted(), members(boris).sorted())
        assertEquals(setOf("1", "2", "3", "9"), index.downloadedIds.value)
        assertEquals(64L + 64L + 90L + 64L, index.sizeBytes.value)
        assertEquals("the orphan is held by nobody", listOf("9"), runBlocking { index.rowsWithoutMembers() }.map { it.trackId })
        assertEquals("fetched through the first account that likes it", anna.value, rows().getValue("3").fetchAccount)
    }

    @Test
    fun theMp3AndAacFilesMayMoveIntoTheCacheLaterAndNoFlacOrUnknownQualityEver() {
        file("1", "mp3:320")
        file("2", "aac:192")
        file("3", "flac:1411")
        file("9")

        run()

        assertEquals("yandex:301|1|mp3-320", rows().getValue("1").cacheKey)
        assertEquals("yandex:302|2|aac-192", rows().getValue("2").cacheKey)
        assertNull("a Yandex FLAC is never imported", rows().getValue("3").cacheKey)
        assertNull("no sidecar, no key", rows().getValue("9").cacheKey)
        assertEquals("the sidecars stay for the player", Downloads.INTERNAL, rows().getValue("1").location)
        assertEquals(320, downloads.downloadedQuality("1")?.bitrateKbps)
        assertTrue(downloads.downloadedQuality("3")!!.isLossless)
        assertNull(downloads.downloadedQuality("9"))
    }

    @Test
    fun aFileTakesItsTitleFromTheCachedListsAndOtherwiseItsId() {
        file("1", "mp3:320")
        file("2", "mp3:320")

        run(backfill(mapOf("1" to TrackSnapshot("yandex:track:1", "One", "Band", "Album", "cover/%%", 1000L))))

        assertEquals("One", rows().getValue("1").title)
        assertEquals("Album", rows().getValue("1").album)
        assertEquals("2", rows().getValue("2").title)
        assertEquals("yandex:track:2", rows().getValue("2").ref)
    }

    @Test
    fun aJellyfinFileJoinsTheFavouritesOfEverySignedInOwnerAndItsOwnerSidecarGoes() {
        file("a1b2c3d4e5f60718293a4b5c6d7e8f90", owner = "${home.value}\n${partner.value}\njellyfin:gone/u9")
        file("0f9e8d7c6b5a49382716f5e4d3c2b1a0", owner = home.value)
        file("ffeeddccbbaa99887766554433221100")

        val result = run()

        assertEquals(3, result.adopted)
        assertEquals(setOf("a1b2c3d4e5f60718293a4b5c6d7e8f90", "0f9e8d7c6b5a49382716f5e4d3c2b1a0"), members(home, Downloads.FAVOURITES).toSet())
        assertEquals(setOf("a1b2c3d4e5f60718293a4b5c6d7e8f90"), members(partner, Downloads.FAVOURITES).toSet())
        assertEquals(setOf(home.value, partner.value), downloads.ownersOf("a1b2c3d4e5f60718293a4b5c6d7e8f90"))
        assertEquals("a file with no owner is an orphan", listOf("ffeeddccbbaa99887766554433221100"), runBlocking { index.rowsWithoutMembers() }.map { it.trackId })
        assertEquals("jellyfin@srv1:track:a1b2c3d4e5f60718293a4b5c6d7e8f90", rows().getValue("a1b2c3d4e5f60718293a4b5c6d7e8f90").ref)
        assertNull("a Jellyfin file of an older build is not importable", rows().getValue("0f9e8d7c6b5a49382716f5e4d3c2b1a0").cacheKey)
        assertTrue("the sidecar is read once, then gone", tracks.list().orEmpty().none { it.endsWith(".owner") })
    }

    @Test
    fun runningAgainAddsNothingAndChangesNothing() {
        file("1", "mp3:320")
        file("3", "flac:1411")
        file("9", "mp3:128")
        run()
        val before = rows()
        val membersBefore = members(anna) to members(boris)

        val second = run()

        assertEquals(BackfillResult(), second)
        assertEquals(before, rows())
        assertEquals(membersBefore, members(anna) to members(boris))
        assertEquals(2, runBlocking { index.locked { origins() } }.size)
    }

    @Test
    fun aRunKilledBeforeItWroteAnythingLeavesNothingAndTheNextOneDoesItAll() {
        file("1", "mp3:320")
        file("9")

        val killed = DownloadIndexBackfill(index, downloads::folders, downloads::qualityIn, { emptyList() }, {}, likes, accounts, { error("killed") })
        assertTrue(runCatching { runBlocking { killed.run() } }.isFailure)

        assertTrue("nothing half written", rows().isEmpty())
        assertEquals(2, run().adopted)
        assertEquals(listOf("1"), members(anna))
    }

    @Test
    fun aRunKilledAfterTheWriteAndBeforeTheOwnerSidecarWentFinishesTheNextTime() {
        file("a1b2c3d4e5f60718293a4b5c6d7e8f90", owner = home.value)
        val killed = DownloadIndexBackfill(
            index, downloads::folders, downloads::qualityIn,
            { id -> File(tracks, "$id.owner").readLines() }, { error("killed") }, likes, accounts, { emptyMap() }
        )

        assertTrue(runCatching { runBlocking { killed.run() } }.isFailure)
        assertEquals("the row and its member are in", listOf("a1b2c3d4e5f60718293a4b5c6d7e8f90"), members(home, Downloads.FAVOURITES))
        assertTrue(File(tracks, "a1b2c3d4e5f60718293a4b5c6d7e8f90.owner").exists())

        assertEquals("no duplicate", 0, run().adopted)
        assertEquals(listOf("a1b2c3d4e5f60718293a4b5c6d7e8f90"), members(home, Downloads.FAVOURITES))
        assertFalse(File(tracks, "a1b2c3d4e5f60718293a4b5c6d7e8f90.owner").exists())
    }

    @Test
    fun aLikesListThatCannotBeReadDefersTheWholePass() {
        file("1", "mp3:320")
        file("9")
        likes.lists[boris] = null

        val deferred = run()

        assertTrue(deferred.deferred)
        assertTrue("nothing is decided, so nothing is written", rows().isEmpty())

        likes.lists[boris] = listOf("2", "3")
        assertEquals(2, run().adopted)
    }

    @Test
    fun anAccountWhoseSavedLikesAreMissingGetsNoSpecialTreatment() {
        likes.lists.remove(anna)
        file("1", "mp3:320")

        run()

        assertEquals("accepted risk: its file is an orphan", listOf("1"), runBlocking { index.rowsWithoutMembers() }.map { it.trackId })
    }

    @Test
    fun noFilesMeansNoLikesAreReadAndNothingChanges() {
        var asked = 0
        val counting = LikesReader { asked++; LikesRead.Ok(emptySet()) }

        val result = runBlocking { backfillOf(index, downloads, counting, accounts).run() }

        assertEquals(BackfillResult(), result)
        assertEquals(0, asked)
        assertEquals(emptySet<String>(), index.downloadedIds.value)
    }

    @Test
    fun cardFilesAreIndexedWhenTheCardIsInAndNotLostWhenItIsOut() {
        // b431 wrote a file to the card; its index did not exist
        build(cardPresent = true)
        assertTrue(runBlocking { downloads.downloadTrack("1", "https://example.com/1", TrackPreloadManager.StreamQuality("mp3", 320), account = org.tegro.yamp.domain.account.AccountId.yandex("1")) })
        val onCard = downloads.getLocalTrackFile("1")!!
        assertEquals("enc", onCard.extension)

        // The card is out at the first start: the internal file is indexed, the card file is left alone
        build(cardPresent = false)
        file("2", "mp3:128")
        assertEquals(1, run().adopted)
        assertEquals(setOf("2"), index.downloadedIds.value)
        assertTrue("not touched", onCard.exists())

        // The card is back (a later start): its file is indexed too, as a card row, playable again
        index = inMemoryDownloadIndex(context) { true }
        downloads = managerOver(index, cardPresent = true)
        likes.lists[anna] = listOf("1")
        val again = run()
        assertEquals(2, again.adopted)
        assertEquals(Downloads.CARD, rows().getValue("1").location)
        assertEquals(setOf("1", "2"), index.downloadedIds.value)
        assertEquals(listOf("1"), members(anna))
        assertEquals(320, downloads.downloadedQuality("1")?.bitrateKbps)
    }

    @Test
    fun aRowWithoutItsFileGoesAndOneForAMovedFileFollowsIt() {
        file("1", "mp3:320")
        file("2", "mp3:320")
        run()
        File(tracks, "1.mp3").delete()

        run()

        assertEquals(setOf("2"), rows().keys)
        assertEquals(setOf("2"), index.downloadedIds.value)
    }
}
