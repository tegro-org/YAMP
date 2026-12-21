package org.tegro.yamp.data.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.provider.jellyfin.ImageOwner
import org.tegro.yamp.domain.account.AccountId
import java.io.File
import java.io.IOException

/**
 * [CoverSync] (5c-2): fills the NULL hashes of old and new rows, one fetch per distinct URL and run, skips what fails and finds it again,
 * survives a killed run, gives a row with no cover its item's, never touches an audio file, a cache row or the banner's status.
 * Room in memory; the "server" is an OkHttp interceptor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoverSyncTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.cacheDir, "cover-sync-test")
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val anna = "yandex:301"

    private val requested = mutableListOf<String>()

    /** The bytes behind a URL: the number after `img` names the picture, so URLs can differ with the same bytes. */
    private var respond: (okhttp3.Request) -> Response = { ok(it) }

    private fun ok(request: okhttp3.Request): Response {
        val picture = Regex("img(\\d+)").find(request.url.toString())?.groupValues?.get(1)?.toInt() ?: 0
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(200) { (it + picture).toByte() }.toResponseBody("image/jpeg".toMediaType())).build()
    }

    private val server = Interceptor { chain ->
        requested += chain.request().url.toString()
        respond(chain.request())
    }

    private lateinit var index: DownloadIndex
    private lateinit var store: CoverStore
    private lateinit var sync: CoverSync

    @Before
    fun setUp() {
        dir.deleteRecursively()
        index = DownloadIndex({ db.downloads() }, { false })
        store = CoverStore(dir, OkHttpClient.Builder().addInterceptor(server).build())
        sync = CoverSync(index, store)
    }

    @After
    fun tearDown() = db.close()

    private fun url(picture: Int, track: Int = 0) = "https://srv/Items/$track/Images/Primary?fillWidth={px}&img$picture"

    private fun row(id: String, cover: String?, state: String = Downloads.DONE) = StoredTrackEntity(
        "", id, "yandex:track:$id", Downloads.KIND, Downloads.INTERNAL, state, 10L, anna, "Track $id", "Band", coverUrl = cover, updatedAt = 1L
    )

    private suspend fun record(id: String, cover: String?, vararg holds: DownloadHold) = index.recordFile(row(id, cover), holds.toList())

    private fun album(ref: String = "yandex:album:5") = DownloadHold(anna, Downloads.ALBUM, ref, "Album")

    private fun hashOf(id: String) = db.downloads().row(id)!!.coverHash

    private fun files() = dir.list()?.sorted().orEmpty()

    @Test
    fun identicalUrlsAreFetchedOncePerOwnerButEqualBytesAreStoredOnlyOnce() = runBlocking {
        val a = AccountId.jellyfin("home", "a")
        val b = AccountId.jellyfin("home", "b")
        val owners = mutableListOf<AccountId?>()
        respond = { request ->
            owners += request.tag(ImageOwner::class.java)?.account
            ok(request)
        }
        val image = url(1)
        val first = DownloadHold(a.value, Downloads.ALBUM, "jellyfin@home:album:7", "Album")
        val second = first.copy(account = b.value)
        index.ensureOrigin(first, null, image)
        index.ensureOrigin(second, null, image)
        index.recordFile(row("1", image).copy(ref = "jellyfin@home:track:1", fetchAccount = b.value), listOf(first, second))
        assertEquals(CoverSyncResult(1, 1, 0, 3), sync.run())
        assertEquals(listOf(a, b).toSet(), owners.toSet())
        assertEquals(2, owners.size)
        assertEquals(1, files().size)
    }

    @Test
    fun aStaleFetcherIsNotAHolderAndCannotAuthorizeACover() = runBlocking {
        val a = AccountId.jellyfin("home", "a")
        val b = AccountId.jellyfin("home", "b")
        val image = url(1)
        val hold = DownloadHold(b.value, Downloads.ALBUM, "jellyfin@home:album:7", "Album")
        index.recordFile(row("1", image).copy(ref = "jellyfin@home:track:1", fetchAccount = a.value), listOf(hold))
        respond = { request ->
            assertEquals(b, request.tag(ImageOwner::class.java)?.account)
            ok(request)
        }
        assertEquals(1, sync.run().rows)
    }

    @Test
    fun oldAndNewRowsGetTheirHashesAndTheItemsToo() = runBlocking {
        val origin = index.ensureOrigin(album(), "Band", url(1))
        record("1", url(1, 1), album())
        record("2", url(2, 2), album())

        val result = sync.run()

        // The item's URL and the first song's differ but have the same picture behind them: two files, one found already there
        assertEquals(CoverSyncResult(stored = 2, reused = 1, failed = 0, rows = 3), result)
        assertEquals(CoverStore.sha256(ByteArray(200) { (it + 1).toByte() }), hashOf("1"))
        assertEquals(CoverStore.sha256(ByteArray(200) { (it + 2).toByte() }), hashOf("2"))
        assertEquals(hashOf("1"), db.downloads().originById(origin)!!.coverHash)
        assertEquals(2, files().size)
        assertTrue(store.file(hashOf("2")!!).isFile)
    }

    @Test
    fun theJournalGetsTheStartWithItsReasonAndTheRowsWithoutAHashAndTheSummary() = runBlocking {
        val lines = mutableListOf<String>()
        val journaled = CoverSync(index, store) { lines += it }
        record("1", url(1), album())
        record("2", url(2), album())
        record("3", null) // nothing to fetch for it, but it has no hash either (nor has the item of the first two, which has no cover URL)

        journaled.run(CoverSyncWhy.PULL)
        journaled.run(CoverSyncWhy.NETWORK_BACK)

        assertEquals(
            listOf(
                "run start (pull): 4 rows without a hash",
                "run end: stored 2, reused 0, failed 0 (2 rows)",
                "run start (network-back): 2 rows without a hash",
                "run end: stored 0, reused 0, failed 0 (0 rows)"
            ),
            lines
        )
        assertTrue(lines.toString(), lines.none { "srv" in it || "Items" in it || "img" in it })
    }

    @Test
    fun aRunThatFailsSaysOnlyTheKindOfFailure() = runBlocking {
        val lines = mutableListOf<String>()
        val journaled = CoverSync(index, store) { lines += it }
        record("1", url(1), album())
        respond = { error("https://srv/Items/1 failed with a secret") }

        val failure = runCatching { journaled.run(CoverSyncWhy.START) }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(listOf("run start (start): 2 rows without a hash", "run failed: IllegalStateException"), lines)
    }

    @Test
    fun everyReasonHasItsLabelAndAnUnknownOneIsUnknown() {
        assertEquals(
            listOf("start", "pull", "after-download", "network-back", "cleanup", "unknown"),
            CoverSyncWhy.entries.map { it.label }
        )
        for (why in CoverSyncWhy.entries) assertEquals(why, CoverSyncWhy.of(why.label))
        assertEquals(CoverSyncWhy.UNKNOWN, CoverSyncWhy.of(null))
        assertEquals(CoverSyncWhy.UNKNOWN, CoverSyncWhy.of("what"))
    }

    @Test
    fun aUrlIsFetchedOncePerRunHoweverManyRowsHaveIt() = runBlocking {
        record("1", url(1), album())
        record("2", url(1), album())
        record("3", url(1), album())
        index.ensureOrigin(album(), "Band", url(1))

        val result = sync.run()

        assertEquals(1, requested.size)
        assertEquals(CoverSyncResult(stored = 1, reused = 0, failed = 0, rows = 4), result)
        assertEquals(setOf(hashOf("1")), setOf(hashOf("2"), hashOf("3")))
    }

    @Test
    fun otherUrlsWithTheSameImageShareTheFile() = runBlocking {
        // Jellyfin: one URL per song, one picture behind them
        record("1", url(7, 1), album())
        record("2", url(7, 2), album())
        record("3", url(7, 3), album())

        val result = sync.run()

        assertEquals(3, requested.size)
        assertEquals(1, result.stored)
        assertEquals(2, result.reused)
        assertEquals(1, files().size)
        assertEquals(hashOf("1"), hashOf("3"))
    }

    @Test
    fun aFailureIsSkippedAndFoundAgainByTheNextRun() = runBlocking {
        record("1", url(1), album())
        record("2", url(2), album())
        respond = { if (it.url.toString().contains("img2")) throw IOException("down") else ok(it) }

        val first = sync.run()

        assertEquals(CoverSyncResult(stored = 1, reused = 0, failed = 1, rows = 1), first)
        assertNotNull(hashOf("1"))
        assertNull(hashOf("2"))

        respond = { ok(it) }
        requested.clear()
        val second = sync.run()

        assertEquals("only the missing one is fetched", listOf(url(2).replace("{px}", "1000")), requested)
        assertEquals(CoverSyncResult(stored = 1, reused = 0, failed = 0, rows = 1), second)
        assertNotNull(hashOf("2"))
        assertEquals("nothing left: a third run does nothing", CoverSyncResult(0, 0, 0, 0), sync.run())
    }

    @Test
    fun aRunThatWasKilledLeavesTheRestForTheNextOne() = runBlocking {
        for (n in 1..30) record("t$n", url(n, n), album())
        val running: Job = launch(kotlinx.coroutines.Dispatchers.Default, start = CoroutineStart.LAZY) { sync.run() }
        respond = { request ->
            if (requested.size == 10) running.cancel()
            ok(request)
        }

        running.start()
        running.join()

        assertTrue("it was cut", running.isCancelled)
        val left = (1..30).count { hashOf("t$it") == null }
        assertTrue("some rows still wait", left > 0)

        respond = { ok(it) }
        val resumed = sync.run()

        assertEquals("every row has its hash now", 0, (1..30).count { hashOf("t$it") == null })
        assertEquals(30, files().size)
        assertTrue("the images the first run saved are found, not written again", resumed.reused > 0)
    }

    @Test
    fun aRowWithNoCoverTakesItsItemsHashAndNothingIsFetchedForIt() = runBlocking {
        index.ensureOrigin(album(), "Band", url(1))
        record("1", url(1), album())
        record("2", null, album())
        record("3", null) // no item holds it: nothing to take

        sync.run()

        assertEquals(1, requested.size)
        assertNotNull(hashOf("1"))
        assertEquals(hashOf("1"), hashOf("2"))
        assertNull(hashOf("3"))
    }

    @Test
    fun anItemsNewCoverUrlIsStoredAgainAfterItsHashWasReset() = runBlocking {
        val origin = index.ensureOrigin(album(), "Band", url(1))
        sync.run()
        val first = db.downloads().originById(origin)!!.coverHash
        assertNotNull(first)

        index.ensureOrigin(album(), "Band", url(2))
        assertNull("reset with the url", db.downloads().originById(origin)!!.coverHash)
        sync.run()

        val second = db.downloads().originById(origin)!!.coverHash
        assertNotNull(second)
        assertTrue(first != second)
        assertEquals("the old file is for the cleanup (5c-4) to release", 2, files().size)
    }

    @Test
    fun aTracksOwnHashIsFirstWinsAcrossLaterRecords() = runBlocking {
        record("1", url(1), album())
        sync.run()
        val first = hashOf("1")

        // The same file is recorded again with another cover and only its id as a title (a later server-side change): the snapshot stays
        index.recordFile(row("1", url(2)).copy(title = "1"), listOf(album()))
        sync.run()

        assertEquals(first, hashOf("1"))
        assertEquals(url(1), db.downloads().row("1")!!.coverUrl)
    }

    @Test
    fun aCacheRowNeverGetsOneAndNoAudioFileIsTouched() = runBlocking {
        db.storedTracks().upsert(row("9", url(9)).copy(account = anna, kind = "CACHE", location = "STREAM_CACHE"))
        record("1", url(1), album())
        val audio = File(context.filesDir, "tracks").apply { mkdirs() }.let { File(it, "1.mp3") }.apply { writeBytes(ByteArray(64) { 5 }) }
        val stamp = audio.lastModified()

        sync.run()

        assertNull(db.storedTracks().cacheRows().single().coverHash)
        assertTrue(requested.none { it.contains("img9") })
        assertTrue(audio.readBytes().contentEquals(ByteArray(64) { 5 }))
        assertEquals(stamp, audio.lastModified())
        assertEquals(Downloads.DONE, db.downloads().row("1")!!.state)
    }

    @Test
    fun theBannersStatusDoesNotChange() = runBlocking {
        val origin = index.ensureOrigin(album(), "Band", url(1))
        index.addMembers(origin, listOf(DownloadTrack("1", "yandex:track:1", "Track 1", "Band", coverUrl = url(1, 1)), DownloadTrack("2", "yandex:track:2", "Track 2", "Band", coverUrl = url(2, 2))), queue = true)
        record("1", url(1, 1), album())
        index.reload()
        val before = status()
        assertTrue(before is DownloadStatus.Downloading)

        sync.run()

        assertEquals(before, status())
        assertEquals(1, index.origins.value.single().done)
        assertEquals(1, index.origins.value.single().pending)
        assertNotNull(index.origins.value.single().origin.coverHash)
    }

    private fun status(): DownloadStatus = downloadStatusOf(
        index.origins.value.map {
            ItemState(it.origin, it.total, it.done, it.pending, it.failed, it.bytes, if (it.pending > 0) ItemPhase.WAITING else ItemPhase.IDLE, firstRunEnded = true)
        },
        online = true, playing = false
    )
}
