package org.tegro.yamp.data.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.queue.service

/**
 * What the [CacheKeeper] asks of the Playback cache to save a track ahead (docs/playback-cache.md, "Prefetch"). Everything
 * but [ready] takes the cache's lock or asks the disk: IO only, never the main thread. [StreamCache] is behind the
 * implementation ([AheadWriter]); the interface lets the keeper's order and pacing be tested without a cache.
 */
interface AheadCache {
    enum class Save {
        /** Every byte of the stream is in the cache now. */
        SAVED,

        /** It was there already: nothing was fetched. */
        ALREADY,

        /** Stopped on purpose: the track became the playing or the next one, or a download holds it. Not a failure. */
        ABORTED,

        /** The stream could not be fetched whole (a refused or broken request, nothing written for good). */
        FAILED
    }

    /** The cache is open and its track index built: before that it does not know what it holds. Memory only. */
    val ready: Boolean

    /** Bytes the cache and its parts take now. */
    val usedBytes: Long

    /** The free-space floor (D-A, revised): [expectedBytes] more still leave 1 GB free, at every cache size. */
    fun hasRoomAhead(expectedBytes: Long): Boolean

    /**
     * Room for [expectedBytes] more within the size limit: played tracks go first, then unplayed ones that are not in
     * [keep] (`account|track|` prefixes). Never what is ahead. False when that is not enough.
     */
    fun makeRoomAhead(expectedBytes: Long, keep: Set<String>): Boolean

    /** The cache is within its size limit now. */
    fun fitsLimit(): Boolean

    /** What saving [stream] takes: its length when it has one, else its duration at its bitrate, else an average track. */
    fun expectedBytes(stream: ResolvedStream): Long

    /**
     * Saves the whole of [stream] under its key. [yieldTo] is asked before every request and read: while it is true the
     * save waits (the playing stream has the line). [stopNow] true ends the save at the next read ([Save.ABORTED]).
     * Cancelling the caller ends it too.
     */
    suspend fun save(stream: ResolvedStream, stopNow: () -> Boolean, yieldTo: () -> Boolean): Save

    /** [key] goes with its entry and row. */
    fun remove(key: String)

    /** No cache (tests, nothing wired): it is never ready, nothing is saved. */
    object None : AheadCache {
        override val ready: Boolean = false
        override val usedBytes: Long = 0L
        override fun hasRoomAhead(expectedBytes: Long) = false
        override fun makeRoomAhead(expectedBytes: Long, keep: Set<String>) = false
        override fun fitsLimit() = true
        override fun expectedBytes(stream: ResolvedStream) = StreamCache.AVERAGE_TRACK_BYTES
        override suspend fun save(stream: ResolvedStream, stopNow: () -> Boolean, yieldTo: () -> Boolean) = Save.FAILED
        override fun remove(key: String) = Unit
    }
}

/**
 * Fills the Playback cache along the way, for every provider: one track at a time, while the music plays and the link is
 * good, never while the playing stream needs the line. What comes next in the queue goes first, then more of the wave
 * (Yandex). It is the road reserve's loop and timings moved onto the cache (docs/playback-cache.md, "Prefetch"):
 *
 *  - the stream saved is the one the player would open on the network in use ([resolve]), so a hit costs no traffic;
 *  - a track that is held, downloaded, radio, local, the playing one or the next one (that one is the next-track
 *    cacher's) is left alone;
 *  - room is made by giving up played tracks, never what is ahead (the whole queue and the wave count as ahead, so
 *    the keeper never gives up what it would save again), and nothing is saved under the 1 GB floor;
 *  - a track that failed is tried again [RETRY_FAILED_MS] later, not in a loop.
 *
 * The loop itself runs on the controller's scope and only decides; everything that walks the queue, takes the cache's
 * lock or asks the disk runs on [io].
 */
internal class CacheKeeper(
    private val scope: CoroutineScope,
    private val cache: AheadCache,
    /** The size limit in bytes: 0 is off (the keeper stops), [Long.MAX_VALUE] is unlimited. */
    private val limitBytes: Flow<Long>,
    private val mayFill: Flow<Boolean>,
    private val resolve: suspend (Track) -> ResolvedStream?,
    private val streamNeedsTheLine: () -> Boolean,
    private val upcoming: () -> List<Track>,
    private val moreTracks: () -> List<Track>,
    private val accountOf: (Track) -> String?,
    /** A complete copy as good as the one the player would open (or any, when that is not known) is in the cache. Memory only. */
    private val isHeld: (Track) -> Boolean,
    private val isDownloaded: (String) -> Boolean,
    /** The playing track or the next one, by id. */
    private val isPlayingOrNext: (String) -> Boolean,
    private val fetchMore: suspend () -> Boolean,
    /** Just before a track is saved: what it is is told to the cache, so the offline mix can name it. */
    private val beforeSave: (Track) -> Unit,
    private val onStored: (Track) -> Unit,
    /** What the keeper did with a track, for the journal (`CACHE ahead …`). */
    private val report: (Track, String) -> Unit = { _, _ -> },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    private var filling: Job? = null

    fun start() {
        scope.launch {
            combine(limitBytes, mayFill) { limit, may -> if (may && limit > 0L) limit else 0L }
                .distinctUntilChanged()
                .collectLatest { limit ->
                    if (limit > 0L) {
                        filling?.cancel()
                        filling = scope.launch { fill(limit) }
                    } else {
                        // Track changes flicker the playing state: a save in progress is worth keeping
                        delay(STOP_GRACE_MS)
                        filling?.cancel()
                    }
                }
        }
    }

    private suspend fun fill(limit: Long) {
        val failedAt = HashMap<String, Long>()
        // Tracks that need nothing this run: a resolve that came back as a file on the device, a save that found it all there
        val settled = HashSet<String>()
        var askedForMore = false
        while (true) {
            if (!cache.ready) {
                delay(READY_POLL_MS)
                continue
            }
            // Choosing walks the whole queue and asks the index and the accounts: on IO, not on the controller's thread
            val track = withContext(io) { nextTrack(failedAt, settled) }
            if (track == null) {
                askedForMore = whenNothingToSave(limit, askedForMore)
                continue
            }
            val id = track.idString
            // The playing stream has the line first: nothing is asked of the network or the disk while it needs it
            while (streamNeedsTheLine()) delay(LINE_POLL_MS)
            if (!roomFor(StreamCache.AVERAGE_TRACK_BYTES)) {
                delay(IDLE_MS)
                continue
            }
            val stream = resolve(track)?.takeIf { it.cacheKey != null }
            if (stream == null) {
                report(track, "ahead: no stream")
                failedAt[id] = now()
                delay(AFTER_FAILURE_MS)
                continue
            }
            if (stream.localFile) {
                settled += id
                continue
            }
            if (!roomFor(cache.expectedBytes(stream))) {
                delay(IDLE_MS)
                continue
            }
            saveAhead(track, stream, failedAt, settled)
        }
    }

    /**
     * Nothing to save: asks for more of the wave once (then looks again at once), else waits a minute. True while more was
     * asked for and not waited on since.
     */
    private suspend fun whenNothingToSave(limit: Long, askedForMore: Boolean): Boolean {
        val room = !askedForMore && withContext(io) { cache.usedBytes } + StreamCache.AVERAGE_TRACK_BYTES <= limit
        if (room && tryFetchMore()) return true
        delay(IDLE_MS)
        return false
    }

    /** One track into the cache and what follows it: the pause, the retry later, the drop of what must not stay. */
    private suspend fun saveAhead(track: Track, stream: ResolvedStream, failedAt: MutableMap<String, Long>, settled: MutableSet<String>) {
        val id = track.idString
        val key = checkNotNull(stream.cacheKey)
        beforeSave(track)
        when (cache.save(stream, stopNow = { isPlayingOrNext(id) || isDownloaded(id) }, yieldTo = streamNeedsTheLine)) {
            AheadCache.Save.SAVED -> {
                // A track that came to a download while it was fetched, or a big one that ran past the estimate and
                // would cost what comes next, does not stay
                if (isDownloaded(id) || !withContext(io) { cache.fitsLimit() }) {
                    cache.remove(key)
                    failedAt[id] = now()
                    report(track, "ahead: dropped again (a download holds it, or it would cost what comes next)")
                } else {
                    report(track, "ahead: saved")
                }
                onStored(track)
                delay(BETWEEN_TRACKS_MS)
            }
            AheadCache.Save.ALREADY -> settled += id
            AheadCache.Save.ABORTED -> {
                report(track, "ahead: stopped, wanted elsewhere")
                delay(BETWEEN_TRACKS_MS)
            }
            AheadCache.Save.FAILED -> {
                report(track, "ahead: not saved, tried again later")
                failedAt[id] = now()
                delay(AFTER_FAILURE_MS)
            }
        }
    }

    private suspend fun tryFetchMore(): Boolean =
        runCatching { fetchMore() }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)

    /** The floor and the limit for [bytes] more, on IO (both ask the disk or take the cache's lock). */
    private suspend fun roomFor(bytes: Long): Boolean =
        withContext(io) { cache.hasRoomAhead(bytes) && cache.makeRoomAhead(bytes, keepPrefixes()) }

    private fun nextTrack(failedAt: Map<String, Long>, settled: Set<String>): Track? =
        (upcoming().asSequence() + moreTracks().asSequence()).firstOrNull { track ->
            val id = track.idString
            !track.isRadio && id.isNotEmpty() && track.ref.service != Provider.LOCAL && id !in settled &&
                !failedRecently(failedAt[id]) && !isPlayingOrNext(id) && !isDownloaded(id) && !isHeld(track)
        }

    private fun failedRecently(at: Long?): Boolean = at != null && now() - at < RETRY_FAILED_MS

    /** What is ahead as `account|track|`: the queue and the wave, which the keeper never gives up to save something else. */
    private fun keepPrefixes(): Set<String> =
        (upcoming() + moreTracks()).mapTo(HashSet()) { StreamCache.keyPrefix(accountOf(it), it.idString) }

    companion object {
        const val STOP_GRACE_MS = 10_000L
        const val IDLE_MS = 60_000L
        const val BETWEEN_TRACKS_MS = 1_000L
        const val AFTER_FAILURE_MS = 30_000L

        /** A track that failed is not asked for again sooner: it is left to the ones behind it meanwhile. */
        const val RETRY_FAILED_MS = 10 * 60_000L

        /** The index is built a moment after the start: the keeper looks again. */
        private const val READY_POLL_MS = 2_000L

        /** The playing stream needs the line: how often the keeper looks again. */
        const val LINE_POLL_MS = 500L
        private const val NANOS_PER_MS = 1_000_000L
    }
}
