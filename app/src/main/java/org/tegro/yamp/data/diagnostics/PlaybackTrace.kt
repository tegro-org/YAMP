package org.tegro.yamp.data.diagnostics

import android.os.SystemClock
import org.tegro.yamp.domain.account.AccountId
import java.util.concurrent.atomic.AtomicIntegerArray
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What was going on around a playback line, kept in memory for the diagnostic log only (docs/diagnostic-log.md, "Why did the
 * music stick"): the last audio-focus event, whether the sound is ducked, the link state, which background jobs run, the account
 * a track was resolved under, and the `SLOW` lines of work that took long. Nothing here is ever read to decide anything: the
 * players, the focus listener and the queue only write into it (a volatile field or a counter), and the journal and the log read
 * it when a line is written. Cheap and thread-safe: no locks on a hot path, no disk, no allocation per write.
 */
@Singleton
class PlaybackTrace internal constructor(
    private val clock: () -> Long,
    /** One line of the diagnostic log, tag `SLOW`. May be called from any thread. */
    private val sink: (String) -> Unit
) {
    @Inject
    constructor(log: DiagnosticLog) : this(SystemClock::elapsedRealtime, { log.event(SLOW_TAG, it) })

    /** The jobs that may take the main thread's or the disk's time while the music plays. */
    enum class Bg(val mark: String) { COVERS("cover"), DOWNLOAD("dl"), LIKES("likes"), REFRESH("refresh") }

    /** [SystemClock.elapsedRealtime] (or the test's clock): what the lines measure with. */
    fun now(): Long = clock()

    @Volatile
    private var focusKind: String? = null

    @Volatile
    private var focusAt = 0L

    /** An audio-focus change arrived (its short name: GAIN, LOSS, TRANSIENT, CAN_DUCK). */
    fun focus(kind: String) {
        focusKind = kind
        focusAt = clock()
    }

    /** The sound is ducked (the engine's [setDucked][org.tegro.yamp.domain.repository.PlayerRepository.setDucked] says so). */
    @Volatile
    var ducked = false

    /** The playback link's state (`LinkState` name), as the controller last found it. */
    @Volatile
    var link = "GOOD"

    private val running = AtomicIntegerArray(Bg.entries.size)

    fun begin(work: Bg) {
        running.incrementAndGet(work.ordinal)
    }

    fun end(work: Bg) {
        if (running.decrementAndGet(work.ordinal) < 0) running.set(work.ordinal, 0)
    }

    /** `cover+dl` for the jobs that run now; empty when none does. */
    fun background(): String = Bg.entries.filter { running.get(it.ordinal) > 0 }.joinToString("+") { it.mark }

    /**
     * The tail of a playback line: `{focus GAIN 12 s ago, ducked, link GOOD, bg cover+dl}`. The focus part is missing before the
     * first focus event, `ducked` and `bg` when there is nothing to say. A few dozen characters.
     */
    fun context(): String {
        val parts = ArrayList<String>(4)
        focusKind?.let { parts += "focus $it ${age(clock() - focusAt)} ago" }
        if (ducked) parts += "ducked"
        parts += "link $link"
        background().takeIf { it.isNotEmpty() }?.let { parts += "bg $it" }
        return parts.joinToString(", ", "{", "}")
    }

    private val resolved = object : LinkedHashMap<String, String>(RESOLVED_KEPT * 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > RESOLVED_KEPT
    }

    /** A stream for [trackId] is being resolved under [account] (null: none): remembered for the START / TIMING lines. */
    fun resolved(trackId: String, account: AccountId?) {
        val tag = tag(account)
        synchronized(resolved) { resolved[trackId] = tag }
    }

    /** `account yandex#1a2b3c4d` for the account [trackId] was last resolved under; `account ?` when no resolution was seen. */
    fun accountOf(trackId: String?): String = "account " + (trackId?.let { synchronized(resolved) { resolved[it] } } ?: "?")

    private val slowAt = HashMap<String, Long>()
    private val slowSuppressed = HashMap<String, Int>()

    /**
     * `SLOW` line `what took N ms` when the work begun at [startedAt] (this trace's [now]) took [thresholdMs] or more. At most one
     * line per [what] and [SLOW_RATE_MS]; the ones left out are counted into the next. [detail] is a short note, e.g. the lock wait.
     */
    fun slow(what: String, startedAt: Long, thresholdMs: Long = SLOW_MS, detail: String? = null) {
        val end = clock()
        val took = end - startedAt
        if (took < thresholdMs) return
        val more: Int
        synchronized(slowAt) {
            val last = slowAt[what]
            if (last != null && end - last < SLOW_RATE_MS) {
                slowSuppressed[what] = (slowSuppressed[what] ?: 0) + 1
                return
            }
            slowAt[what] = end
            more = slowSuppressed.remove(what) ?: 0
        }
        sink("$what took $took ms" + (detail?.let { " ($it)" } ?: "") + (if (more > 0) " (+$more more)" else "") + " " + context())
    }

    companion object {
        const val SLOW_TAG = "SLOW"

        /** Work that takes this long is worth a line. */
        const val SLOW_MS = 200L

        /** One `SLOW` line per kind of work and this long. */
        const val SLOW_RATE_MS = 1_000L

        private const val RESOLVED_KEPT = 8

        /** A trace that is not wired to a log: for what is built without Hilt (tests, previews). */
        val NONE = PlaybackTrace({ 0L }, {})

        /** `yandex#1a2b3c4d`, the provider and the hash of the account's own id (a Yandex uid: the tag of the PLUS lines); `null` for none. Never a name or a token. */
        fun tag(account: AccountId?): String =
            account?.let { (it.provider?.key ?: "other") + logHash(it.id) } ?: "null"

        /** `412 ms`, `3.2 s`, `12 s`, `4 min`. */
        fun age(ms: Long): String = when {
            ms < 1_000L -> "$ms ms"
            ms < 10_000L -> "${ms / 100 / 10.0} s"
            ms < 60_000L -> "${ms / 1_000L} s"
            else -> "${ms / 60_000L} min"
        }
    }
}
