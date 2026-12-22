package org.tegro.yamp.data.download

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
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
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * The cleanup of the local covers (5c-4, docs/phase-5c-download-covers-and-badges.md §6): a file goes when the last row or origin that
 * references its hash goes, at every point a row or an origin can go, and never before; the startup sweep deletes what nobody references
 * and heals a row whose file is gone. Room in memory; the "server" is an OkHttp interceptor; the real [DownloadCleanup] and [CoverSync].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoverCleanupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.cacheDir, "cover-cleanup-test")
    private val tracks = File(context.filesDir, "tracks")
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val anna = AccountId.yandex("301")
    private val boris = AccountId.yandex("302")

    /** The picture behind a URL is the number after `img`: the same number is the same bytes whatever the track in the path. */
    private val server = Interceptor { chain ->
        val picture = Regex("img(\\d+)").find(chain.request().url.toString())?.groupValues?.get(1)?.toInt() ?: 0
        val audio = chain.request().url.toString().contains("files.example")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(200) { (it + picture).toByte() }.toResponseBody((if (audio) "audio/mpeg" else "image/jpeg").toMediaType())).build()
    }

    private val accounts = FakeDownloadAccounts(yandex = listOf(anna, boris))
    private val cache = FakeCache()
    private var now = 10_000_000L
    private var synced = 0

    private lateinit var index: DownloadIndex
    private lateinit var downloads: TrackDownloadManager
    private lateinit var store: CoverStore
    private lateinit var sync: CoverSync
    private lateinit var covers: CoverCleanup
    private lateinit var cleanup: DownloadCleanup
    private val forgotten = mutableSetOf<String>()

    @Before
    fun setUp() {
        dir.deleteRecursively()
        tracks.deleteRecursively()
        index = DownloadIndex({ db.downloads() }, { false })
        val client = OkHttpClient.Builder().addInterceptor(server).build()
        downloads = TrackDownloadManager(context, HttpOnlyClients(client), index = index)
        store = CoverStore(dir, client)
        sync = CoverSync(index, store)
        covers = CoverCleanup(index, store, { forgotten += it }, { synced++ }, { now })
        cleanup = cleanupOf(index, downloads, FakeLikes(), accounts, cache)
        // The index has read the (empty) rows once, as the app's start does
        index.reload()
    }

    @After
    fun tearDown() = db.close()

    private fun url(picture: Int, track: Int = 0) = "https://srv/Items/$track/Images/Primary?fillWidth={px}&img$picture"

    private fun row(id: String, cover: String?, account: AccountId = anna) = StoredTrackEntity(
        "", id, "yandex:track:$id", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 10L, account.value, "Track $id", "Band",
        coverUrl = cover, updatedAt = 1L
    )

    private fun folder(ref: String, account: AccountId = anna) = DownloadHold(account.value, Downloads.FOLDER, ref, "Folder $ref")

    private fun albumHold(ref: String, account: AccountId = anna) = DownloadHold(account.value, Downloads.ALBUM, ref, "Album $ref")

    private suspend fun record(id: String, cover: String?, vararg holds: DownloadHold) = index.recordFile(row(id, cover), holds.toList())

    private suspend fun originOf(hold: DownloadHold) = index.ensureOrigin(hold, null, null)

    private fun files() = dir.list()?.filter { it.endsWith(CoverStore.EXTENSION) }?.sorted().orEmpty()

    private fun hash(picture: Int) = CoverStore.sha256(ByteArray(200) { (it + picture).toByte() })

    private fun has(picture: Int) = store.file(hash(picture)).isFile

    // --- the release at each point of section 6 ---

    @Test
    fun twoFoldersSharingOneImageKeepItUntilTheLastOneGoes() = runBlocking {
        // Jellyfin: every track has its own URL, the picture behind them is the one
        val one = index.ensureOrigin(folder("jellyfin:folder:1"), null, url(1, 11))
        val two = index.ensureOrigin(folder("jellyfin:folder:2"), null, url(1, 22))
        record("1", url(1, 1), folder("jellyfin:folder:1"))
        record("2", url(1, 2), folder("jellyfin:folder:2"))
        sync.run()
        assertEquals("one file for all four references", listOf(hash(1) + ".img"), files())

        cleanup.removeOrigin(anna, one)
        assertEquals("folder 2 still uses it", listOf(hash(1) + ".img"), files())
        assertNotNull(db.downloads().row("2")!!.coverHash)
        assertNull("its tracks went with it", db.downloads().row("1"))

        cleanup.removeOrigin(anna, two)
        assertEquals("the last reference went with the file", emptyList<String>(), files())
        assertTrue("the in-memory index was told", hash(1) in forgotten)
    }

    @Test
    fun anItemsOwnImageGoesAloneWhenItsTracksKeepAnother() = runBlocking {
        val item = index.ensureOrigin(folder("yandex:folder:1"), null, url(5))
        record("1", url(6, 1), folder("yandex:folder:1"))
        sync.run()
        assertEquals(2, files().size)

        index.removeOrigin(item)

        assertTrue("the track still shows its cover", has(6))
        assertFalse("the item's own image is nobody's now", has(5))
    }

    @Test
    fun aTrackThatTookItsItemsHashKeepsTheFileAfterTheItemGoes() = runBlocking {
        // A track with no cover of its own shows its item's (a copy of the hash): removing the item alone does not take the image from it
        val item = index.ensureOrigin(folder("yandex:folder:1"), null, url(5))
        record("1", null, folder("yandex:folder:1"), folder("yandex:folder:2"))
        sync.run()
        assertEquals(hash(5), db.downloads().row("1")!!.coverHash)

        index.removeOrigin(item)
        assertTrue("the row references it", has(5))

        cleanup.removeOrigin(anna, index.originOf(anna, Downloads.FOLDER, "yandex:folder:2")!!.id)
        assertFalse("then nothing does", has(5))
    }

    @Test
    fun absorbingASingleSongReleasesItsOwnImage() = runBlocking {
        val song = DownloadHold(anna.value, Downloads.SONG, "yandex:track:5", "T5")
        index.ensureOrigin(song, null, url(3))
        record("5", url(2), song)
        sync.run()
        assertTrue(has(3) && has(2))

        // The album that has the song, finished: the single-song item is absorbed and goes with its image; the track keeps its own
        index.holdFile("5", null, listOf(albumHold("yandex:album:9")))

        assertNull(index.originOf(anna, Downloads.SONG, "yandex:track:5"))
        assertFalse("the absorbed item's image is released", has(3))
        assertTrue(has(2))
    }

    @Test
    fun signingAnAccountOutReleasesItsImagesAndOnlyThose() = runBlocking {
        index.ensureOrigin(albumHold("yandex:album:1"), null, url(1))
        index.ensureOrigin(albumHold("yandex:album:2", boris), null, url(2))
        record("1", url(1, 1), albumHold("yandex:album:1"))
        record("2", url(2, 2), albumHold("yandex:album:2", boris))
        sync.run()
        assertEquals(2, files().size)

        cleanup.removeAccount(anna)

        assertFalse(has(1))
        assertTrue("boris keeps his", has(2))
        assertNotNull(db.downloads().row("2")!!.coverHash)
    }

    @Test
    fun removeAllLeavesTheFolderEmpty() = runBlocking {
        index.ensureOrigin(albumHold("yandex:album:1"), null, url(1))
        index.ensureOrigin(albumHold("yandex:album:2", boris), null, url(2))
        record("1", url(3, 1), albumHold("yandex:album:1"))
        record("2", url(4, 2), albumHold("yandex:album:2", boris))
        sync.run()
        assertEquals(4, files().size)

        cleanup.removeAll()

        assertEquals(emptyList<String>(), files())
        assertTrue(index.coverRefs.value.isEmpty())
    }

    @Test
    fun anItemsNewCoverReleasesTheOldImage() = runBlocking {
        // 5c-2 left the old file on disk when an origin's cover URL changed: this is its release
        val item = index.ensureOrigin(folder("yandex:folder:1"), null, url(1))
        sync.run()
        assertTrue(has(1))

        index.ensureOrigin(folder("yandex:folder:1"), null, url(2))
        assertFalse("the old one is nobody's after the reset", has(1))
        assertNull(db.downloads().originById(item)!!.coverHash)

        sync.run()
        assertEquals(listOf(hash(2) + ".img"), files())
    }

    @Test
    fun anImplicitLossMovesTheAudioAndReleasesTheDownloadSidesImage() = runBlocking {
        val snapshot = TrackSnapshot("yandex:track:1", "Track 1", "Band", null, url(7, 1))
        assertTrue(
            downloads.downloadTrack(
                "1", "https://files.example/1", StreamQuality("mp3", 320), account = anna, likedBy = listOf(anna), snapshot = snapshot,
                storedKey = "${anna.value}|1|mp3-320"
            )
        )
        sync.run()
        assertTrue(has(7))

        val result = cleanup.unliked(anna, "1")

        assertEquals("the audio moved into the cache", 1, result.moved)
        assertEquals(1, cache.imported.size)
        assertFalse("the DOWNLOAD row is gone, so is its image: a CACHE row never carries one", has(7))
        assertNull(db.downloads().row("1"))
    }

    @Test
    fun aReasonThatCameMeanwhileKeepsTheFile() = runBlocking {
        record("1", url(1, 1), folder("yandex:folder:1"))
        sync.run()

        // The release path asks the rows, not the caller: a hash that is referenced is never deleted
        assertEquals(0, covers.release(listOf(hash(1))))
        assertTrue(has(1))
    }

    @Test
    fun aFileThatIsGoneIsNotAnErrorAndTheRowFindsItsImageAgain() = runBlocking {
        // DownloadIndex.fileMissing: the audio file is not where the row says, the row goes, its image with it
        record("1", url(1, 1), folder("yandex:folder:1"))
        record("2", url(2, 2), folder("yandex:folder:1"))
        sync.run()
        index.reload()

        index.fileMissing("1")
        var waited = 0
        while (has(1) && waited++ < 100) Thread.sleep(50)

        assertFalse(has(1))
        assertTrue("the other row's image stays", has(2))
        assertEquals(0, covers.release(listOf(hash(1))))
    }

    @Test
    fun theBackfillsRowsWithNoFileGoWithTheirImages() = runBlocking {
        record("1", url(1, 1), folder("yandex:folder:1"))
        record("2", url(2, 2), folder("yandex:folder:1"))
        sync.run()
        // Only track 2 has its audio file; row 1's file is gone
        File(tracks, "2.mp3").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(10))

        backfillOf(index, downloads, FakeLikes(), accounts).run()

        assertNull(db.downloads().row("1"))
        assertFalse(has(1))
        assertTrue(has(2))
    }

    @Test
    fun theLeftoversOfAStartAreReleasedToo() = runBlocking {
        // A row nothing holds (a delete cut short): settleLeftovers deletes it, and its image
        db.downloads().upsertRow(row("1", url(1, 1)))
        db.downloads().upsertRow(row("2", url(2, 2)))
        sync.run()
        index.reload()

        cleanup.settleLeftovers()

        assertFalse(has(1))
        assertFalse(has(2))
    }

    @Test
    fun aFileTheDeferredDeleteFinishesLaterIsReleasedThen() = runBlocking {
        record("1", url(1, 1), folder("yandex:folder:1"))
        sync.run()
        val playing = object : PlayingTracks {
            var ids = setOf("1")
            override fun now() = ids
            override val changes = kotlinx.coroutines.flow.emptyFlow<Set<String>>()
        }
        cleanup.playing = playing

        cleanup.removeOrigin(anna, index.originOf(anna, Downloads.FOLDER, "yandex:folder:1")!!.id)
        assertTrue("the player has the track open: the row and the image stay", has(1))

        playing.ids = emptySet()
        cleanup.finishDeferred(playing.ids)

        assertFalse(has(1))
        assertNull(db.downloads().row("1"))
    }

    // --- the sweep ---

    private fun write(name: String, age: Long = 60 * 60 * 1000L): File = File(dir, name).apply {
        dir.mkdirs()
        writeBytes(ByteArray(8) { 1 })
        setLastModified(now - age)
    }

    @Test
    fun theSweepDeletesOrphansAndStaleTempFilesButNotYoungOnesOrReferencedOnes() = runBlocking {
        record("1", url(1, 1), folder("yandex:folder:1"))
        sync.run()
        // The images are older than the sweep's age limit, as after a restart
        store.file(hash(1)).setLastModified(now - 60 * 60 * 1000L)
        val orphan = write("a".repeat(64) + ".img")
        val temp = write("cover123.tmp")
        val youngOrphan = write("b".repeat(64) + ".img", age = 30_000L)
        val youngTemp = write("cover456.tmp", age = 30_000L)

        val result = covers.sweep()

        assertEquals(CoverSweepResult(orphans = 1, temps = 1, cleared = 0), result)
        assertFalse(orphan.exists())
        assertFalse(temp.exists())
        assertTrue("a store may be in flight", youngOrphan.exists())
        assertTrue(youngTemp.exists())
        assertTrue("referenced", has(1))
        assertEquals(0, synced)
    }

    @Test
    fun aRowWhoseFileIsGoneForgetsItsHashAndAsksForARun() = runBlocking {
        index.ensureOrigin(folder("yandex:folder:1"), null, url(1))
        record("1", url(2, 1), folder("yandex:folder:1"))
        record("2", url(1, 2), folder("yandex:folder:1"))
        sync.run()
        store.file(hash(1)).delete()

        val result = covers.sweep()

        assertEquals("the item and the song that share the picture", 2, result.cleared)
        assertNull(db.downloads().row("2")!!.coverHash)
        assertNull(db.downloads().origin(anna.value, Downloads.FOLDER, "yandex:folder:1")!!.coverHash)
        assertNotNull("the rest is as it was", db.downloads().row("1")!!.coverHash)
        assertEquals(1, synced)

        // The next run stores it again
        sync.run()
        assertTrue(has(1))
        assertNotNull(db.downloads().row("2")!!.coverHash)
    }

    @Test
    fun aRunTakesBackAHashWhoseFileWasReleasedBetweenStoreAndWrite() = runBlocking {
        // Picture 1 is found already there (unreferenced); while the batch fetches picture 2 a release deletes it, before the hashes are written
        write(hash(1) + ".img")
        record("1", url(1, 1), folder("yandex:folder:1"))
        record("2", url(2, 2), folder("yandex:folder:1"))
        val racing = CoverStore(
            dir,
            OkHttpClient.Builder().addInterceptor(
                Interceptor { chain ->
                    if (chain.request().url.toString().contains("img2")) store.delete(hash(1))
                    server.intercept(chain)
                }
            ).build()
        )

        val result = CoverSync(index, racing).run()

        assertNull("no hash is left on a file that is not there", db.downloads().row("1")!!.coverHash)
        assertNotNull(db.downloads().row("2")!!.coverHash)
        assertEquals(CoverSyncResult(stored = 1, reused = 1, failed = 1, rows = 1), result)
        assertEquals("the next run does it", 1, CoverSync(index, store).run().stored)
        assertNotNull(db.downloads().row("1")!!.coverHash)
        assertTrue(has(1))
    }
}
