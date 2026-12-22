package org.tegro.yamp.data.download

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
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
import org.tegro.yamp.presentation.catalog.downloadedCountOf
import java.io.File

/**
 * What an account has downloaded, for its offline mix (docs/downloads.md): the songs of every item of the account and its liked songs
 * that have a file, nothing of another account's; the Library row counts what the Downloaded page lists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OfflineDownloadsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tracks = File(context.filesDir, "tracks")
    private val anna = AccountId.yandex("301")
    private val boris = AccountId.yandex("302")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val sam = AccountId.jellyfin("srv1", "u2")
    private val likes = FakeLikes()
    private lateinit var index: DownloadIndex
    private lateinit var downloads: TrackDownloadManager
    private lateinit var offline: IndexOfflineDownloads

    private val server = Interceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(200) { 7 }.toResponseBody("audio/mpeg".toMediaType())).build()
    }

    @Before
    fun setUp() {
        tracks.deleteRecursively()
        index = inMemoryDownloadIndex(context)
        downloads = TrackDownloadManager(context, HttpOnlyClients(OkHttpClient.Builder().addInterceptor(server).build()), index = index)
        offline = IndexOfflineDownloads(index, likes, FakeDownloadAccounts(yandex = listOf(anna, boris), jellyfin = listOf(home, sam)), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
    }

    private fun snapshot(id: String, ref: String = "yandex:track:$id") = TrackSnapshot(ref, "Track $id", "Band")

    /** A file on the device, held by the likes of [likedBy] (none: by nothing yet). */
    private suspend fun file(id: String, by: AccountId = anna, likedBy: List<AccountId> = emptyList(), ref: String = "yandex:track:$id") {
        assertTrue(downloads.downloadTrack(id, "https://files.example/$id", StreamQuality("mp3", 320), account = by, likedBy = likedBy, snapshot = snapshot(id, ref)))
    }

    /** [ids] join an item of [account] (a single song, an album...). */
    private suspend fun item(account: AccountId, type: String, itemRef: String, vararg ids: String) {
        index.locked {
            val origin = ensureOrigin(DownloadHold(account.value, type, itemRef, itemRef), null, null, 1L)
            addMembers(origin, ids.map { DownloadTrack(it, "yandex:track:$it", "Track $it") }, 2L, queue = false)
        }
        index.changed()
    }

    @Test
    fun anAccountsDownloadsAreTheSongsOfItsItemsAndItsLikedSongsThatHaveAFileNothingOfAnothersAccount() = runBlocking {
        file("1", anna) // a single song of anna's
        file("2", anna) // held by an album of anna's
        file("3", boris) // boris's
        file("4", anna) // liked by anna, kept by the like alone: no item of its own
        file("5", boris) // liked by anna too, but boris's file
        item(anna, Downloads.SONG, "yandex:track:1", "1")
        item(anna, Downloads.ALBUM, "yandex:album:9", "2")
        item(boris, Downloads.ALBUM, "yandex:album:8", "3", "5")
        likes.lists[anna] = listOf("4", "5", "99")

        offline.refresh(anna)
        offline.refresh(boris)

        assertEquals(setOf("1", "2", "4", "5"), offline.idsOf(anna))
        assertEquals("a like of anna's holds a file of boris's: it is anna's download too, as on her page", setOf("3", "5"), offline.idsOf(boris))
        assertEquals("the rows of the account's tracks, a snapshot each", setOf("1", "2", "4", "5"), offline.tracksOf(anna).map { it.ref.id }.toSet())
        assertEquals("Track 4", offline.tracksOf(anna).first { it.ref.id == "4" }.title)
    }

    @Test
    fun aSongThatIsNotOnTheDeviceYetIsNotADownloadAndALikeOfAFileNotThereIsNothing() = runBlocking {
        file("1", anna)
        item(anna, Downloads.SONG, "yandex:track:1", "1")
        // A queued member with no file, and a like of a track that was never fetched
        index.locked {
            val origin = ensureOrigin(DownloadHold(anna.value, Downloads.ALBUM, "yandex:album:9", "Album"), null, null, 1L)
            setMembers(origin, listOf(DownloadTrack("2", "yandex:track:2", "Track 2")), 2L, queue = true)
        }
        index.changed()
        likes.lists[anna] = listOf("77")

        assertEquals(setOf("1"), offline.tracksOf(anna).map { it.ref.id }.toSet())
    }

    @Test
    fun twoUsersOfOneServerStayApartAndAJellyfinFavouriteIsNotReadFromTheLikes() = runBlocking {
        file("j1", home, ref = "jellyfin@srv1:track:j1")
        file("j2", sam, ref = "jellyfin@srv1:track:j2")
        item(home, Downloads.FAVOURITES, "", "j1")
        item(sam, Downloads.ALBUM, "jellyfin@srv1:album:a", "j2")
        // A likes list is a Yandex thing: nothing of it is asked for a Jellyfin account
        likes.lists[home] = listOf("j2")

        assertEquals(setOf("j1"), offline.tracksOf(home).map { it.ref.id }.toSet())
        assertEquals(setOf("j2"), offline.tracksOf(sam).map { it.ref.id }.toSet())
    }

    @Test
    fun aLikesListThatCannotBeReadChangesNothingAndNoAccountHasSomethingByDefault() = runBlocking {
        file("4", anna)
        likes.lists[anna] = listOf("4")
        offline.refresh(anna)
        assertEquals(setOf("4"), offline.idsOf(anna))

        likes.lists[anna] = null // unreadable now
        offline.refresh(anna)
        assertEquals("what was known stays", setOf("4"), offline.idsOf(anna))
        assertEquals(emptySet<String>(), offline.idsOf(boris))
        assertEquals(emptyList<String>(), offline.tracksOf(boris).map { it.ref.id })
    }

    @Test
    fun theLibraryRowCountsTheLikesWithAFileAndTheSongsOfTheItemsEachOnce() = runBlocking {
        file("1", anna)
        file("2", anna)
        file("3", anna)
        item(anna, Downloads.SONG, "yandex:track:1", "1")
        item(anna, Downloads.ALBUM, "yandex:album:9", "2", "3")
        // Liked: 2 (also in the album) and 3, and one with no file

        val saved = downloads.downloadedTrackIds.value
        assertEquals(setOf("1", "2", "3"), downloads.itemTracksOf(anna.value))
        assertEquals("as the page: likes ∩ files ∪ items, each once", 3, downloadedCountOf(listOf("2", "3", "99"), saved, downloads.itemTracksOf(anna.value)))
        assertEquals("with no likes at all it is still the items", 3, downloadedCountOf(emptyList(), saved, downloads.itemTracksOf(anna.value)))
        assertEquals("another account has none of them", 0, downloadedCountOf(emptyList(), saved, downloads.itemTracksOf(boris.value)))
        assertEquals("a liked song with a file counts without any item", 1, downloadedCountOf(listOf("1"), saved, emptySet()))
    }
}
