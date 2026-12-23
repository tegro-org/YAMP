package org.tegro.yamp.data.diagnostics

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tells how late the main thread runs while a track plays (docs/diagnostic-log.md, "Why did the music stick"): the 4 s watchdog cannot see a
 * main thread that stands still for half a second, which is enough to make the music stick. While the music plays and the
 * diagnostic log is on, one tick is posted to the main looper every [TICK_MS]; a tick that runs [LAG_MS] or more after its time
 * writes `WATCHDOG lag N ms {context}`. The same tick gives [lagNowMs]: how long the tick pending right now is overdue, which the
 * `FOCUS` line of the focus listener reads on the main thread (a focus callback that arrives while the looper is behind finds the
 * tick overdue).
 *
 * Cost: one `Handler` message of an already allocated `Runnable` four times a second, on the main thread, a few microseconds
 * each, and only while a track plays with the log on; stopped the moment the music or the log stops. It never starts when nothing
 * plays and it is independent of [MainThreadWatchdog] (its own thread, off in release by default).
 */
@Singleton
class MainLagMonitor internal constructor(
    /** A steady clock that does not run while the device sleeps (`uptimeMillis`): a sleep is no lag. */
    private val clock: () -> Long,
    private val scheduler: Scheduler,
    /** The diagnostic log is on (the setting, followed live). */
    private val enabled: () -> Boolean,
    private val write: (String) -> Unit,
    /** The tail of a line: what was going on ([PlaybackTrace.context]). */
    private val context: () -> String
) {
    /** The main looper's queue, as far as the monitor needs it. */
    interface Scheduler {
        fun postDelayed(task: Runnable, delayMs: Long)
        fun remove(task: Runnable)
    }

    @Inject
    constructor(log: DiagnosticLog, trace: PlaybackTrace) : this(
        SystemClock::uptimeMillis,
        object : Scheduler {
            private val main by lazy { Handler(Looper.getMainLooper()) }
            override fun postDelayed(task: Runnable, delayMs: Long) {
                main.postDelayed(task, delayMs)
            }

            override fun remove(task: Runnable) = main.removeCallbacks(task)
        },
        { log.enabled },
        { log.event(TAG, it) },
        trace::context
    )

    /** When the pending tick is due; 0 while none is pending. Written on the main thread, read on any. */
    @Volatile
    private var dueAt = 0L

    /** Whether the music plays (main thread). */
    private var playing = false
    private var ticking = false
    private var lastLineAt = -LINE_RATE_MS
    private var suppressed = 0

    private val tick = Runnable { onTick() }

    /**
     * The music starts or stops sounding. Main thread, like the tick; idempotent. Starts only with the log on: a log that is
     * switched on while the music plays is picked up at the next start.
     */
    fun setPlaying(isPlaying: Boolean) {
        playing = isPlaying
        if (isPlaying && !ticking && enabled()) {
            ticking = true
            schedule()
        } else if (!isPlaying && ticking) {
            stop()
        }
    }

    /** How late the pending tick is right now (0 when on time or when nothing is monitored). Any thread; one volatile read. */
    fun lagNowMs(): Long {
        val due = dueAt
        return if (due == 0L) 0L else (clock() - due).coerceAtLeast(0L)
    }

    /** Whether a tick is pending: false while nothing plays (the monitor costs nothing then). */
    val isRunning: Boolean get() = ticking

    private fun schedule() {
        dueAt = clock() + TICK_MS
        scheduler.postDelayed(tick, TICK_MS)
    }

    private fun stop() {
        ticking = false
        dueAt = 0L
        scheduler.remove(tick)
    }

    private fun onTick() {
        val now = clock()
        val late = now - dueAt
        if (!playing || !enabled()) {
            stop()
            return
        }
        if (late >= LAG_MS) report(now, late)
        schedule()
    }

    private fun report(now: Long, late: Long) {
        if (now - lastLineAt < LINE_RATE_MS) {
            suppressed++
            return
        }
        lastLineAt = now
        val more = if (suppressed > 0) " (+$suppressed more)" else ""
        suppressed = 0
        write("lag $late ms$more ${context()}")
    }

    companion object {
        /** The tag of the diagnostic log line (the watchdog's own). */
        const val TAG = "WATCHDOG"

        /** How often the tick runs. */
        const val TICK_MS = 250L

        /** A tick this late is a line. */
        const val LAG_MS = 300L

        /** At most one line per this long; the others are counted into the next. */
        const val LINE_RATE_MS = 1_000L
    }
}
