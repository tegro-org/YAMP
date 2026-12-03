package org.tegro.yamp.data.player

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.test.utils.FakeDataSet
import androidx.media3.test.utils.FakeDataSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.domain.provider.ResolvedStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The keeper's writer and the cache room it makes (5a-1, step 4): a whole track into the cache by a [CacheWriter] or, with no
 * length, by a part file that is imported; it gives way to the playing stream, stops when the track is wanted elsewhere,
 * never gives up what is ahead, and a download takes a track's keys.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AheadWriterTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val dir = File(context.cacheDir, "ahead_writer_${System.nanoTime()}")
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val dao = db.storedTracks()
    private val caches = mutableListOf<StreamCache>()
    private val ticks = AtomicLong(1_000)

    @After
    fun tearDown() {
        caches.forEach { it.cache.release() }
        db.close()
        dir.deleteRecursively()
    }

    private fun cache(maxBytes: Long = 10L * 1024 * 1024): StreamCache =
        StreamCache.createWithLimit(context, maxBytes, dir, tracks = dao, clock = { ticks.addAndGet(10) }).also {
            caches += it
            runBlocking { it.start() }
        }

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { (it * 31 + seed).toByte() }

    private fun uriOf(key: String) = "https://cdn.example/" + Uri.encode(key)

    private fun server(vararg files: Pair<String, ByteArray>): DataSource.Factory {
        val set = FakeDataSet()
        files.forEach { (uri, data) -> set.setData(uri, data) }
        return FakeDataSource.Factory().setFakeDataSet(set)
    }

    /** A conversion: no length, the server decides how much comes. */
    private fun conversion(uri: String, data: ByteArray): DataSource.Factory =
        FakeDataSource.Factory().setFakeDataSet(FakeDataSet().apply { newData(uri).appendReadData(data).setSimulateUnknownLength(true) })

    private fun failing() = DataSource.Factory {
        object : DataSource {
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long = throw IOException("no network")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw IOException("not open")
            override fun getUri(): Uri? = null
            override fun close() = Unit
        }
    }

    private fun writer(sc: StreamCache, upstream: DataSource.Factory, whole: DataSource.Factory = upstream) =
        AheadWriter(sc, File(dir.path + "_ahead"), upstream, whole, Dispatchers.IO)

    private fun key(track: Int, quality: String = "mp3-320", account: String = "acc") = StreamCache.key(account, track.toString(), quality)

    private fun stream(key: String, progressive: Boolean = false) = ResolvedStream(uriOf(key), cacheKey = key, progressive = progressive)

    private fun keys(sc: StreamCache): Set<String> = sc.cache.keys

    private fun read(sc: StreamCache, key: String): ByteArray {
        val source = sc.wrap(failing()).createDataSource()
        return try {
            source.open(DataSpec.Builder().setUri(Uri.parse(uriOf(key))).setKey(key).build())
            DataSourceUtil.readToEnd(source)
        } finally {
            source.close()
        }
    }

    /** Writes [key] whole with a plain writer, as the next-track cacher does. */
    private fun store(sc: StreamCache, key: String, size: Int = 100_000) {
        CacheWriter(
            sc.writingSource(server(uriOf(key) to bytes(size, 1)).createDataSource()),
            DataSpec.Builder().setUri(Uri.parse(uriOf(key))).setKey(key).build(), null, null
        ).cache()
        sc.awaitIdle()
    }

    private fun prefix(track: Int) = StreamCache.keyPrefix("acc", track.toString())

    // --- the writer ---

    @Test
    fun aStreamWithALengthIsWrittenWholeAndTheIndexTakesItIn() = runBlocking {
        val sc = cache()
        val data = bytes(300_000, 5)
        val k = key(1)
        sc.setSnapshot("acc", "1", TrackSnapshot("yandex:track:1", "Song", "Artist"))

        val result = writer(sc, server(uriOf(k) to data)).save(stream(k), { false }, { false })
        sc.awaitIdle()

        assertEquals(AheadCache.Save.SAVED, result)
        assertTrue(sc.isComplete(k))
        assertArrayEquals("what it holds is what the server sent", data, read(sc, k))
        val entry = sc.bestComplete("acc", "1", null)!!
        assertEquals(k, entry.key)
        assertEquals("told before the save: it is in the offline mix", "Song", entry.snapshot?.title)
        assertNull("never played", entry.played)
        assertEquals("Song", dao.cacheRows().single().title)
        assertEquals("kept with the entry", uriOf(k), sc.rememberedStream(k)?.uri)
    }

    @Test
    fun aTrackAlreadyCompleteFetchesNothing() = runBlocking {
        val sc = cache()
        val k = key(1)
        store(sc, k)

        val result = writer(sc, failing()).save(stream(k), { false }, { false })

        assertEquals(AheadCache.Save.ALREADY, result)
    }

    @Test
    fun aConvertedStreamIsFetchedWholeIntoAPartAndImported() = runBlocking {
        val sc = cache()
        val data = bytes(250_000, 7)
        val k = key(2, "direct:flac-ogg")
        val ahead = File(dir.path + "_ahead")

        val result = writer(sc, failing(), conversion(uriOf(k), data)).save(stream(k, progressive = true), { false }, { false })
        sc.awaitIdle()

        assertEquals(AheadCache.Save.SAVED, result)
        assertTrue(sc.isComplete(k))
        assertArrayEquals(data, read(sc, k))
        assertNotNull(sc.bestComplete("acc", "2", null))
        assertTrue("the part is gone", ahead.listFiles().orEmpty().isEmpty())
        assertFalse("it was no download of the player's", sc.progressive.isProgressive(k))
    }

    @Test
    fun aStreamTheProbeTookForAPlainFileButHasNoLengthIsFetchedWholeToo() = runBlocking {
        val sc = cache()
        val data = bytes(250_000, 9)
        val k = key(3, "lossy-320")

        val result = writer(sc, conversion(uriOf(k), data)).save(stream(k), { false }, { false })
        sc.awaitIdle()

        assertEquals(AheadCache.Save.SAVED, result)
        assertArrayEquals(data, read(sc, k))
        assertEquals("one key, whole", setOf(k), keys(sc))
    }

    @Test
    fun aRefusedOrBrokenRequestSavesNothingAndIsAFailure() = runBlocking {
        val sc = cache()
        val k = key(1)

        assertEquals(AheadCache.Save.FAILED, writer(sc, failing()).save(stream(k), { false }, { false }))
        assertEquals(AheadCache.Save.FAILED, writer(sc, failing()).save(stream(key(2), progressive = true), { false }, { false }))

        assertTrue(sc.cache.keys.none { sc.isComplete(it) })
        assertNull(sc.bestComplete("acc", "1", null))
    }

    @Test
    fun theCacheOffSavesNothing() = runBlocking {
        val sc = cache(maxBytes = 0L)
        val k = key(1)

        val result = writer(sc, server(uriOf(k) to bytes(10_000, 1))).save(stream(k), { false }, { false })

        assertEquals(AheadCache.Save.ABORTED, result)
        assertTrue(keys(sc).isEmpty())
    }

    @Test
    fun aFileOnTheDeviceOrAStreamWithNoKeyIsNeverWritten() = runBlocking {
        val sc = cache()
        val w = writer(sc, failing())

        assertEquals(AheadCache.Save.FAILED, w.save(ResolvedStream("file:///x.mp3", localFile = true), { false }, { false }))
        assertEquals(AheadCache.Save.FAILED, w.save(ResolvedStream("https://x/y"), { false }, { false }))
    }

    /** The playing stream needs the line: not a request, not a byte until it does not. */
    @Test
    fun itWaitsWhileThePlayingStreamNeedsTheLine() = runBlocking {
        val sc = cache()
        val k = key(1)
        val opens = AtomicInteger()
        val counting = DataSource.Factory {
            val inner = server(uriOf(k) to bytes(100_000, 1)).createDataSource()
            object : DataSource by inner {
                override fun open(dataSpec: DataSpec): Long = inner.open(dataSpec).also { opens.incrementAndGet() }
            }
        }
        val line = AtomicBoolean(true)
        val save = async(Dispatchers.Default, start = CoroutineStart.DEFAULT) { writer(sc, counting).save(stream(k), { false }, { line.get() }) }

        delay(1_200)
        assertFalse("still waiting", save.isCompleted)
        assertEquals("not a request meanwhile", 0, opens.get())
        assertFalse("nothing on disk meanwhile", keys(sc).any { sc.cache.getCachedLength(it, 0, Long.MAX_VALUE) > 0 })

        line.set(false)
        assertEquals(AheadCache.Save.SAVED, withTimeout(10_000) { save.await() })
        assertTrue(sc.isComplete(k))
    }

    @Test
    fun aTrackThatBecomesTheNextOneStopsTheSaveAtTheNextRead() = runBlocking {
        val sc = cache()
        val k = key(1)
        val wanted = AtomicBoolean(false)
        // The first request comes, then the track is wanted elsewhere
        val upstream = DataSource.Factory {
            val inner = server(uriOf(k) to bytes(2_000_000, 1)).createDataSource()
            object : DataSource by inner {
                override fun open(dataSpec: DataSpec): Long = inner.open(dataSpec).also { wanted.set(true) }
            }
        }

        val result = writer(sc, upstream).save(stream(k), { wanted.get() }, { false })

        assertEquals(AheadCache.Save.ABORTED, result)
        assertFalse(sc.isComplete(k))
    }

    @Test
    fun cancellingTheCallerEndsAWaitingSaveWithoutAnyRequest() = runBlocking {
        val sc = cache()
        val k = key(1)
        val opens = AtomicInteger()
        val counting = DataSource.Factory {
            val inner = server(uriOf(k) to bytes(100_000, 1)).createDataSource()
            object : DataSource by inner {
                override fun open(dataSpec: DataSpec): Long = inner.open(dataSpec).also { opens.incrementAndGet() }
            }
        }
        val save = async(Dispatchers.Default) { writer(sc, counting).save(stream(k), { false }, { true }) }
        delay(700)

        save.cancel()
        val outcome = runCatching { withTimeout(5_000) { save.await() } }

        assertTrue(outcome.exceptionOrNull() is CancellationException)
        assertEquals(0, opens.get())
        assertTrue(keys(sc).none { sc.isComplete(it) })
    }

    // --- room ahead ---

    @Test
    fun roomIsMadeByPlayedTracksThenUnplayedOnesAndNeverWhatIsAhead() {
        val sc = cache(maxBytes = 300_000)
        (1..3).forEach { store(sc, key(it)) }
        sc.markPlayed("acc", "2")
        sc.awaitIdle()

        // The played one goes first, whatever its age
        assertTrue(sc.makeRoomAhead(100_000, emptySet()))
        assertEquals(setOf(key(1), key(3)), keys(sc))

        // Then the unplayed ones that are not ahead (the keeper's whole queue counts as ahead, beyond what the controller pushed)
        store(sc, key(4))
        assertTrue(sc.makeRoomAhead(100_000, setOf(prefix(1), prefix(3))))
        assertEquals(setOf(key(1), key(3)), keys(sc))

        // Everything left is ahead: no room, and nothing is taken
        assertFalse(sc.makeRoomAhead(150_000, setOf(prefix(1), prefix(3))))
        assertEquals(setOf(key(1), key(3)), keys(sc))
        assertTrue("the limit is not over", sc.fitsLimit())
    }

    @Test
    fun theTracksTheControllerPushedAreNotTakenForRoomEither() {
        val sc = cache(maxBytes = 200_000)
        store(sc, key(1))
        store(sc, key(2))
        sc.setUpcoming(listOf(prefix(1), prefix(2)))

        assertFalse(sc.makeRoomAhead(100_000, emptySet()))

        assertEquals(setOf(key(1), key(2)), keys(sc))
    }

    @Test
    fun unlimitedAlwaysHasRoomAndNeverEvicts() {
        val sc = cache(maxBytes = StreamCache.bytesOf(-1))
        (1..4).forEach { store(sc, key(it)) }

        assertTrue(sc.makeRoomAhead(Long.MAX_VALUE / 4, setOf(prefix(1))))

        assertEquals(4, keys(sc).size)
    }

    @Test
    fun aSmallCacheIsFullOfWhatIsAheadAndStopsThere() {
        val sc = cache(maxBytes = 250_000)
        store(sc, key(1))
        store(sc, key(2))
        val ahead = setOf(prefix(1), prefix(2), prefix(3))

        assertTrue("room for one more would need a third", sc.makeRoomAhead(50_000, ahead))
        store(sc, key(3), size = 50_000)
        assertFalse("full of what is ahead: no room, nothing evicted", sc.makeRoomAhead(100_000, ahead))
        assertEquals(setOf(key(1), key(2), key(3)), keys(sc))
    }

    // --- a download holds the track ---

    @Test
    fun aDownloadTakesEveryKeyOfTheTrackOfEveryAccountAndItsRows() {
        val sc = cache()
        store(sc, key(1, account = "a"))
        store(sc, key(1, account = "b", quality = "flac-1411"))
        store(sc, key(2, account = "a"))
        assertEquals(setOf("a|1", "b|1", "a|2"), dao.cacheRows().map { "${it.account}|${it.trackId}" }.toSet())

        sc.dropTrack("1")
        sc.awaitIdle()

        assertEquals(setOf(key(2, account = "a")), keys(sc))
        assertEquals(setOf("a|2"), dao.cacheRows().map { "${it.account}|${it.trackId}" }.toSet())
        assertNull(sc.bestComplete("a", "1", null))
        assertNull(sc.bestComplete("b", "1", null))
    }

    @Test
    fun aKeyAPlayerHasOpenStaysUntilItLetsGoThenTheTrackIsDropped() {
        val sc = cache()
        val k = key(1)
        store(sc, k)
        val player = sc.wrap(server(uriOf(k) to bytes(100_000, 1))).createDataSource()
        player.open(DataSpec.Builder().setUri(Uri.parse(uriOf(k))).setKey(k).build())

        sc.dropTrack("1")
        sc.awaitIdle()

        assertEquals("the playing track keeps its bytes under the player", setOf(k), keys(sc))
        assertNotNull(sc.bestComplete("acc", "1", null))

        player.close()
        sc.awaitIdle()

        assertTrue(keys(sc).isEmpty())
        assertNull(sc.bestComplete("acc", "1", null))
        assertTrue(dao.cacheRows().isEmpty())
    }
}
