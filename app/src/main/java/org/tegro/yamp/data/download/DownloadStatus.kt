package org.tegro.yamp.data.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

/** Why the downloads wait: no connection, or playback needs the line (docs/downloads.md, "Not starving playback"). */
enum class WaitReason { NETWORK, PLAYBACK }

/**
 * What the download banner and the Music tab dot show (5c-1, docs/phase-5c-download-covers-and-badges.md "Download activity indicator"):
 * the audio downloads of every item and every account's likes, as one state. Covers never count. Not [DownloadActivity], which is the
 * download turn mutex and the first-run state.
 */
sealed interface DownloadStatus {
    /** Nothing is being downloaded, nothing waits, nothing is left failed (or the failure was dismissed). */
    data object Idle : DownloadStatus

    /** Files are being fetched: [done] of [total] across the active items, [title] the track now being fetched (blank between files). */
    data class Downloading(val done: Int, val total: Int, val title: String) : DownloadStatus {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    }

    /** Songs are queued and none can be fetched now. */
    data class Waiting(val reason: WaitReason) : DownloadStatus

    /** The run is over and [count] songs failed; Settings → Storage → Downloads has «Retry». */
    data class Failed(val count: Int) : DownloadStatus
}

/** Whether the status lights the Music tab's dot: fetching or waiting, never a failed run. */
val DownloadStatus.lightsTab: Boolean get() = this is DownloadStatus.Downloading || this is DownloadStatus.Waiting

/**
 * The status of [items] now. A song a likes download holds as well ([ItemState.likeHeld]) is the same file: not counted twice.
 * Queued songs and a file in progress make it [DownloadStatus.Downloading]; with none in progress it waits for the network when
 * [online] is false, for playback while it [playing], and else is about to start (also [DownloadStatus.Downloading], title blank).
 * With nothing queued, failed songs make [DownloadStatus.Failed]. Pure.
 */
fun downloadStatusOf(items: List<ItemState>, online: Boolean, playing: Boolean): DownloadStatus {
    val counted = items.filter { !it.likeHeld }
    val active = counted.filter { it.active }
    if (active.isEmpty()) {
        val failed = counted.sumOf { it.failed }
        return if (failed > 0) DownloadStatus.Failed(failed) else DownloadStatus.Idle
    }
    val running = active.firstOrNull { it.phase == ItemPhase.RUNNING }
    return when {
        running != null -> DownloadStatus.Downloading(active.sumOf { it.done }, active.sumOf { it.total }, running.currentTitle)
        !online -> DownloadStatus.Waiting(WaitReason.NETWORK)
        playing -> DownloadStatus.Waiting(WaitReason.PLAYBACK)
        else -> DownloadStatus.Downloading(active.sumOf { it.done }, active.sumOf { it.total }, "")
    }
}

/** How often the status may change on screen (twice a second, like the other progress) and how long a wait must last to be shown. */
internal const val STATUS_SAMPLE_MS = 500L
internal const val WAIT_SETTLE_MS = 1_500L

/**
 * [downloadStatusOf] over the live inputs, calm enough to draw: a wait that lasts less than [settleMs] (the gap between two files while
 * music plays) is never shown, and no change comes faster than every [sampleMs]. Cold; the caller puts it on IO.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun downloadStatusFlow(
    items: Flow<List<ItemState>>,
    online: Flow<Boolean>,
    playing: Flow<Boolean>,
    sampleMs: Long = STATUS_SAMPLE_MS,
    settleMs: Long = WAIT_SETTLE_MS
): Flow<DownloadStatus> = combine(items, online, playing, ::downloadStatusOf)
    .distinctUntilChanged()
    .mapLatest { status -> if (status is DownloadStatus.Waiting) delay(settleMs).let { status } else status }
    .distinctUntilChanged()
    .throttled(sampleMs)

/** At most one value per [periodMs]: the newest one waits for the period to pass (the older ones are dropped). */
internal fun <T> Flow<T>.throttled(periodMs: Long): Flow<T> {
    val source = this.conflate()
    return flow {
        source.collect { value ->
            emit(value)
            delay(periodMs)
        }
    }
}

/**
 * The banner's state holder (the main view model owns one): [status] for the banner and [lightsTab] for the dot, both off the main
 * thread, nothing in the download worker or in playback. A failed run can be dismissed until the next one ([dismissFailed]): the next time
 * the status leaves [DownloadStatus.Failed] the dismissal is forgotten.
 */
class DownloadStatusModel(
    scope: CoroutineScope,
    items: Flow<List<ItemState>>,
    online: Flow<Boolean>,
    playing: Flow<Boolean>,
    sampleMs: Long = STATUS_SAMPLE_MS,
    settleMs: Long = WAIT_SETTLE_MS,
    /** Where the sampling runs: IO, not the main thread. */
    context: kotlin.coroutines.CoroutineContext = Dispatchers.IO
) {
    private val dismissed = MutableStateFlow(false)

    private val live: StateFlow<DownloadStatus> = downloadStatusFlow(items, online, playing, sampleMs, settleMs)
        .flowOn(context)
        .stateIn(scope, SharingStarted.Eagerly, DownloadStatus.Idle)

    init {
        live.onEach { if (it !is DownloadStatus.Failed) dismissed.value = false }.launchIn(scope)
    }

    val status: StateFlow<DownloadStatus> = combine(live, dismissed) { status, gone -> if (status is DownloadStatus.Failed && gone) DownloadStatus.Idle else status }
        .stateIn(scope, SharingStarted.Eagerly, DownloadStatus.Idle)

    /** Whether the Music tab shows its dot. */
    val lightsTab: StateFlow<Boolean> = status.map { it.lightsTab }.distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** The banner of a failed run is closed; it comes back with the next failed run. */
    fun dismissFailed() {
        dismissed.value = true
    }
}
