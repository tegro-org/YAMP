package org.tegro.yamp.data.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.tegro.yamp.data.diagnostics.logHash
import org.tegro.yamp.utils.normalizeCoverKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the image loader's lookups of local covers did, for the journal (tag `COVERS`): the first miss of each cover key with its reason, and
 * one counter line per period while the counters moved. It answers "why is this cover not offline" from the device's log without a
 * debugger. Nothing that names a server, an account or an item is ever written: a key is shown as the first 8 hex characters of the
 * SHA-256 of its [normalizeCoverKey] form (`key#1a2b3c4d`, the same tag every time, whatever host or size the URL had).
 *
 * Called from the image loader, so possibly the main thread: a call is an atomic update, a set insert and at most one coroutine launch;
 * the key is normalised and hashed, and the line is handed to the [journal], on [scope] (which must not be the main thread). The
 * journal itself writes on its own thread.
 *
 *  - `miss no-entry key#…`: no download row has an image for this key. `miss file-missing key#…`: a row has, the file is not on the disk.
 *  - `lookups 60s: hit 40, no-entry 12, file-missing 0`: the counts since the last such line, written only when something was counted.
 *
 * Each reason shows at most [MAX_KEYS] distinct keys per process, so a screen full of streamed covers (all `no-entry`) cannot use up the
 * budget of the rare `file-missing`.
 */
internal class CoverLookupStats(
    private val journal: (String) -> Unit,
    private val scope: CoroutineScope,
    private val periodMs: Long = PERIOD_MS
) {
    private val hits = AtomicInteger()
    private val noEntries = AtomicInteger()
    private val fileMissings = AtomicInteger()

    /** What the last counter line already counted (touched under [this]). */
    private var reportedHits = 0
    private var reportedNoEntries = 0
    private var reportedFileMissings = 0

    private val ticking = AtomicBoolean(false)

    /** The raw covers (reason and URL) already handed to the logger: a repeat costs a set lookup and nothing else. Bounded. */
    private val offered = ConcurrentHashMap.newKeySet<String>()

    /** The key tags shown so far, per reason. */
    private val shown = mapOf(NO_ENTRY to HashSet<String>(), FILE_MISSING to HashSet<String>())

    fun hit() {
        hits.incrementAndGet()
        startTicker()
    }

    fun noEntry(cover: String) {
        noEntries.incrementAndGet()
        startTicker()
        offer(NO_ENTRY, cover)
    }

    fun fileMissing(cover: String) {
        fileMissings.incrementAndGet()
        startTicker()
        offer(FILE_MISSING, cover)
    }

    private fun offer(reason: String, cover: String) {
        if (offered.size >= MAX_OFFERED || !offered.add("$reason $cover")) return
        scope.launch { firstMiss(reason, cover) }
    }

    private fun firstMiss(reason: String, cover: String) {
        val tag = "key" + logHash(normalizeCoverKey(cover))
        val seen = shown.getValue(reason)
        synchronized(seen) {
            if (seen.size >= MAX_KEYS || !seen.add(tag)) return
        }
        journal("miss $reason $tag")
    }

    /** The counter line if anything was counted since the last one. Also what the ticker calls every period. */
    fun flush() {
        synchronized(this) {
            val h = hits.get()
            val n = noEntries.get()
            val f = fileMissings.get()
            if (h == reportedHits && n == reportedNoEntries && f == reportedFileMissings) return
            journal("lookups ${periodMs / 1000}s: hit ${h - reportedHits}, no-entry ${n - reportedNoEntries}, file-missing ${f - reportedFileMissings}")
            reportedHits = h
            reportedNoEntries = n
            reportedFileMissings = f
        }
    }

    /** One timer for the process, started by the first lookup: a process that never loads a cover has none. */
    private fun startTicker() {
        if (!ticking.compareAndSet(false, true)) return
        scope.launch {
            while (isActive) {
                delay(periodMs)
                flush()
            }
        }
    }

    companion object {
        const val NO_ENTRY = "no-entry"
        const val FILE_MISSING = "file-missing"
        const val MAX_KEYS = 30
        private const val MAX_OFFERED = MAX_KEYS * 16
        const val PERIOD_MS = 60_000L
    }
}
