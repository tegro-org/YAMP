package org.tegro.yamp.presentation.main

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import org.tegro.yamp.data.player.LinkProblem
import org.tegro.yamp.data.player.PlayingItem
import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.queue.QueuePolicy
import org.tegro.yamp.domain.queue.service

/**
 * What the «no network» banner says (docs/link-banner-offline-aware.md): nothing, or why the music cannot go on without a link.
 */
enum class LinkBannerState {
    Hidden,

    /** The playing track is not available offline. */
    ThisTrack,

    /** The playing one is; the next one of the queue is not. */
    NextTrack,

    /** The network is there, the queue's server does not answer. */
    Server
}

/** Where a closed banner was closed: the queue it was closed for and the network episode ([epoch] counts presence changes). */
data class BannerStamp(val queueId: Long?, val epoch: Int)

/** Capture this snapshot in all three callbacks, including when two queues show identical text. */
data class LinkBannerSnapshot(val state: LinkBannerState, val item: PlayingItem?, val stamp: BannerStamp)

/**
 * The banner's state (the rule, pure). It shows only while there is a [problem] and the music cannot go on without a link: the playing
 * track, or the [next] one of the queue (null: none known, only the playing one counts), is not [available] offline. This device never
 * needs it. A [dismissed] stamp equal to [now] keeps it closed: the user closed it for this queue in this network episode.
 */
fun linkBannerState(
    problem: LinkProblem?,
    current: Track?,
    next: Track?,
    available: (Track) -> Boolean,
    dismissed: BannerStamp?,
    now: BannerStamp
): LinkBannerState {
    if (problem == null || current == null) return LinkBannerState.Hidden
    if (dismissed != null && dismissed == now) return LinkBannerState.Hidden
    if (current.ref.service == Provider.LOCAL) return LinkBannerState.Hidden
    val currentOk = available(current)
    val nextOk = next == null || available(next)
    return when {
        currentOk && nextOk -> LinkBannerState.Hidden
        problem.network -> LinkBannerState.Server
        !currentOk -> LinkBannerState.ThisTrack
        else -> LinkBannerState.NextTrack
    }
}

/**
 * The track that plays after the cursor of [queue] when the current one ends by itself, the same step the player takes
 * ([QueuePolicy.next]); null when the queue has none yet (a wave or radio that asks its source for more, the end of a queue that does not repeat).
 */
fun nextTrackOf(queue: ActiveQueue?): Track? {
    queue ?: return null
    if (queue.cursorIndex !in 0 until queue.size) return null
    val step = QueuePolicy.next(queue.cursorIndex, queue.size, queue.queue.kind, queue.queue.repeat, manual = false)
    return (step as? QueuePolicy.Advance.To)?.let { queue.tracks.getOrNull(it.index) }
}

/**
 * The banner's holder (the main view model owns one): [state] for the screen, computed off the main thread from memory only, and [dismiss]
 * for the ✕. The dismissal is in memory, never saved; it holds for the queue and the network episode it was made in and is forgotten when
 * either changes (another queue, or the network appearing or disappearing).
 */
class LinkBannerModel(
    scope: CoroutineScope,
    problem: Flow<LinkProblem?>,
    current: Flow<PlayingItem?>,
    queue: Flow<ActiveQueue?>,
    networkPresent: Flow<Boolean>,
    private val available: (Track, AccountId?) -> Boolean,
    /** Emits when what [available] says may have changed. */
    availabilityMoved: Flow<*>,
    context: kotlin.coroutines.CoroutineContext = Dispatchers.Default
) {
    /** Counts the network's presence changes; the first value of the flow is the first episode. */
    private val epoch: StateFlow<Int> = networkPresent.distinctUntilChanged().scan(0) { n, _ -> n + 1 }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    private val dismissed = MutableStateFlow<BannerStamp?>(null)

    private val selected = combine(queue, epoch) { q, episode -> q to BannerStamp(q?.queue?.id, episode) }
        .stateIn(scope, SharingStarted.Eagerly, null to BannerStamp(null, 0))

    init {
        // Another queue or another network episode: the earlier ✕ is spent (it does not come back with the old queue either)
        selected.onEach { (_, now) -> if (dismissed.value != null && dismissed.value != now) dismissed.value = null }.launchIn(scope)
    }

    val snapshot: StateFlow<LinkBannerSnapshot> = combine(
        problem, current, selected, dismissed, availabilityMoved.map { }.onStart { emit(Unit) }
    ) { p, cur, (q, now), gone, _ ->
        val item = if (cur?.track?.isRadio == true) cur else cur?.takeIf {
            q != null && it.account != null && it.queueId == now.queueId && it.account.value == q.queue.account &&
                it.entryId == q.cursorEntry?.entryId && it.track.ref == q.cursorTrack?.ref
        }
        val next = if (item?.track?.isRadio == true) null else nextTrackOf(q)
        val state = linkBannerState(p, item?.track, next, { available(it, item?.account) }, gone, now)
        LinkBannerSnapshot(state, item, now)
    }.distinctUntilChanged().flowOn(context).stateIn(
        scope, SharingStarted.Eagerly, LinkBannerSnapshot(LinkBannerState.Hidden, null, BannerStamp(null, 0))
    )

    val state: StateFlow<LinkBannerState> = snapshot.map { it.state }
        .stateIn(scope, SharingStarted.Eagerly, LinkBannerState.Hidden)

    /** The ✕: hidden for the current queue until it changes or the network does. */
    fun dismiss(shown: LinkBannerSnapshot) {
        if (shown == snapshot.value && shown.stamp == selected.value.second) dismissed.value = shown.stamp
    }
}
