package org.tegro.yamp.data.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.queue.TrackRef
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the keeper saves along the way, in what order, at what pace, and when it keeps off (docs/playback-cache.md,
 * "Prefetch"): the road reserve's loop over a fake cache, in virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CacheKeeperTest {

    private class FakeAhead : AheadCache {
        @Volatile var isReady = true
        @Volatile var used = 0L
        @Volatile var floorOk = true
        @Volatile var roomOk = true
        @Volatile var fits = true
        val floorAsked = AtomicInteger()
        val roomAsked = AtomicInteger()
        @Volatile var lastKeep: Set<String> = emptySet()
        val saved = CopyOnWriteArrayList<String>()
        val savedAt = CopyOnWriteArrayList<Long>()
        val removed = CopyOnWriteArrayList<String>()
        @Volatile var outcome: (ResolvedStream) -> AheadCache.Save = { AheadCache.Save.SAVED }
        @Volatile var inSave: suspend (ResolvedStream) -> Unit = { }

        /** What the index does once a track is in the cache: it counts as held from then on. */
        @Volatile var held: (ResolvedStream) -> Unit = { }
        var clock: () -> Long = { 0L }

        override val ready get() = isReady
        override val usedBytes get() = used
        override fun hasRoomAhead(expectedBytes: Long): Boolean {
            floorAsked.incrementAndGet()
            return floorOk
        }
        override fun makeRoomAhead(expectedBytes: Long, keep: Set<String>): Boolean {
            roomAsked.incrementAndGet()
            lastKeep = keep
            return roomOk
        }
        override fun fitsLimit() = fits
        override fun expectedBytes(stream: ResolvedStream) = 5L * 1024 * 1024
        override suspend fun save(stream: ResolvedStream, stopNow: () -> Boolean, yieldTo: () -> Boolean): AheadCache.Save {
            saved += stream.cacheKey.orEmpty()
            savedAt += clock()
            inSave(stream)
            if (stopNow()) return AheadCache.Save.ABORTED
            return outcome(stream).also { if (it == AheadCache.Save.SAVED || it == AheadCache.Save.ALREADY) held(stream) }
        }
        override fun remove(key: String) {
            removed += key
        }
    }

    private fun yandex(id: String) = track(TrackRef.yandex(id))
    private fun jellyfin(id: String) = track(TrackRef.of("jellyfin@srv", id))
    private fun local(id: String) = track(TrackRef.of("local", id))
    private fun radio(id: String) = track(TrackRef.of("radio", id))

    private fun track(ref: TrackRef) = Track(ref, "Track ${ref.id}", emptyList(), null, 200_000L, null, false)

    private class Rig(val scope: TestScope) {
        val ahead = FakeAhead().also { it.clock = { scope.currentTime } }
        val limit = MutableStateFlow(5L * 1024 * 1024 * 1024)
        val may = MutableStateFlow(true)
        var upcoming: List<Track> = emptyList()
        var more: List<Track> = emptyList()
        var downloaded: Set<String> = emptySet()
        var held: Set<String> = emptySet()
        var playingOrNext: Set<String> = emptySet()
        var needsTheLine = false
        var fetchMore: suspend () -> Boolean = { false }
        val resolved = CopyOnWriteArrayList<String>()
        var unresolvable: Set<String> = emptySet()
        var asLocalFile: Set<String> = emptySet()
        val told = CopyOnWriteArrayList<String>()
        val stored = CopyOnWriteArrayList<String>()
        val reports = CopyOnWriteArrayList<String>()

        init {
            ahead.held = { stream -> held = held + stream.cacheKey.orEmpty().split('|')[1] }
        }

        fun keeper() = CacheKeeper(
            scope = scope.backgroundScope,
            cache = ahead,
            limitBytes = limit,
            mayFill = may,
            resolve = { track ->
                resolved += track.idString
                when {
                    track.idString in unresolvable -> null
                    track.idString in asLocalFile -> ResolvedStream("file:///x/${track.idString}.mp3", localFile = true)
                    else -> ResolvedStream("https://cdn.example/${track.idString}", cacheKey = "acc|${track.idString}|q")
                }
            },
            streamNeedsTheLine = { needsTheLine },
            upcoming = { upcoming },
            moreTracks = { more },
            accountOf = { "acc" },
            isHeld = { it.idString in held },
            isDownloaded = { it in downloaded },
            isPlayingOrNext = { it in playingOrNext },
            fetchMore = { fetchMore() },
            beforeSave = { told += it.idString },
            onStored = { stored += it.idString },
            report = { track, detail -> reports += "${track.idString}: $detail" },
            io = StandardTestDispatcher(scope.testScheduler),
            now = { scope.currentTime }
        )
    }

    private fun run(block: suspend TestScope.(Rig) -> Unit) = runTest {
        val rig = Rig(this)
        block(rig)
    }

    private fun ids(keys: List<String>) = keys.map { it.split('|')[1] }

    @Test
    fun whatComesNextGoesFirstThenMoreOfTheWave() = run { rig ->
        rig.upcoming = listOf(yandex("next1"), yandex("next2"))
        rig.more = listOf(yandex("wave1"))
        rig.keeper().start()

        advanceTimeBy(3_500)

        assertEquals(listOf("next1", "next2", "wave1"), rig.resolved.toList())
        assertEquals(listOf("next1", "next2", "wave1"), ids(rig.ahead.saved))
        assertEquals("each is told what it is before it is saved", listOf("next1", "next2", "wave1"), rig.told.toList())
        assertEquals(listOf("next1", "next2", "wave1"), rig.stored.toList())
    }

    @Test
    fun aJellyfinQueueIsFilledToo() = run { rig ->
        rig.upcoming = listOf(jellyfin("j1"), jellyfin("j2"))
        rig.keeper().start()

        advanceTimeBy(2_500)

        assertEquals(listOf("j1", "j2"), ids(rig.ahead.saved))
    }

    @Test
    fun theNextTrackIsPacedOneSecondApart() = run { rig ->
        rig.upcoming = listOf(yandex("a"), yandex("b"), yandex("c"))
        rig.keeper().start()

        advanceTimeBy(10_000)

        assertEquals(listOf(0L, 1_000L, 2_000L), rig.ahead.savedAt.toList())
    }

    @Test
    fun radioLocalDownloadedHeldAndThePlayingAndNextTracksAreLeftAlone() = run { rig ->
        rig.upcoming = listOf(
            radio("station"), local("file"), yandex("mine"), yandex("have"), yandex("now"), yandex("soon"), yandex("far")
        )
        rig.downloaded = setOf("mine")
        rig.held = setOf("have")
        rig.playingOrNext = setOf("now", "soon")
        rig.keeper().start()

        advanceTimeBy(3_000)

        assertEquals(listOf("far"), rig.resolved.toList())
        assertEquals(listOf("far"), ids(rig.ahead.saved))
    }

    @Test
    fun aStreamThatIsAFileOnTheDeviceIsNotSavedAndNotAskedAgain() = run { rig ->
        rig.upcoming = listOf(yandex("copy"), yandex("far"))
        rig.asLocalFile = setOf("copy")
        rig.keeper().start()

        advanceTimeBy(5 * 60_000)

        assertEquals(listOf("copy", "far"), rig.resolved.toList())
        assertEquals(listOf("far"), ids(rig.ahead.saved))
    }

    @Test
    fun nothingIsSavedWhileItMayNotFill() = run { rig ->
        rig.may.value = false
        rig.upcoming = listOf(yandex("next"))
        rig.keeper().start()

        advanceTimeBy(60_000)

        assertTrue(rig.resolved.isEmpty())
        assertTrue(rig.ahead.saved.isEmpty())

        rig.may.value = true
        advanceTimeBy(100)
        assertEquals(listOf("next"), ids(rig.ahead.saved))
    }

    @Test
    fun itStopsOnceItMayNotFillAnymoreAfterAShortGrace() = run { rig ->
        rig.upcoming = (1..50).map { yandex("t$it") }
        rig.keeper().start()
        advanceTimeBy(2_500)
        rig.may.value = false

        advanceTimeBy(CacheKeeper.STOP_GRACE_MS + 1_000)
        val after = rig.ahead.saved.size
        advanceTimeBy(60_000)

        assertEquals("nothing more after the grace", after, rig.ahead.saved.size)
        assertTrue("a track went on during the grace", after in 3..13)
    }

    @Test
    fun offSavesNothingAndStoppingItEmptiesNothing() = run { rig ->
        rig.limit.value = 0L
        rig.upcoming = listOf(yandex("next"))
        rig.keeper().start()

        advanceTimeBy(60_000)
        assertTrue(rig.ahead.saved.isEmpty())

        rig.limit.value = 5L * 1024 * 1024 * 1024
        advanceTimeBy(100)
        assertEquals(1, rig.ahead.saved.size)

        rig.limit.value = 0L
        advanceTimeBy(CacheKeeper.STOP_GRACE_MS + 1_000)
        assertTrue("the keeper never removes anything itself: the cache's own limit does", rig.ahead.removed.isEmpty())
    }

    @Test
    fun unlimitedSavesAsLongAsThereIsRoomOnTheDisk() = run { rig ->
        rig.limit.value = Long.MAX_VALUE
        rig.ahead.used = 40L * 1024 * 1024 * 1024
        rig.upcoming = listOf(yandex("a"), yandex("b"))
        rig.keeper().start()

        advanceTimeBy(2_500)

        assertEquals(listOf("a", "b"), ids(rig.ahead.saved))
    }

    @Test
    fun itWaitsWhileThePlayingStreamNeedsTheLine() = run { rig ->
        rig.needsTheLine = true
        rig.upcoming = listOf(yandex("a"))
        rig.keeper().start()

        advanceTimeBy(30_000)
        assertTrue("not a request while the playing stream needs the line", rig.resolved.isEmpty())
        assertEquals(0, rig.ahead.floorAsked.get())

        rig.needsTheLine = false
        advanceTimeBy(CacheKeeper.LINE_POLL_MS + 100)

        assertEquals(listOf("a"), ids(rig.ahead.saved))
    }

    @Test
    fun theFloorStopsItAndItLooksAgainOnlyOnceAMinute() = run { rig ->
        rig.ahead.floorOk = false
        rig.upcoming = listOf(yandex("a"))
        rig.keeper().start()

        advanceTimeBy(5 * 60_000)

        assertTrue(rig.resolved.isEmpty())
        assertTrue("one look a minute, not a loop: ${rig.ahead.floorAsked.get()}", rig.ahead.floorAsked.get() <= 6)

        rig.ahead.floorOk = true
        advanceTimeBy(CacheKeeper.IDLE_MS + 100)
        assertEquals(listOf("a"), ids(rig.ahead.saved))
    }

    @Test
    fun theSizeLimitStopsItAndNeverGivesUpWhatIsAhead() = run { rig ->
        rig.ahead.roomOk = false
        rig.upcoming = listOf(yandex("a"), yandex("b"))
        rig.more = listOf(yandex("w"))
        rig.keeper().start()

        advanceTimeBy(5 * 60_000)

        assertTrue(rig.resolved.isEmpty())
        assertTrue("one look a minute: ${rig.ahead.roomAsked.get()}", rig.ahead.roomAsked.get() <= 6)
        assertEquals(
            "the queue and the wave are what the keeper keeps",
            setOf("acc|a|", "acc|b|", "acc|w|"), rig.ahead.lastKeep
        )
    }

    @Test
    fun aBigTrackThatRanPastTheLimitDoesNotStay() = run { rig ->
        rig.ahead.fits = false
        rig.upcoming = listOf(yandex("big"))
        rig.keeper().start()

        advanceTimeBy(2_000)

        assertEquals(listOf("acc|big|q"), rig.ahead.removed.toList())
    }

    @Test
    fun aFailedFetchGoesToTheNextTrackAndIsTriedAgainLaterNotInALoop() = run { rig ->
        rig.upcoming = listOf(yandex("bad"), yandex("good"))
        rig.ahead.outcome = { if (it.cacheKey == "acc|bad|q") AheadCache.Save.FAILED else AheadCache.Save.SAVED }
        rig.keeper().start()

        advanceTimeBy(9 * 60_000)
        assertEquals("tried once, then left alone for a while", 1, ids(rig.ahead.saved).count { it == "bad" })
        assertEquals(1, ids(rig.ahead.saved).count { it == "good" })

        advanceTimeBy(3 * 60_000)
        assertEquals("tried again later", 2, ids(rig.ahead.saved).count { it == "bad" })
    }

    @Test
    fun aTrackWithNoStreamIsTriedAgainLaterToo() = run { rig ->
        rig.upcoming = listOf(yandex("gone"), yandex("next"))
        rig.unresolvable = setOf("gone")
        rig.keeper().start()

        advanceTimeBy(9 * 60_000)

        assertEquals(1, rig.resolved.count { it == "gone" })
        assertEquals(listOf("next"), ids(rig.ahead.saved))
    }

    @Test
    fun aTrackThatBecomesTheNextOneIsDroppedFromTheFetchAndNotCountedAsAFailure() = run { rig ->
        rig.upcoming = listOf(yandex("a"), yandex("b"))
        rig.ahead.inSave = { if (it.cacheKey == "acc|a|q") rig.playingOrNext = setOf("a") }
        rig.keeper().start()

        advanceTimeBy(3_000)

        assertEquals("a was stopped when it became the next one; b went on", listOf("a", "b"), ids(rig.ahead.saved))
        assertTrue(rig.ahead.removed.isEmpty())
        assertTrue(rig.reports.any { it.startsWith("a: ahead: stopped") })
    }

    @Test
    fun aTrackThatIsDownloadedWhileItIsFetchedIsNotKeptAndNeverSavedAgain() = run { rig ->
        rig.upcoming = listOf(yandex("a"))
        rig.ahead.inSave = { rig.downloaded = setOf("a") }
        rig.ahead.outcome = { AheadCache.Save.SAVED }
        rig.keeper().start()
        // The fake stops a save of a downloaded track, as the writer does: nothing is left to remove
        advanceTimeBy(5 * 60_000)

        assertEquals(1, rig.ahead.saved.size)
        assertEquals(1, rig.resolved.size)
    }

    @Test
    fun aSavedTrackThatCameToADownloadMeanwhileGoesAgain() = run { rig ->
        rig.upcoming = listOf(yandex("a"))
        var late = false
        rig.ahead.outcome = {
            late = true
            rig.downloaded = setOf("a")
            AheadCache.Save.SAVED
        }
        rig.keeper().start()

        advanceTimeBy(2_000)

        assertTrue(late)
        assertEquals(listOf("acc|a|q"), rig.ahead.removed.toList())
    }

    @Test
    fun nothingIsSavedBeforeTheCacheKnowsWhatItHolds() = run { rig ->
        rig.ahead.isReady = false
        rig.upcoming = listOf(yandex("a"))
        rig.keeper().start()

        advanceTimeBy(30_000)
        assertTrue(rig.resolved.isEmpty())

        rig.ahead.isReady = true
        advanceTimeBy(2_500)
        assertEquals(listOf("a"), ids(rig.ahead.saved))
    }

    @Test
    fun withNothingLeftToSaveItAsksForMoreOfTheWaveOnceThenWaits() = run { rig ->
        var asked = 0
        rig.upcoming = emptyList()
        rig.fetchMore = {
            asked++
            if (asked == 1) {
                rig.more = listOf(yandex("fresh"))
                true
            } else {
                false
            }
        }
        rig.keeper().start()

        advanceTimeBy(5_000)
        assertEquals(listOf("fresh"), ids(rig.ahead.saved))
        assertEquals("asked again only after the idle wait", 1, asked)

        advanceTimeBy(CacheKeeper.IDLE_MS + 5_000)
        assertEquals(2, asked)
        advanceTimeBy(CacheKeeper.IDLE_MS)
        assertEquals("one ask a minute at most", 3, asked)
    }

    @Test
    fun aTrackAlreadyCompleteIsNotAskedAgain() = run { rig ->
        rig.upcoming = listOf(yandex("a"))
        rig.ahead.outcome = { AheadCache.Save.ALREADY }
        rig.keeper().start()

        advanceTimeBy(5 * 60_000)

        assertEquals(1, rig.ahead.saved.size)
    }

    @Test
    fun theLoopYieldsInsideAWaitingSaveToo() = run { rig ->
        // A save that has to give way waits inside the writer, on its own thread: the keeper's loop is only suspended
        rig.upcoming = listOf(yandex("a"))
        rig.ahead.inSave = { delay(20_000) }
        rig.keeper().start()
        runCurrent()

        advanceTimeBy(10_000)
        assertEquals(1, rig.ahead.saved.size)
        assertTrue("not saved yet", rig.stored.isEmpty())

        advanceTimeBy(11_000)
        assertEquals(listOf("a"), rig.stored.toList())
    }
}
