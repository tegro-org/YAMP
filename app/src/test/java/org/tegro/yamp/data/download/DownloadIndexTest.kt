package org.tegro.yamp.data.download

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
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File
import kotlin.random.Random

/**
 * [TrackDownloadManager] reading its sets from the index: its contract is the one it had (the player, the badge, the Jellyfin
 * copy and the cache's sweep ask the same questions), without the folder scan.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadIndexTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tracks = File(context.filesDir, "tracks")
    private val cardRoot = File(context.cacheDir, "fake_card_index")
    private val key = Random(5).nextBytes(32)
    private val anna = AccountId.yandex("301")
    private val home = AccountId.jellyfin("srv1", "u1")

    private val server = Interceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(300) { 9 }.toResponseBody("audio/mpeg".toMediaType())).build()
    }
    private val client = OkHttpClient.Builder().addInterceptor(server).build()
    private var cardMounted = false
    private val db = androidx.room.Room.inMemoryDatabaseBuilder(context, org.tegro.yamp.data.cache.CacheDatabase::class.java)
        .allowMainThreadQueries().build()
    private lateinit var index: DownloadIndex

    @Before
    fun setUp() {
        tracks.deleteRecursively()
        cardRoot.deleteRecursively()
        index = DownloadIndex({ db.downloads() }, { cardMounted })
    }

    @org.junit.After
    fun tearDown() = db.close()

    private fun manager(wantCard: Boolean = false) =
        TrackDownloadManager(context, client, testCard(context, cardRoot.apply { mkdirs() }, key, wantCard), index = index)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "timed out: $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun filesPutThereByHandAreNotDownloadsUntilTheBackfillIndexesThem() = runBlocking {
        tracks.mkdirs()
        File(tracks, "5.mp3").writeBytes(ByteArray(10) { 1 })
        val downloads = manager()
        downloads.refresh()

        assertFalse("no folder scan", downloads.isKnownDownloaded("5"))
        assertEquals(emptySet<String>(), downloads.downloadedTrackIds.value)

        backfillOf(index, downloads, FakeLikes(), FakeDownloadAccounts()).run()
        assertFalse(downloads.isTrackDownloaded("5"))
        assertTrue(File(tracks, "5.mp3").exists())
        val likes = FakeLikes().apply { lists[anna] = listOf("5") }
        backfillOf(index, downloads, likes, FakeDownloadAccounts(yandex = listOf(anna))).run()

        assertTrue(downloads.isKnownDownloaded("5"))
        assertEquals(10L, downloads.cacheSizeBytes.value)
    }

    @Test
    fun aDownloadAppearsInTheSetsTheSizeAndTheQualityTheManagerAnswers() = runBlocking {
        val downloads = manager()

        assertTrue(downloads.downloadTrack("7", "https://x/7", StreamQuality("mp3", 192), account = anna, likedBy = listOf(anna)))

        assertEquals(setOf("7"), downloads.downloadedTrackIds.value)
        assertEquals(300L, downloads.cacheSizeBytes.value)
        assertTrue(downloads.isTrackDownloaded("7"))
        assertEquals(192, downloads.downloadedQuality("7")?.bitrateKbps)
        assertNotNull(downloads.getLocalTrackFile("7"))
    }

    @Test
    fun theOwnersOfAYandexTrackAreEmptyAndThoseOfAJellyfinTrackAreItsFavouritesAccounts() = runBlocking {
        val downloads = manager()
        downloads.downloadTrack("12345", "https://x/1", account = anna, likedBy = listOf(anna))
        downloads.downloadTrack("a1b2c3d4e5f60718293a4b5c6d7e8f90", "https://x/2", owner = home, snapshot = TrackSnapshot("jellyfin@srv1:track:a1b2c3d4e5f60718293a4b5c6d7e8f90", "J", ""))

        assertEquals("the sweep and the same-server rule rely on it", emptySet<String>(), downloads.ownersOf("12345"))
        assertEquals(setOf(home.value), downloads.ownersOf("a1b2c3d4e5f60718293a4b5c6d7e8f90"))
    }

    @Test
    fun theFirstReadWaitsForTheIndexSoAnOfflineStartAfterTheRestartSeesTheFiles() = runBlocking {
        val first = manager()
        first.downloadTrack("7", "https://x/7", StreamQuality("mp3", 192), account = anna, likedBy = listOf(anna))

        // A new process: new manager, the rows are in Room
        val restarted = TrackDownloadManager(context, client, index = DownloadIndex({ db.downloads() }, { cardMounted }))

        assertTrue(restarted.isKnownDownloaded("7"))
        assertEquals(192, restarted.downloadedQuality("7")?.bitrateKbps)
    }

    @Test
    fun aFileThatIsGoneFromItsPlaceStopsCountingAtOnceAndItsInternalRowGoes() = runBlocking {
        val downloads = manager()
        downloads.downloadTrack("7", "https://x/7", account = anna, likedBy = listOf(anna))
        File(tracks, "7.mp3").delete()

        assertNull(downloads.getLocalTrackFile("7"))

        assertFalse("from memory, at once", downloads.isKnownDownloaded("7"))
        waitFor("the row to go") { runBlocking { index.rowsOf(listOf("7")) }.isEmpty() }
    }

    @Test
    fun aCardRowDoesNotCountWhileTheCardIsOutAndComesBackWithIt() = runBlocking {
        cardMounted = true
        val downloads = manager(wantCard = true)
        downloads.downloadTrack("8", "https://x/8", account = anna, likedBy = listOf(anna))
        assertEquals("enc", downloads.getLocalTrackFile("8")!!.extension)
        assertTrue(downloads.isKnownDownloaded("8"))

        cardMounted = false
        downloads.refresh()
        assertFalse("not playable offline, but not forgotten", downloads.isKnownDownloaded("8"))
        assertEquals(0L, downloads.cacheSizeBytes.value)
        assertEquals(1, runBlocking { index.rowsOf(listOf("8")) }.size)

        cardMounted = true
        downloads.refresh()
        assertTrue(downloads.isKnownDownloaded("8"))
    }

    @Test
    fun movingToTheCardAndBackMovesTheRowsLocations() = runBlocking {
        cardMounted = true
        val downloads = manager(wantCard = false)
        downloads.downloadTrack("1", "https://x/1", StreamQuality("mp3", 320), account = anna, likedBy = listOf(anna))

        assertTrue(downloads.moveAll(toCard = true) { _, _ -> })
        assertEquals(Downloads.CARD, runBlocking { index.rowsOf(listOf("1")) }.single().location)
        assertTrue(downloads.isKnownDownloaded("1"))
        assertEquals(320, downloads.downloadedQuality("1")?.bitrateKbps)

        assertTrue(downloads.moveAll(toCard = false) { _, _ -> })
        assertEquals(Downloads.INTERNAL, runBlocking { index.rowsOf(listOf("1")) }.single().location)
    }

    @Test
    fun aMoveTakesThePlayingFileLastAndOnlyAfterItHasLeft() = runBlocking {
        cardMounted = true
        var asked = 0
        var movedBeforeThePlayingOne: List<String>? = null
        val playing = object : PlayingTracks {
            // First the move looks at what is in use; later it waits for the playing track to leave
            override fun now(): Set<String> {
                asked++
                if (asked == 1) return setOf("1")
                // The rows' locations are written in batches; the files themselves are what moved
                movedBeforeThePlayingOne = cardRoot.walkTopDown().filter { it.isFile && it.extension == "enc" }.map { it.nameWithoutExtension }.toList()
                return emptySet()
            }
            override val changes = kotlinx.coroutines.flow.emptyFlow<Set<String>>()
        }
        val downloads = TrackDownloadManager(context, client, testCard(context, cardRoot.apply { mkdirs() }, key, false), index = index, playing = playing)
        downloads.downloadTrack("1", "https://x/1", StreamQuality("mp3", 320), account = anna, likedBy = listOf(anna))
        downloads.downloadTrack("2", "https://x/2", StreamQuality("mp3", 320), account = anna, likedBy = listOf(anna))

        assertTrue(downloads.moveAll(toCard = true) { _, _ -> })

        assertEquals("the other file was already on the card when the playing one was taken", listOf("2"), movedBeforeThePlayingOne)
        assertEquals(setOf("1", "2"), runBlocking { index.rowsOf(listOf("1", "2")) }.filter { it.location == Downloads.CARD }.map { it.trackId }.toSet())
    }

    @Test
    fun theCacheSweepAsksTheIndexAYandexDownloadIsAnyAccountsAndAJellyfinOneItsServers() = runBlocking {
        val downloads = manager()
        downloads.downloadTrack("12345", "https://x/1", account = anna, likedBy = listOf(anna))
        downloads.downloadTrack("a1b2c3d4e5f60718293a4b5c6d7e8f90", "https://x/2", owner = home, snapshot = TrackSnapshot("jellyfin@srv1:track:a1b2c3d4e5f60718293a4b5c6d7e8f90", "J", ""))
        val accounts = FakeDownloadAccounts()
        val startup = DownloadStartup(index, downloads, cleanupOf(index, downloads, FakeLikes(), accounts), backfillOf(index, downloads, FakeLikes(), accounts))

        assertTrue(startup.isDownloadedFor("yandex:999", "12345"))
        assertFalse(startup.isDownloadedFor("yandex:999", "67890"))
        assertTrue(startup.isDownloadedFor(home.value, "a1b2c3d4e5f60718293a4b5c6d7e8f90"))
        assertTrue(startup.isDownloadedFor(AccountId.jellyfin("srv1", "other").value, "a1b2c3d4e5f60718293a4b5c6d7e8f90"))
        assertFalse("another server's item with the same id is another file", startup.isDownloadedFor(AccountId.jellyfin("srv2", "u1").value, "a1b2c3d4e5f60718293a4b5c6d7e8f90"))
    }

    @Test
    fun noConnectionOrAnErrorLeavesNoRow() = runBlocking {
        val broken = TrackDownloadManager(
            context, OkHttpClient.Builder().addInterceptor { throw java.io.IOException("offline") }.build(), index = index
        )

        assertFalse(broken.downloadTrack("7", "https://x/7", account = anna, likedBy = listOf(anna)))

        assertTrue(runBlocking { index.rowsOf(listOf("7")) }.isEmpty())
        assertFalse(broken.isKnownDownloaded("7"))
    }
}
