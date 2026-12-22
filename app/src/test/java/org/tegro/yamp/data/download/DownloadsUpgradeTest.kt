package org.tegro.yamp.data.download

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * The upgrade from b431 with real downloads (docs/downloads.md, regression case 11), simulated: the b431 layout on disk
 * (`files/tracks/<id>.mp3` with `.quality` and `.owner` sidecars) and the saved likes of two Yandex accounts, over a v6
 * database that has the download tables empty. After the app's start (backfill, then the cache sweep's question, then the
 * leftovers) every file the accounts hold is still there with the same size, badge and Likes rows; nothing is fetched; the
 * queues are as they were; only the orphans are decided, as docs/downloads.md says.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadsUpgradeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tracks = File(context.filesDir, "tracks")
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val anna = AccountId.yandex("301")
    private val boris = AccountId.yandex("302")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val partner = AccountId.jellyfin("srv1", "u2")

    private val shared = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val mine = "0f9e8d7c6b5a49382716f5e4d3c2b1a0"
    private val stray = "ffeeddccbbaa99887766554433221100"

    private val fetched = mutableListOf<String>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        fetched += chain.request().url.toString()
        error("nothing may be fetched on an upgrade")
    }.build()

    private val accounts = FakeDownloadAccounts(yandex = listOf(anna, boris), jellyfin = listOf(home, partner), context = anna)
    private val likes = FakeLikes()
    private val cache = FakeCache()
    private lateinit var index: DownloadIndex
    private lateinit var downloads: TrackDownloadManager

    @Before
    fun setUp() {
        tracks.deleteRecursively()
        index = DownloadIndex({ db.downloads() }, { false })
        downloads = TrackDownloadManager(context, HttpOnlyClients(client), index = index)
        likes.lists[anna] = listOf("101", "102", "106")
        likes.lists[boris] = listOf("102", "103")
        file("101", "mp3:320", 1000)
        file("102", "mp3:192", 2000)
        file("103", "flac:1411", 3000)
        file("104", "aac:128", 400)
        file("105", "flac:1411", 500)
        file("106", null, 600)
        file("107", null, 700)
        file(shared, null, 800, owner = "${home.value}\n${partner.value}")
        file(mine, null, 900, owner = home.value)
        file(stray, null, 100)
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO queues (id, name, kind, positionMs, shuffle, `repeat`, sortOrder, updatedAt) VALUES (1, 'Mine', 'STATIC', 0, 0, 'ALL', 0, 0)"
        )
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO queue_entries (queueId, position, originalPosition, ref, trackId, title, artist, durationMs) " +
                "VALUES (1, 0, 0, 'yandex:track:101', '101', 'One', 'Band', 0)"
        )
    }

    @After
    fun tearDown() = db.close()

    private fun file(id: String, quality: String?, size: Int, owner: String? = null) {
        tracks.mkdirs()
        File(tracks, "$id.mp3").writeBytes(ByteArray(size) { 3 })
        quality?.let { File(tracks, "$id.quality").writeText(it) }
        owner?.let { File(tracks, "$id.owner").writeText(it) }
    }

    private val snapshots = (101..107).associate { "$it" to TrackSnapshot("yandex:track:$it", "Song $it", "Band") }

    private fun startup(): DownloadStartup {
        val backfill = backfillOf(index, downloads, likes, accounts, snapshots)
        return DownloadStartup(index, downloads, cleanupOf(index, downloads, likes, accounts, cache), backfill)
    }

    private fun queueCounts() = db.openHelper.readableDatabase.let { sql ->
        listOf("queues", "queue_entries").map { table -> sql.query("SELECT COUNT(*) FROM $table").use { it.moveToFirst(); it.getInt(0) } }
    }

    private fun members(account: AccountId, type: String) = runBlocking { index.locked { origin(account.value, type, "")?.let { memberIds(it.id) }.orEmpty() } }

    private val everyFile = setOf("101", "102", "103", "104", "105", "106", "107", shared, mine, stray)

    @Test
    fun theSameSetIsReportedAfterTheBackfillAndNothingIsDeletedOrFetchedYet() = runBlocking {
        val startup = startup()
        val sizesBefore = tracks.listFiles { f -> f.extension == "mp3" }.orEmpty().sumOf { it.length() }

        val result = startup.prepare()

        assertEquals(10, result.adopted)
        assertEquals("every file is a download, as before", everyFile, downloads.downloadedTrackIds.value)
        assertEquals("the same total size", sizesBefore, downloads.cacheSizeBytes.value)
        assertEquals("anna's Likes row", listOf("101", "102", "106"), members(anna, Downloads.LIKES))
        assertEquals("boris's Likes row", listOf("102", "103"), members(boris, Downloads.LIKES))
        assertEquals("Favourites from the .owner sidecars", setOf(shared, mine), members(home, Downloads.FAVOURITES).toSet())
        assertEquals(setOf(shared), members(partner, Downloads.FAVOURITES).toSet())
        assertTrue("everything is still on disk", everyFile.all { File(tracks, "$it.mp3").exists() })
        assertTrue(tracks.list().orEmpty().none { it.endsWith(".owner") })
        assertEquals("the player's questions are answered as before", 320, downloads.downloadedQuality("101")?.bitrateKbps)
        assertTrue(downloads.downloadedQuality("103")!!.isLossless)
        assertEquals(setOf(home.value, partner.value), downloads.ownersOf(shared))
        assertEquals(emptySet<String>(), downloads.ownersOf("101"))
        assertEquals("the queues are as they were", listOf(1, 1), queueCounts())
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun onlyTheOrphansAreDecidedImportableOnesMoveIntoTheCacheTheRestAreDeleted() = runBlocking {
        val startup = startup()
        startup.prepare()

        val settled = startup.settle()

        assertEquals(CleanupResult(moved = 1, deleted = 3), settled)
        assertEquals("kept: what an account likes or has as a favourite", setOf("101", "102", "103", "106", shared, mine), downloads.downloadedTrackIds.value)
        val moved = cache.imported.single()
        assertEquals("104", moved.trackId)
        assertEquals("under the context account", anna.value, moved.account)
        assertEquals("aac-128", moved.quality)
        assertEquals(400, moved.bytes.size)
        assertEquals("Song 104", moved.snapshot?.title)
        assertFalse("a Yandex FLAC nobody likes is deleted", File(tracks, "105.mp3").exists())
        assertFalse("an MP3 with no sidecar has no key to import under", File(tracks, "107.mp3").exists())
        assertFalse("a Jellyfin file of no account", File(tracks, "$stray.mp3").exists())
        assertEquals("a liked file with no sidecar stays", 600L, File(tracks, "106.mp3").length())
        assertEquals("the queues are as they were", listOf(1, 1), queueCounts())
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun startingAgainChangesNothing() = runBlocking {
        val first = startup()
        first.prepare()
        first.settle()
        val ids = downloads.downloadedTrackIds.value
        val size = downloads.cacheSizeBytes.value
        val rows = runBlocking { index.locked { downloadRows() } }.sortedBy { it.trackId }
        val imported = cache.imported.size

        val second = startup()
        val result = second.prepare()
        val settled = second.settle()

        assertEquals(0, result.adopted)
        assertEquals(CleanupResult(), settled)
        assertEquals(ids, downloads.downloadedTrackIds.value)
        assertEquals(size, downloads.cacheSizeBytes.value)
        assertEquals(rows, runBlocking { index.locked { downloadRows() } }.sortedBy { it.trackId })
        assertEquals(imported, cache.imported.size)
    }

    @Test
    fun withTheCacheOffTheImportableOrphanIsDeletedToo() = runBlocking {
        cache.enabled = false
        val startup = startup()
        startup.prepare()

        assertEquals(CleanupResult(moved = 0, deleted = 4), startup.settle())
        assertTrue(cache.imported.isEmpty())
        assertNull(runBlocking { index.rowsOf(listOf("104")) }.singleOrNull())
    }

    @Test
    fun anUpgradeWhoseLikesCouldNotBeReadDecidesNothingAndTheNextStartDoes() = runBlocking {
        likes.lists[boris] = null
        val startup = startup()

        assertTrue(startup.prepare().deferred)
        assertEquals("nothing indexed, nothing deleted", emptySet<String>(), downloads.downloadedTrackIds.value)
        assertEquals(CleanupResult(), startup.settle())
        assertTrue(everyFile.all { File(tracks, "$it.mp3").exists() })

        likes.lists[boris] = listOf("102", "103")
        assertEquals(10, startup.prepare().adopted)
        assertEquals(everyFile, downloads.downloadedTrackIds.value)
    }
}
