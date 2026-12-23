package org.tegro.yamp.data.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The short main-thread lag monitor with a fake clock and a fake looper (docs/anr-watchdog.md, "Short lags"). */
class MainLagMonitorTest {
    private var now = 0L
    private var enabled = true
    private val lines = mutableListOf<String>()

    /** The pending tick and when it is due: the looper runs it only when the test says. */
    private class FakeLooper : MainLagMonitor.Scheduler {
        var task: Runnable? = null
        var dueIn = 0L
        var posts = 0
        override fun postDelayed(task: Runnable, delayMs: Long) {
            this.task = task
            dueIn = delayMs
            posts++
        }

        override fun remove(task: Runnable) {
            if (this.task === task) this.task = null
        }
    }

    private val looper = FakeLooper()
    private val monitor = MainLagMonitor({ now }, looper, { enabled }, { lines += it }, { "{ctx}" })

    /** The looper runs the pending tick [late] ms after it was due. */
    private fun runTick(late: Long = 0L) {
        now += looper.dueIn + late
        val task = looper.task ?: error("no tick pending")
        looper.task = null
        task.run()
    }

    @Test
    fun nothingIsPostedWhileNothingPlays() {
        monitor.setPlaying(false)
        assertNull(looper.task)
        assertEquals(0, looper.posts)
        assertFalse(monitor.isRunning)
        assertEquals(0L, monitor.lagNowMs())
    }

    @Test
    fun withTheLogOffItNeverStartsAndASwitchedOffLogEndsIt() {
        enabled = false
        monitor.setPlaying(true)
        assertEquals(0, looper.posts)

        enabled = true
        monitor.setPlaying(true)
        assertEquals(1, looper.posts)
        enabled = false
        runTick()
        assertNull("no further tick", looper.task)
        assertFalse(monitor.isRunning)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun aTickEveryQuarterSecondWhilePlayingAndTheStopRemovesIt() {
        monitor.setPlaying(true)
        assertEquals(MainLagMonitor.TICK_MS, looper.dueIn)
        repeat(3) { runTick() }
        assertEquals(4, looper.posts)
        monitor.setPlaying(false)
        assertNull(looper.task)
        assertFalse(monitor.isRunning)
        assertEquals(0L, monitor.lagNowMs())
    }

    @Test
    fun aTickThatIsOnTimeOrLessThanThreeHundredMsLateWritesNothing() {
        monitor.setPlaying(true)
        runTick()
        runTick(late = MainLagMonitor.LAG_MS - 1)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun aLateTickWritesTheLagWithTheContext() {
        monitor.setPlaying(true)
        runTick(late = 412L)
        assertEquals(listOf("lag 412 ms {ctx}"), lines)
    }

    @Test
    fun linesAreRateLimitedAndTheOnesLeftOutAreCounted() {
        monitor.setPlaying(true)
        runTick(late = 500L)
        runTick(late = 400L) // 650 ms after the line: left out
        assertEquals(1, lines.size)
        runTick(late = 900L) // over a second after the line
        assertEquals(2, lines.size)
        assertEquals("lag 900 ms (+1 more) {ctx}", lines.last())
    }

    @Test
    fun theLagOfTheTickPendingNowIsHowFarPastItsTimeItIs() {
        monitor.setPlaying(true)
        assertEquals(0L, monitor.lagNowMs())
        now += MainLagMonitor.TICK_MS
        assertEquals(0L, monitor.lagNowMs())
        now += 700L
        assertEquals(700L, monitor.lagNowMs())
    }
}
