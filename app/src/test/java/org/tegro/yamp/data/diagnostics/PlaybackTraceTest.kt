package org.tegro.yamp.data.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId

/** The context a playback line carries in the diagnostic log, and the `SLOW` lines (docs/diagnostic-log.md). */
class PlaybackTraceTest {
    private var now = 1_000L
    private val lines = mutableListOf<String>()
    private val trace = PlaybackTrace({ now }, { lines += it })

    @Test
    fun beforeAnyEventTheContextHasOnlyTheLink() {
        assertEquals("{link GOOD}", trace.context())
    }

    @Test
    fun theContextNamesTheLastFocusEventWithItsAgeTheDuckTheLinkAndTheBackgroundJobs() {
        trace.focus("CAN_DUCK")
        trace.ducked = true
        trace.link = "WEAK"
        trace.begin(PlaybackTrace.Bg.COVERS)
        trace.begin(PlaybackTrace.Bg.DOWNLOAD)
        now += 3_240L
        assertEquals("{focus CAN_DUCK 3.2 s ago, ducked, link WEAK, bg cover+dl}", trace.context())

        trace.end(PlaybackTrace.Bg.COVERS)
        trace.end(PlaybackTrace.Bg.DOWNLOAD)
        trace.ducked = false
        trace.focus("GAIN")
        now += 250L
        assertEquals("{focus GAIN 250 ms ago, link WEAK}", trace.context())
        now += 125_000L
        assertEquals("{focus GAIN 2 min ago, link WEAK}", trace.context())
    }

    @Test
    fun aJobThatRunsTwiceAtOnceIsOverOnlyWhenBothEnd() {
        trace.begin(PlaybackTrace.Bg.LIKES)
        trace.begin(PlaybackTrace.Bg.LIKES)
        trace.end(PlaybackTrace.Bg.LIKES)
        assertEquals("likes", trace.background())
        trace.end(PlaybackTrace.Bg.LIKES)
        trace.end(PlaybackTrace.Bg.LIKES) // an end too many never leaves it counted negative
        assertEquals("", trace.background())
        trace.begin(PlaybackTrace.Bg.REFRESH)
        assertEquals("refresh", trace.background())
    }

    @Test
    fun theAccountOfATrackIsAHashedTagOrNullOrUnknownNeverTheId() {
        trace.resolved("1", AccountId.yandex("98765"))
        trace.resolved("2", null)
        val tag = trace.accountOf("1")
        assertEquals("account yandex" + logHash("98765"), tag)
        assertFalse(tag, "98765" in tag)
        assertEquals("account null", trace.accountOf("2"))
        assertEquals("account ?", trace.accountOf("3"))
        assertEquals("account ?", trace.accountOf(null))
        assertTrue(PlaybackTrace.tag(AccountId.jellyfin("srv", "usr")).startsWith("jellyfin#"))
        assertTrue(PlaybackTrace.tag(AccountId.local()).startsWith("local#"))
    }

    @Test
    fun onlyTheLastFewResolutionsAreKept() {
        repeat(20) { trace.resolved("t$it", AccountId.yandex("1")) }
        assertEquals("account ?", trace.accountOf("t0"))
        assertTrue(trace.accountOf("t19").startsWith("account yandex#"))
    }

    @Test
    fun workUnderTheThresholdWritesNothingAndOverItOneLineWithItsContext() {
        val start = now
        now += PlaybackTrace.SLOW_MS - 1
        trace.slow("QueueManager.moveCursor", start)
        assertEquals(emptyList<String>(), lines)

        now += 1
        trace.slow("QueueManager.moveCursor", start, detail = "lock wait 150 ms")
        assertEquals(listOf("QueueManager.moveCursor took 200 ms (lock wait 150 ms) {link GOOD}"), lines)
    }

    @Test
    fun slowLinesAreRateLimitedPerKindOfWorkAndTheOnesLeftOutAreCounted() {
        fun slowRun(what: String) {
            val start = now
            now += 300L
            trace.slow(what, start)
        }
        slowRun("a")
        slowRun("a") // 300 ms later: left out
        slowRun("b") // another kind: its own line
        slowRun("a") // 900 ms after the first: still left out
        assertEquals(2, lines.size)
        now += 600L
        slowRun("a")
        assertEquals(3, lines.size)
        assertTrue(lines.last(), "(+2 more)" in lines.last())
    }
}
