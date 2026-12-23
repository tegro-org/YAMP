package org.tegro.yamp.data.player

import android.media.AudioAttributes
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.diagnostics.PlaybackTrace
import java.util.concurrent.Executor

/** One FOCUS line per audio-focus callback, written off the main thread, and never able to disturb the listener. */
class FocusDiagnosticsTest {
    private var now = 123_456L
    private val trace = PlaybackTrace({ now }, {})
    private val lines = mutableListOf<String>()
    private val queued = mutableListOf<Runnable>()
    private val offMain = Executor { queued += it }
    private var lag = 0L
    private var settings = true to false
    private var state: FocusDiagnostics.AudioState? = FocusDiagnostics.AudioState(AudioManager.MODE_NORMAL, true, listOf(AudioAttributes.USAGE_MEDIA))
    private var audioReads = 0

    private fun diagnostics(write: (String) -> Unit = { lines += it }) = FocusDiagnostics(
        trace = trace,
        lagNowMs = { lag },
        settings = { settings },
        audio = { audioReads++; state ?: error("the platform did not answer") },
        write = write,
        offMain = offMain
    )

    private fun drain() {
        queued.toList().forEach { it.run() }
        queued.clear()
    }

    @Test
    fun everyCallbackGivesOneLineWithTheCodeTheClockTheLagTheModeTheFlagsAndTheSounds() {
        val d = diagnostics()
        lag = 37L
        state = FocusDiagnostics.AudioState(
            AudioManager.MODE_NORMAL, true,
            listOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        )
        d.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        drain()
        assertEquals(
            listOf(
                "CAN_DUCK(-3) t=123456 lag=37ms mode=NORMAL music=yes ducked=no duck_setting=on resume_setting=off active=MEDIA,NAVIGATION"
            ),
            lines
        )

        trace.ducked = true
        settings = false to true
        state = FocusDiagnostics.AudioState(AudioManager.MODE_IN_CALL, false, emptyList())
        now += 10
        d.onChange(AudioManager.AUDIOFOCUS_GAIN)
        d.onChange(AudioManager.AUDIOFOCUS_LOSS)
        d.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        d.onChange(42)
        drain()
        assertEquals(5, lines.size)
        assertEquals("GAIN(1) t=123466 lag=37ms mode=IN_CALL music=no ducked=yes duck_setting=off resume_setting=on active=none", lines[1])
        assertTrue(lines[2], lines[2].startsWith("LOSS(-1) "))
        assertTrue(lines[3], lines[3].startsWith("TRANSIENT(-2) "))
        assertTrue(lines[4], lines[4].startsWith("code 42(42) "))
    }

    @Test
    fun theCallbackItselfOnlyReadsCheapStateTheBinderCallsWaitForTheOtherThread() {
        val d = diagnostics()
        d.onChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals("nothing platform-side was read on the caller's thread", 0, audioReads)
        assertTrue("nothing written yet", lines.isEmpty())
        drain()
        assertEquals(1, audioReads)
        assertEquals(1, lines.size)
    }

    @Test
    fun theTraceKnowsTheLastEventAtOnceForTheLinesThatFollow() {
        val d = diagnostics()
        d.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(trace.context(), trace.context().startsWith("{focus TRANSIENT 0 ms ago"))
    }

    @Test
    fun aPlatformThatCannotAnswerOrALogThatFailsNeverReachesTheListener() {
        state = null
        val d = diagnostics()
        d.onChange(AudioManager.AUDIOFOCUS_LOSS)
        drain()
        assertEquals("a line with question marks", 1, lines.size)
        assertTrue(lines[0], "mode=? music=? " in lines[0] && lines[0].endsWith("active=?"))

        val failing = diagnostics { error("disk full") }
        failing.onChange(AudioManager.AUDIOFOCUS_GAIN)
        drain() // does not throw
        assertFalse(queued.any())
    }

    @Test
    fun usagesHaveWordsAndTheRestAreNumbers() {
        assertEquals("MEDIA", FocusDiagnostics.usageName(AudioAttributes.USAGE_MEDIA))
        assertEquals("NAVIGATION", FocusDiagnostics.usageName(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE))
        assertEquals("ASSISTANT", FocusDiagnostics.usageName(16))
        assertEquals("u99", FocusDiagnostics.usageName(99))
    }
}
