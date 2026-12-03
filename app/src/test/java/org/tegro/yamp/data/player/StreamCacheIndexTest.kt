package org.tegro.yamp.data.player

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.test.utils.FakeDataSet
import androidx.media3.test.utils.FakeDataSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.tegro.yamp.data.cache.StoredTrackDao
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamQuality
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * The Playback cache's track index and whole-entry evictor (5a-1, step 2; docs/playback-cache.md): the `CACHE` rows,
 * the reconcile, one copy per track, the eviction order, the protected set, the floor, `remove`, the startup sweep.
 * The tests read the rows from the main thread; the one that proves the cache itself writes none there wraps the DAO.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StreamCacheIndexTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val dir = File(context.cacheDir, "stream_cache_index_${System.nanoTime()}")
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val dao = db.storedTracks()
    private val caches = mutableListOf<StreamCache>()
    private val ticks = AtomicLong(1_000)
    private val journal = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
        caches.forEach { it.cache.release() }
        db.close()
        dir.deleteRecursively()
    }

    private fun cache(
        maxBytes: Long = 10L * 1024 * 1024,
        tracks: StoredTrackDao = dao,
        free: (() -> Long)? = null,
        started: Boolean = true,
        downloaded: ((String, String) -> Boolean)? = null
    ): StreamCache = StreamCache.createWithLimit(
        context, maxBytes, dir, tracks = tracks, clock = { ticks.addAndGet(10) }, freeBytes = free
    ).also {
        caches += it
        it.onIndex = { line -> journal += line }
        if (started) runBlocking { it.start(downloaded) }
    }

    private fun restart(old: StreamCache, started: Boolean = true, downloaded: ((String, String) -> Boolean)? = null): StreamCache {
        old.awaitIdle()
        old.cache.release()
        caches.remove(old)
        return cache(started = started, downloaded = downloaded)
    }

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { (it * 31 + seed).toByte() }

    private fun server(vararg files: Pair<String, ByteArray>): DataSource.Factory {
        val set = FakeDataSet()
        files.forEach { (uri, data) -> set.setData(uri, data) }
        return FakeDataSource.Factory().setFakeDataSet(set)
    }

    private fun uriOf(key: String) = "https://cdn.example/" + Uri.encode(key)

    /** Writes [key] whole, as the next-track writer does, and waits for the index to take it in. */
    private fun store(sc: StreamCache, key: String, size: Int = 100_000, seed: Int = 1) {
        val uri = uriOf(key)
        CacheWriter(
            sc.writingSource(server(uri to bytes(size, seed)).createDataSource()),
            DataSpec.Builder().setUri(Uri.parse(uri)).setKey(key).build(), null, null
        ).cache()
        sc.awaitIdle()
    }

    /** Writes the first [length] bytes of a longer stream: an incomplete key. */
    private fun storePartial(sc: StreamCache, key: String, size: Int = 100_000, length: Long = 20_000) {
        val uri = uriOf(key)
        CacheWriter(
            sc.writingSource(server(uri to bytes(size, 2)).createDataSource()),
            DataSpec.Builder().setUri(Uri.parse(uri)).setKey(key).setLength(length).build(), null, null
        ).cache()
        sc.awaitIdle()
    }

    /**
     * Writes [key] in ranges, as seeks and a resumed write do, so that it sits in several spans (a stream with a length
     * is otherwise one span): the last range runs to the end, which also tells the cache the whole length.
     */
    private fun storeInRanges(sc: StreamCache, key: String, size: Int, ranges: Int, upTo: Int = ranges) {
        val uri = uriOf(key)
        val each = size / ranges
        for (i in 0 until upTo) {
            val last = i == ranges - 1
            val spec = DataSpec.Builder().setUri(Uri.parse(uri)).setKey(key).setPosition(i.toLong() * each)
                .apply { if (!last) setLength(each.toLong()) }.build()
            CacheWriter(sc.writingSource(server(uri to bytes(size, 4)).createDataSource()), spec, null, null).cache()
        }
        sc.awaitIdle()
    }

    private fun key(track: Int, quality: String = "mp3-320", account: String = "acc") = StreamCache.key(account, track.toString(), quality)

    private fun keys(sc: StreamCache): Set<String> = sc.cache.keys

    private fun rows(): Map<String, String?> = dao.cacheRows().associate { "${it.account}|${it.trackId}" to it.cacheKey }

    // --- index, rows, reconcile ---

    @Test
    fun aCompleteWriteGetsAnIndexEntryAndARowWithNoSnapshot() {
        val sc = cache()
        store(sc, key(1), size = 120_000)

        val entry = sc.bestComplete("acc", "1", wanted = null)
        assertNotNull(entry)
        assertEquals(key(1), entry!!.key)
        assertEquals(120_000L, entry.bytes)
        assertNull(entry.played)
        assertNull(entry.snapshot)
        assertEquals(mapOf("acc|1" to key(1)), rows())
        assertEquals(120_000L, dao.cacheRows().single().bytes)
        assertEquals("CACHE", dao.cacheRows().single().kind)
        assertEquals("STREAM_CACHE", dao.cacheRows().single().location)
    }

    @Test
    fun aStreamPlayedToItsEndGetsAnEntryAndARowAndAPartialOneDoesNot() {
        val sc = cache()
        val whole = key(1)
        val partial = key(2)
        val data = bytes(100_000, 3)
        val first = sc.wrap(server(uriOf(whole) to data)).createDataSource()
        first.open(DataSpec.Builder().setUri(Uri.parse(uriOf(whole))).setKey(whole).build())
        DataSourceUtil.readToEnd(first)
        first.close()
        val second = sc.wrap(server(uriOf(partial) to data)).createDataSource()
        second.open(DataSpec.Builder().setUri(Uri.parse(uriOf(partial))).setKey(partial).build())
        second.read(ByteArray(10_000), 0, 10_000)
        second.close()
        sc.awaitIdle()

        assertEquals(whole, sc.bestComplete("acc", "1", null)?.key)
        assertNull(sc.bestComplete("acc", "2", null))
        assertEquals(setOf("acc|1"), rows().keys)
    }

    @Test
    fun aPartialKeyIsNotInTheIndexUntilItIsComplete() {
        val sc = cache()
        storePartial(sc, key(1))

        assertNull(sc.bestComplete("acc", "1", null))
        assertTrue(rows().isEmpty())
        store(sc, key(1))
        assertNotNull(sc.bestComplete("acc", "1", null))
    }

    @Test
    fun theIndexIsReloadedFromTheRowsAfterARestart() {
        val first = cache()
        store(first, key(1))
        store(first, key(2, account = "acc2"))
        val snapshot = TrackSnapshot("jellyfin:track:1", "Song", "Artist", "Album", "https://x/c.jpg", 200_000L)
        first.setSnapshot("acc", "1", snapshot)
        first.markPlayed("acc", "1")
        first.awaitIdle()
        val playedAt = first.bestComplete("acc", "1", null)!!.played
        assertNotNull(playedAt)

        val second = restart(first)

        val one = second.bestComplete("acc", "1", null)!!
        assertEquals(key(1), one.key)
        assertEquals(snapshot, one.snapshot)
        assertEquals(playedAt, one.played)
        assertEquals(listOf("2"), second.completeTracks("acc2").map { it.trackId })
        assertEquals(listOf("1"), second.completeTracks("acc").map { it.trackId })
        assertTrue(journal.last { it.startsWith("loaded") }.startsWith("loaded 2 tracks"))
    }

    @Test
    fun theReconcileGivesACompleteKeyARowAndDropsARowWithNoBytes() {
        val first = cache()
        store(first, key(1))
        store(first, key(2))
        storePartial(first, key(4))
        // A crash between the two stores: no row for 2, and a row for 3 whose bytes are not there
        dao.delete("acc", "2")
        dao.upsert(CachedTrack("acc", "3", key(3), 1_000L, added = 5L).toRow())
        // And a row that points at a key that is not complete (the partial one)
        dao.upsert(CachedTrack("acc", "4", key(4), 20_000L, added = 6L).toRow())

        val second = restart(first)

        assertEquals(setOf("acc|1", "acc|2"), rows().keys)
        assertNotNull(second.bestComplete("acc", "2", null))
        assertNull("no snapshot", second.bestComplete("acc", "2", null)!!.snapshot)
        assertNull(second.bestComplete("acc", "3", null))
        assertNull(second.bestComplete("acc", "4", null))
    }

    @Test
    fun theIndexAnswersNothingBeforeItIsBuiltAndWithTheCacheOff() {
        val first = cache()
        store(first, key(1))
        val second = restart(first, started = false)
        assertNull("not built yet", second.bestComplete("acc", "1", null))

        runBlocking { second.start() }
        assertNotNull(second.bestComplete("acc", "1", null))
        second.maxBytes = 0
        assertNull("off", second.bestComplete("acc", "1", null))
        assertFalse(second.hasPlayable("acc", "1"))
        assertTrue(second.completeTracks("acc").isEmpty())
        second.awaitIdle()
        assertTrue("off empties the cache and its rows", rows().isEmpty() && keys(second).isEmpty())
    }

    @Test
    fun theIndexAndTheRowsAreNotTouchedFromTheMainThread() {
        val threads = ConcurrentHashMap.newKeySet<Thread>()
        val recording = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(StoredTrackDao::class.java)) { _, method, args ->
            threads += Thread.currentThread()
            try {
                method.invoke(dao, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as StoredTrackDao
        val sc = cache(tracks = recording)
        val reports = ConcurrentHashMap.newKeySet<Thread>()
        sc.onIndex = { reports += Thread.currentThread() }
        store(sc, key(1))
        store(sc, key(2))
        sc.markPlayed("acc", "1")
        sc.setSnapshot("acc", "1", TrackSnapshot("r", "t", "a"))
        sc.remove(key(2))
        sc.removeTrack("1")
        sc.awaitIdle()
        store(sc, key(3, account = "b"))
        sc.removeAccount("b")
        sc.clear()
        sc.maxBytes = 0
        sc.awaitIdle()

        val main = Looper.getMainLooper().thread
        assertTrue("the rows were written", threads.isNotEmpty())
        assertFalse("no row on the main thread", main in threads)
        assertFalse("no report on the main thread", main in reports)
    }

    @Test
    fun theQuestionsAreAnsweredFromMemoryWithTheCacheClosed() {
        val sc = cache()
        store(sc, key(1))
        sc.awaitIdle()
        sc.cache.release()

        assertNotNull(sc.bestComplete("acc", "1", "mp3-128"))
        assertTrue(sc.hasPlayable("acc", "1"))
        assertEquals(1, sc.completeTracks("acc").size)
        assertFalse(sc.hasPlayable("acc", "2"))
    }

    // --- one copy per track ---

    @Test
    fun aBetterKeyThatCompletesRemovesTheWorseOne() {
        val sc = cache()
        store(sc, key(1, "mp3-128"))
        sc.markPlayed("acc", "1")
        sc.setSnapshot("acc", "1", TrackSnapshot("r", "Song", "A"))
        sc.awaitIdle()
        val played = sc.bestComplete("acc", "1", null)!!.played

        store(sc, key(1, "flac-1411"), size = 150_000)

        assertEquals(setOf(key(1, "flac-1411")), keys(sc))
        val entry = sc.bestComplete("acc", "1", null)!!
        assertEquals(key(1, "flac-1411"), entry.key)
        assertEquals("what the track is and when it played carry over", played, entry.played)
        assertEquals("Song", entry.snapshot?.title)
        assertEquals(mapOf("acc|1" to key(1, "flac-1411")), rows())
    }

    @Test
    fun aWorseKeyThatCompletesIsDroppedAndTheBetterStays() {
        val sc = cache()
        store(sc, key(1, "mp3-320"))
        store(sc, key(1, "mp3-128"))

        assertEquals(setOf(key(1, "mp3-320")), keys(sc))
        assertEquals(key(1, "mp3-320"), sc.bestComplete("acc", "1", null)!!.key)
        assertEquals(mapOf("acc|1" to key(1, "mp3-320")), rows())
    }

    @Test
    fun twoAccountsMayEachCacheTheTrack() {
        val sc = cache()
        store(sc, key(1, account = "a"))
        store(sc, key(1, account = "b"))

        assertEquals(setOf(key(1, account = "a"), key(1, account = "b")), keys(sc))
        assertEquals(setOf("a|1", "b|1"), rows().keys)
    }

    @Test
    fun severalCompleteKeysOfOneTrackKeepTheBestAtStartup() {
        val first = cache(started = false)
        store(first, key(1, "mp3-128"))
        store(first, key(1, "mp3-320"))
        store(first, key(1, "aac-192"))
        assertEquals(3, keys(first).size)

        val second = restart(first)

        assertEquals(setOf(key(1, "mp3-320")), keys(second))
        assertEquals(key(1, "mp3-320"), second.bestComplete("acc", "1", null)!!.key)
        assertEquals(mapOf("acc|1" to key(1, "mp3-320")), rows())
    }

    @Test
    fun bestCompleteFollowsTheAsGoodOrBetterRuleAndSkipsLosslessInCompatibleSound() {
        val sc = cache()
        store(sc, key(1, "mp3-320"))
        store(sc, key(2, "flac-1411"))

        assertNotNull("as good", sc.bestComplete("acc", "1", "mp3-320"))
        assertNotNull("better than wanted", sc.bestComplete("acc", "1", "mp3-128"))
        assertNotNull("offline: whatever there is", sc.bestComplete("acc", "1", null))
        assertNull("worse than wanted", sc.bestComplete("acc", "1", "flac-1411"))
        assertNull("worse than wanted", sc.bestComplete("acc", "1", "aac-320"))
        assertNotNull(sc.bestComplete("acc", "2", "flac-1411"))
        assertNull("lossless is silent in compatible sound", sc.bestComplete("acc", "2", null, soundCompatible = true))
        assertFalse(sc.hasPlayable("acc", "2", soundCompatible = true))
        assertTrue(sc.hasPlayable("acc", "2"))
        assertTrue(sc.hasPlayable("acc", "1", soundCompatible = true))
        assertTrue("completeTracks skips it too", sc.completeTracks("acc", soundCompatible = true).none { it.trackId == "2" })
        assertNull(sc.bestComplete("acc", "3", null))
        assertNull("another account", sc.bestComplete("other", "1", null))
    }

    // --- eviction ---

    @Test
    fun wholeTracksGoPlayedFirstThenTheOldestUnplayed() {
        val sc = cache(maxBytes = 400_000)
        (1..4).forEach { store(sc, key(it)) }
        // Track 3 was played before track 1; 2 and 4 never
        sc.markPlayed("acc", "3")
        sc.awaitIdle()
        sc.markPlayed("acc", "1")
        sc.awaitIdle()

        store(sc, key(5))
        assertEquals("the earliest played goes first", setOf(key(1), key(2), key(4), key(5)), keys(sc))
        store(sc, key(6))
        assertEquals("then the other played one", setOf(key(2), key(4), key(5), key(6)), keys(sc))
        store(sc, key(7))
        assertEquals("then the oldest written that was never played", setOf(key(4), key(5), key(6), key(7)), keys(sc))
        assertTrue("the limit holds", sc.usedBytes <= 400_000)
        keys(sc).forEach { assertTrue("no track is left in pieces: $it", sc.isComplete(it)) }
        sc.awaitIdle()
        assertEquals("the rows follow", setOf("acc|4", "acc|5", "acc|6", "acc|7"), rows().keys)
    }

    @Test
    fun aTrackOfSeveralSpansGoesWholeNotPieceByPiece() {
        val mb = 1024 * 1024
        val sc = cache(maxBytes = 15L * mb)
        storeInRanges(sc, key(1), size = 12 * mb, ranges = 3)
        assertEquals(3, sc.cache.getCachedSpans(key(1)).size)
        assertTrue(sc.isComplete(key(1)))

        // The next write needs 12 MB: a span-by-span LRU would take one 4 MB span and leave the track with a hole
        storeInRanges(sc, key(2), size = 12 * mb, ranges = 3)

        assertEquals("the first one is gone entirely, no hole left", setOf(key(2)), keys(sc))
        assertTrue(sc.cache.getCachedSpans(key(1)).isEmpty())
        assertTrue(sc.isComplete(key(2)))
        assertNull(sc.bestComplete("acc", "1", null))
        assertNotNull(sc.bestComplete("acc", "2", null))
    }

    @Test
    fun aKeyOfATrackThatHasACompleteOneGoesBeforeAnyTrack() {
        val sc = cache(maxBytes = 300_000)
        store(sc, key(1))
        storePartial(sc, key(1, "flac-1411"), size = 100_000, length = 50_000) // a better copy abandoned mid-way
        store(sc, key(2))
        sc.markPlayed("acc", "1")
        sc.awaitIdle()
        assertEquals(setOf(key(1), key(1, "flac-1411"), key(2)), keys(sc))

        // 150 000 + 100 000 + 100 000 > 300 000: the abandoned key goes (it is no longer being written), not a track
        ticks.addAndGet(60_000)
        store(sc, key(3))

        assertEquals(setOf(key(1), key(2), key(3)), keys(sc))
    }

    private fun play(sc: StreamCache, key: String) {
        val player = sc.wrap(server(uriOf(key) to bytes(100_000, 3))).createDataSource()
        player.open(DataSpec.Builder().setUri(Uri.parse(uriOf(key))).setKey(key).build())
        DataSourceUtil.readToEnd(player)
        player.close()
        sc.awaitIdle()
    }

    private fun prefix(track: Int) = StreamCache.keyPrefix("acc", track.toString())

    @Test
    fun theUpcomingTracksAreNotEvictedForAKeepersWriteAndThePlayingAndNextNeverAre() {
        val sc = cache(maxBytes = 300_000)
        (1..3).forEach { store(sc, key(it)) }
        sc.setUpcoming(listOf(prefix(1), prefix(2)))

        // The one that is not upcoming goes first
        store(sc, key(4))
        assertEquals(setOf(key(1), key(2), key(4)), keys(sc))

        // Everything is upcoming now: a keeper's write cannot take their room, so the limit holds by dropping the new one
        sc.setUpcoming(listOf(prefix(1), prefix(2), prefix(4)))
        store(sc, key(5))
        assertEquals(setOf(key(1), key(2), key(4)), keys(sc))

        // A stream a player has open needs room: the furthest upcoming one goes, never the playing (1) or the next (2)
        play(sc, key(9))
        assertEquals(setOf(key(1), key(2), key(9)), keys(sc))

        // Nothing left to give: the playing and the next track still stay, and so does the stream just played
        play(sc, key(8))
        assertTrue(keys(sc).containsAll(setOf(key(1), key(2), key(8), key(9))))
    }

    @Test
    fun theTrackAPlayerHasOpenIsNotEvictedEvenWhenItIsTheOldest() {
        val sc = cache(maxBytes = 200_000)
        store(sc, key(1))
        store(sc, key(2))
        val player = sc.wrap(server(uriOf(key(1)) to bytes(100_000, 1))).createDataSource()
        player.open(DataSpec.Builder().setUri(Uri.parse(uriOf(key(1)))).setKey(key(1)).build())

        store(sc, key(3))

        assertEquals("the oldest is being played: the next oldest goes", setOf(key(1), key(3)), keys(sc))
        player.close()
    }

    @Test
    fun aKeyBeingWrittenIsNotEvictedUntilItHasBeenQuietForAWhile() {
        val mb = 1024 * 1024
        val sc = cache(maxBytes = 20L * mb)
        // The first of three ranges is on disk: the writer is on its way to the rest
        storeInRanges(sc, key(1), size = 12 * mb, ranges = 3, upTo = 1)
        assertFalse(sc.isComplete(key(1)))

        sc.maxBytes = 1L * mb
        assertEquals("being written: it stays", setOf(key(1)), keys(sc))

        // The write was abandoned (the track changed): after 30 s it is just a partial entry
        ticks.addAndGet(31_000)
        sc.maxBytes = 1L * mb
        assertTrue(keys(sc).isEmpty())
    }

    @Test
    fun unlimitedNeverEvicts() {
        val sc = cache(maxBytes = StreamCache.bytesOf(-1))
        assertEquals(Long.MAX_VALUE, StreamCache.bytesOf(-1))
        (1..5).forEach { store(sc, key(it)) }
        assertEquals(5, keys(sc).size)
        assertEquals(5, sc.completeTracks("acc").size)
    }

    @Test
    fun loweringTheLimitEvictsAtOnceButKeepsTheUpcomingTracks() {
        val sc = cache(maxBytes = 500_000)
        (1..5).forEach { store(sc, key(it)) }
        sc.setUpcoming(listOf(StreamCache.keyPrefix("acc", "5"), StreamCache.keyPrefix("acc", "1")))

        sc.maxBytes = 100_000

        assertEquals("only the upcoming ones are left, over the limit", setOf(key(1), key(5)), keys(sc))
    }

    // --- remove ---

    @Test
    fun removeTakesAKeyWithItsEntryAndRow() {
        val sc = cache()
        store(sc, key(1))
        store(sc, key(2))

        sc.remove(key(1))
        sc.awaitIdle()

        assertEquals(setOf(key(2)), keys(sc))
        assertNull(sc.bestComplete("acc", "1", null))
        assertEquals(setOf("acc|2"), rows().keys)
    }

    @Test
    fun removeTrackTakesEveryAccountsCopies() {
        val sc = cache()
        store(sc, key(1, account = "a"))
        store(sc, key(1, account = "b"))
        store(sc, key(2, account = "a"))
        storePartial(sc, key(1, "flac-1411", account = "c"))

        sc.removeTrack("1")
        sc.awaitIdle()

        assertEquals(setOf(key(2, account = "a")), keys(sc))
        assertNull(sc.bestComplete("a", "1", null))
        assertNull(sc.bestComplete("b", "1", null))
        assertEquals(setOf("a|2"), rows().keys)
    }

    @Test
    fun removeAccountDropsOnlyThatAccountsKeysAndRows() {
        val sc = cache()
        store(sc, key(1, account = "a"))
        store(sc, key(2, account = "a"))
        store(sc, key(1, account = "b"))

        sc.removeAccount("a")
        sc.awaitIdle()

        assertEquals(setOf(key(1, account = "b")), keys(sc))
        assertTrue(sc.completeTracks("a").isEmpty())
        assertEquals(1, sc.completeTracks("b").size)
        assertEquals(setOf("b|1"), rows().keys)
    }

    @Test
    fun clearEmptiesTheIndexAndTheRowsOfEveryAccount() {
        val sc = cache()
        store(sc, key(1, account = "a"))
        store(sc, key(1, account = "b"))

        sc.clear()
        sc.awaitIdle()

        assertTrue(keys(sc).isEmpty())
        assertTrue(sc.completeTracks("a").isEmpty() && sc.completeTracks("b").isEmpty())
        assertTrue(rows().isEmpty())
    }

    @Test
    fun theStartupSweepDropsTheTracksThatAreAlreadyDownloads() {
        val first = cache(started = false)
        store(first, key(1))
        store(first, key(2))
        storePartial(first, key(3))
        dao.upsert(CachedTrack("acc", "1", key(1), 100_000L, added = 1L).toRow())

        val second = restart(first, downloaded = { _, id -> id == "1" || id == "3" })

        assertEquals(setOf(key(2)), keys(second))
        assertNull(second.bestComplete("acc", "1", null))
        assertEquals(setOf("acc|2"), rows().keys)
        assertTrue(journal.last { it.startsWith("loaded") }.contains("2 downloaded tracks removed"))
    }

    // --- the free-space floor ---

    @Test
    fun theFloorStopsSavingAheadAtEverySizeButNotBelowIt() {
        val gb = 1024L * 1024 * 1024
        val tracks = 5L * 1024 * 1024
        listOf(100L * gb, StreamCache.bytesOf(-1)).forEach { limit ->
            var free = 2 * gb
            val sc = cache(maxBytes = limit, free = { free }, started = false)
            assertTrue("plenty of room", sc.hasRoomAhead(tracks))
            free = gb + tracks
            assertTrue("exactly the floor is allowed", sc.hasRoomAhead(tracks))
            free = gb + tracks - 1
            assertFalse("a byte under the floor is not", sc.hasRoomAhead(tracks))
            free = gb - 1
            assertFalse(sc.hasRoomAhead(0))
            assertTrue(journal.any { it.startsWith("not saved ahead") })
            caches.remove(sc)
            sc.cache.release()
            dir.deleteRecursively()
        }
    }

    @Test
    fun theExpectedSizeIsTheLengthAtTheBitrateElseAnAverageTrack() {
        val sc = cache(started = false)
        // 4 minutes at 320 kbps
        assertEquals(9_600_000L, sc.expectedBytes(ResolvedStream("u", quality = StreamQuality("mp3", 320), durationMs = 240_000)))
        assertEquals(StreamCache.AVERAGE_TRACK_BYTES, sc.expectedBytes(ResolvedStream("u", durationMs = 240_000)))
        assertEquals(StreamCache.AVERAGE_TRACK_BYTES, sc.expectedBytes(ResolvedStream("u", quality = StreamQuality("mp3", 320))))
    }

    @Test
    fun underTheFloorTheNextTrackIsNotWrittenButThePlayingOneStillFillsItsEntry() = runBlocking {
        val gb = 1024L * 1024 * 1024
        val sc = cache(free = { gb + 1 }, started = true)
        val next = key(2)
        val cacher = NextTrackCacher(sc, this, Dispatchers.IO, server(uriOf(next) to bytes(100_000, 1)))

        cacher.prefetch("2", ResolvedStream(uriOf(next), cacheKey = next))
        val until = System.currentTimeMillis() + 5_000
        while (cacher.writingTrackId != null && System.currentTimeMillis() < until) Thread.sleep(10)

        assertNull("the writer gave up", cacher.writingTrackId)
        assertFalse("nothing was saved ahead", sc.isComplete(next))
        assertTrue(journal.any { it.startsWith("not saved ahead") })

        // The playing track still plays through the cache and fills its own entry
        val playing = key(1)
        val player = sc.wrap(server(uriOf(playing) to bytes(100_000, 1))).createDataSource()
        player.open(DataSpec.Builder().setUri(Uri.parse(uriOf(playing))).setKey(playing).build())
        DataSourceUtil.readToEnd(player)
        player.close()
        assertTrue(sc.isComplete(playing))
        sc.awaitIdle()
        assertNotNull(sc.bestComplete("acc", "1", null))
    }

    // --- What the controller tells a track that is not complete yet (5a-1, step 3) ---

    @Test
    fun aTrackToldBeforeItIsCompleteGetsItsPlayTimeAndSnapshotWhenItIs() {
        val sc = cache()
        val snapshot = TrackSnapshot("yandex:track:1", "Song", "Artist", "Album", "cover", 180_000L)
        // The controller tells the track when it starts, a few seconds before its last byte is on disk
        sc.setSnapshot("acc", "1", snapshot)
        sc.markPlayed("acc", "1")
        sc.awaitIdle()
        assertNull("nothing complete yet", sc.bestComplete("acc", "1", null))

        store(sc, key(1))

        val entry = sc.bestComplete("acc", "1", null)!!
        assertEquals(snapshot, entry.snapshot)
        assertNotNull("played: it goes before the tracks nobody heard", entry.played)
        val row = dao.cacheRows().single()
        assertEquals("Song", row.title)
        assertNotNull(row.lastPlayedAt)
    }

    @Test
    fun aBetterCopyThatCompletesKeepsWhatWasToldOfTheTrack() {
        val sc = cache()
        store(sc, key(1, "mp3-128"))
        sc.setSnapshot("acc", "1", TrackSnapshot("yandex:track:1", "Song", "Artist"))
        sc.markPlayed("acc", "1")
        sc.awaitIdle()

        store(sc, key(1, "flac-1411"))

        val entry = sc.bestComplete("acc", "1", null)!!
        assertEquals(key(1, "flac-1411"), entry.key)
        assertEquals("Song", entry.snapshot?.title)
        assertNotNull(entry.played)
    }

    @Test
    fun theStreamKeptWithAnEntryIsReadAfterARestartAndNotBefore() {
        val sc = cache()
        val key = key(1)
        store(sc, key)
        sc.remember(ResolvedStream(uriOf(key), cacheKey = key, quality = StreamQuality("mp3", 320)))
        assertEquals("in memory in this run", uriOf(key), sc.rememberedStream(key)?.uri)

        val again = restart(sc)

        assertNull("a new run has nothing in memory", again.rememberedStream(key))
        val stored = again.storedStream(key)!!
        assertEquals(uriOf(key), stored.uri)
        assertEquals(key, stored.cacheKey)
        assertEquals("then it is in memory", uriOf(key), again.rememberedStream(key)?.uri)
    }
}
