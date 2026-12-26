package org.tegro.yamp.presentation.player

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.size
import org.tegro.yamp.R
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.player.SleepTimerState
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.common.plusDim
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.presentation.common.supportsWaveControl
import org.tegro.yamp.data.favourites.canHeartPlaying
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.HiFiLiveLine
import org.tegro.yamp.presentation.hifi.HiFiMotion
import org.tegro.yamp.presentation.hifi.LocalHiFiLite
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.utils.CoverSize
import org.tegro.yamp.utils.toCoverUrl
import kotlinx.coroutines.launch
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.HeartBroken

/**
 * The queue around the current track: what played before it (in play order: what is still in the queue — a radio
 * without Keep holds the last 3, D52), what plays now and what follows it.
 */
data class QueueSplit(
    val current: Track?,
    val next: List<Track>,
    val nextEntryIds: List<Long> = emptyList(),
    val previous: List<Track> = emptyList(),
    val previousEntryIds: List<Long> = emptyList()
)

/**
 * Pure; unit-tested. A current track missing from the queue leaves the whole queue as "next". [cursorIndex]
 * names the current row when the queue knows it (a track in the queue twice); [entryIds] run alongside [queue].
 */
fun queueSplitOf(queue: List<Track>, currentId: String, entryIds: List<Long> = emptyList(), cursorIndex: Int = -1): QueueSplit {
    val i = if (cursorIndex in queue.indices && queue[cursorIndex].id == currentId) cursorIndex else queue.indexOfFirst { it.id == currentId }
    return if (i == -1) QueueSplit(null, queue, entryIds)
    else QueueSplit(queue[i], queue.drop(i + 1), entryIds.drop(i + 1), queue.take(i), entryIds.take(i))
}

/** The source name under "СЕЙЧАС ИГРАЕТ"; null where it would be vague (search, catalog pages). */
fun playerSourceLabelRes(source: PlaylistSource, isRadio: Boolean): Int? = when {
    isRadio || source == PlaylistSource.RADIO -> R.string.car_source_radio
    source == PlaylistSource.VIBE -> R.string.car_source_wave
    source == PlaylistSource.TRENDS -> R.string.car_source_hits
    source == PlaylistSource.LIBRARY -> R.string.library_title
    else -> null
}

/** The full player's gestures: when a pull-down closes it, what a swipe does. Pure; unit-tested. */
object PlayerGesture {
    /** Share of the player's height it must be pulled down by. */
    const val CLOSE_FRACTION = 0.22f
    /** A downward fling this fast (px/s) closes it from anywhere; an upward one keeps it open. */
    const val CLOSE_VELOCITY = 1800f

    fun shouldClose(offsetPx: Float, heightPx: Float, velocity: Float): Boolean =
        velocity > CLOSE_VELOCITY || (heightPx > 0f && offsetPx / heightPx > CLOSE_FRACTION && velocity > -CLOSE_VELOCITY)

    /** +1 when the new track is further on in the queue (or its place is unknown), −1 when it is earlier. */
    fun direction(previousIndex: Int, newIndex: Int): Int = if (previousIndex >= 0 && newIndex in 0 until previousIndex) -1 else 1

    /** How far a finger travels sideways, beside the cover, for a plain skip (lite mode, a station, no Plus). */
    const val PLAIN_SWIPE_DP = 72f

    /** A plain swipe's skip: to the right — back a track, to the left — on to the next; null — too short. */
    fun plainSwipe(travelledPx: Float, thresholdPx: Float): SwipeDirection? = when {
        travelledPx >= thresholdPx -> SwipeDirection.PREVIOUS
        travelledPx <= -thresholdPx -> SwipeDirection.NEXT
        else -> null
    }

    /**
     * Whether a drag step moves the queue sheet (it rises with the finger, and sinks back if the finger goes down again)
     * rather than pulling the player down to close it. [hasQueue]: a station has none.
     */
    fun sheetTakesDrag(hasQueue: Boolean, pulledPx: Float, delta: Float, sheetFraction: Float): Boolean = when {
        !hasQueue || pulledPx > 0f -> false
        else -> delta < 0f || sheetFraction > 0f
    }
}

/**
 * The pull-down's offset and its settling. Every end of a drag lands on an anchor: back at the top, or closed.
 *
 * The finger moves the offset synchronously (no coroutine per step: a step queued behind the release used to
 * cancel the spring back and leave the player stuck part-way down), and the spring back runs in the screen's own
 * scope, so only a new drag stops it — the gesture's end, cancel or interruption cannot.
 */
@androidx.compose.runtime.Stable
internal class PlayerPull(private val scope: kotlinx.coroutines.CoroutineScope) {
    var offset by mutableFloatStateOf(0f)
        private set
    /** A drag is between its start and its end (or cancel). */
    var dragging by mutableStateOf(false)
        private set
    private var settling: kotlinx.coroutines.Job? = null

    fun start() {
        settling?.cancel()
        settling = null
        dragging = true
    }

    fun dragBy(delta: Float) {
        offset = (offset + delta).coerceAtLeast(0f)
    }

    /** The drag ended (lifted, flung or cancelled): closes, or springs back to the top. */
    fun end(velocity: Float, heightPx: Float, onClose: () -> Unit) {
        dragging = false
        if (PlayerGesture.shouldClose(offset, heightPx, velocity)) onClose() else settle(velocity)
    }

    /** Back to the top unless a drag holds it or it is already going there. */
    fun settle(velocity: Float = 0f) {
        if (dragging || offset == 0f || settling?.isActive == true) return
        settling = scope.launch {
            androidx.compose.animation.core.animate(offset, 0f, velocity, HiFiMotion.spring()) { v, _ -> offset = v }
        }
    }
}

/** The cover of the full player: where the gestures (a double tap likes, a hold dislikes) are tested. */
internal const val PLAYER_COVER_TAG = "player_cover"

/** Likes by gestures (Settings → Player): a double tap likes, never unlikes (Instagram-style). Pure; unit-tested. */
object LikeGesture {
    fun doubleTapLikes(isLiked: Boolean): Boolean = !isLiked
}

/**
 * The full-screen player in the Hi-Fi language: glass header, a large cover with a gloss, the shared
 * timeline with elapsed / remaining time, glass like and dislike around three metal knobs, and a glass
 * "Далее" plate that opens the queue.
 *
 * It follows the finger: pulled down, it slides away with the screen behind showing and closes past a
 * fifth of its height or on a fling; the predictive Back gesture shrinks it towards where Back leads.
 * A new track slides in from the side it came from. [progress] is read only where it is drawn.
 */
// coverModifier carries the shared cover transition; it belongs to the cover, not to the whole screen
@Suppress("ModifierParameter")
@Composable
fun FullScreenPlayer(
    track: Track,
    isPlaying: Boolean,
    isLiked: Boolean,
    progress: () -> Long,
    queue: List<Track>,
    onPlayPauseClick: () -> Unit,
    onToggleLike: () -> Unit,
    onNextClick: () -> Unit,
    onPrevClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onTrackSelect: (String) -> Unit,
    onRemoveFromQueue: (String) -> Unit,
    /** The playing entry's account: the queue sheet's rows are marked in it; null when nothing plays under one. */
    account: org.tegro.yamp.domain.account.AccountId?,
    /** A queue row of a known entry removed (the previous rows: the same track may also be ahead). */
    onRemoveEntry: (Long) -> Unit = {},
    onCollapse: () -> Unit,
    onCloseAndClear: () -> Unit,
    /** A start the user asked for is still loading: the play knob shows a ring instead of pause. */
    isLoading: Boolean = false,
    /** Landscape: the controls column on the driver's side (the car's steering-wheel setting), the cover on the other. */
    controlsOnLeft: Boolean = false,
    onDislikeClick: () -> Unit,
    onMoveInQueue: (trackId: String, targetId: String) -> Unit = { _, _ -> },
    onLoadMoreQueue: () -> Unit = {},
    isFetchingMoreQueue: Boolean = false,
    sourceLabel: String = "",
    /** The playing queue's account in the queue sheet's header, with more than one account (D58). */
    queueAccount: org.tegro.yamp.presentation.account.AccountTag? = null,
    sleepTimer: SleepTimerState? = null,
    onSleepTimer: (Int) -> Unit = {},
    onSleepAtEndOfTrack: () -> Unit = {},
    onCancelSleepTimer: () -> Unit = {},
    onAddToPlaylist: () -> Unit = {},
    /** The playing track's account can take it into a playlist (its capability's ADD): the ⋮ menu's "Add to playlist". */
    canAddToPlaylist: Boolean = true,
    onTrackWave: (() -> Unit)? = null,
    /** D54: the title row's wave button is "Start radio" off My Wave. */
    waveActive: Boolean = true,
    onQualityClick: () -> Unit = {},
    coverModifier: Modifier = Modifier,
    /** Opens with the queue sheet up (screenshots). */
    initialQueueOpen: Boolean = false,
    /** The active queue's entry ids alongside [queue], its cursor and its modes; empty / -1 for a plain list. */
    queueEntryIds: List<Long> = emptyList(),
    queueCursorIndex: Int = -1,
    queueModes: QueueModes = QueueModes(),
    /** The queue rows' hearts (Phase 11-a A); null = none. */
    queueHearts: QueueHearts? = null,
    onEntrySelect: (Long) -> Unit = {},
    /** Settings → Player: the Car layout (on a wide screen), three next tracks, likes by gestures. */
    carLayout: Boolean = false,
    nextThree: Boolean = false,
    likeGestures: Boolean = false,
    /** What really plays next (the player's own rule); null — the queue after the current track. */
    upcoming: List<Track>? = null,
    upcomingLoading: Boolean = false,
    onUpcomingClick: ((Track) -> Unit)? = null,
    /** The caps over the title in the wide layouts: "Очередь · 12 из 48". */
    caption: String = sourceLabel,
    queueName: String = "",
    onQueues: () -> Unit = {},
    onSearch: () -> Unit = {},
    showClock: Boolean = true,
    waveTuning: org.tegro.yamp.domain.model.WaveTuning = org.tegro.yamp.domain.model.WaveTuning(),
    trackWaveSeed: Track? = null,
    onWaveTuningChange: (org.tegro.yamp.domain.model.WaveTuning) -> Unit = {},
    onBackToMyWave: () -> Unit = {},
    /** A hold on the cover (likes by gestures): MainScreen asks for Undo before the dislike goes. */
    onDislikeGesture: () -> Unit = onDislikeClick,
    /**
     * «Не нравится» is offered for the playing entry (`TrackReactions.dislikeOffered`: a Yandex track, or a track of a signed-in Jellyfin /
     * This device account, where it removes the entry from the queue). The app passes its answer from `PlayerHost`; no default, so a
     * missing call site is a compile error (lesson 2026-12-21).
     */
    canDislike: Boolean,
    /**
     * The swipe with neighbour covers (Phase 11-a, C): the cursor entry and the slots beside it, from the active queue (`PlayerHost`:
     * `ActiveQueue.coverNeighbours`; [CoverNeighbours.NONE] where no queue is shown), and what a swipe to the right calls, with or
     * without the carousel (`playPreviousTrack()`: always the previous track, not the Prev button's restart rule); a swipe to the
     * left calls [onNextClick].
     * No defaults, so a missing call site is a compile error (lesson 2026-12-21).
     */
    coverNeighbours: CoverNeighbours,
    onSwipePrevious: () -> Unit,
    /** Opens with "Tune the wave" up (screenshots). */
    initialTuneOpen: Boolean = false,
    /** The wide layouts' ⋮ → quality: the playing account's quality sheet. */
    onAccountQuality: () -> Unit = onQualityClick,
    /** Opens with the wide layouts' ⋮ menu down (screenshots). */
    initialMoreOpen: Boolean = false,
    /** The car layout's ⋮ → «Музыка» (gap (f)): the car Library of the active queue's account. */
    /** ⋮ → the playing track's album page (hidden when the track has no album ref). */
    onOpenAlbum: () -> Unit = {},
    /** ⋮ → the playing track's artist page (hidden when it names no artist with a ref). */
    onOpenArtist: () -> Unit = {},
    /**
     * False while MainScreen is hiding the player (its exit animation keeps it composed); shown again before that
     * ends, a player left pulled down by the closing gesture returns to the top.
     */
    shown: Boolean = true,
    /** The swipe's drag, release and neighbours, hoisted here so that the overlay draws above every widget; tests may hold one. */
    carousel: CoverCarouselState = rememberCoverCarouselState()
) {
    SideEffect { carousel.accept(coverNeighbours, onNextClick, onSwipePrevious) }
    // The queue sheet follows the finger (a drag up anywhere on the player)
    val sheet = rememberQueueSheetState(initialQueueOpen)
    val scope = rememberCoroutineScope()
    val showQueue by remember(sheet) { androidx.compose.runtime.derivedStateOf { sheet.isVisible } }
    val openQueue: () -> Unit = { sheet.open(scope) }
    val back = rememberPredictiveBack(enabled = !showQueue, onBack = onCollapse)

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val split = remember(queue, track.id, queueEntryIds, queueCursorIndex) { queueSplitOf(queue, track.id, queueEntryIds, queueCursorIndex) }
    val shownUpcoming = upcoming ?: split.next
    val nextTrack = if (track.isRadio) null else shownUpcoming.firstOrNull()
    val pickUpcoming: (Track) -> Unit = onUpcomingClick ?: { onTrackSelect(it.id) }
    // Likes by gestures: a double tap on the cover likes (a heart burst), a hold dislikes; the buttons go
    // The heart is the track's own account's (5b, docs/favourites.md §7): a Jellyfin or This device track has one when its provider
    // can favourite tracks. «Не нравится» is [canDislike] (Phase 11-a: for them it removes the entry from the queue, canvas `p5-player-heart`)
    val canLike = !track.isRadio && LocalTrackHearts.current.canHeartPlaying(track)
    val gestures = likeGestures && (canLike || canDislike)
    var burst by remember { mutableIntStateOf(0) }
    val liked by rememberUpdatedState(isLiked)
    val like by rememberUpdatedState(onToggleLike)
    val dislikeGesture by rememberUpdatedState(onDislikeGesture)
    val dislikeAllowed by rememberUpdatedState(canDislike)
    // A track that cannot be hearted (an old Jellyfin server) still has the hold for the removal; a double tap then does nothing
    val coverGestures = if (!gestures) Modifier else Modifier.pointerInput(track.id, canLike) {
        detectTapGestures(
            onDoubleTap = if (!canLike) null else {
                {
                    if (LikeGesture.doubleTapLikes(liked)) like()
                    burst++
                }
            },
            onLongPress = { if (dislikeAllowed) dislikeGesture() }
        )
    }
    // A drag up raises the queue (D122); a station has none
    var hasQueue by remember { mutableStateOf(false) }
    val durationMs = (track.durationMs ?: 0L).coerceAtLeast(0L)
    val direction = rememberTrackDirection(track.id, queue.indexOfFirst { it.id == track.id })

    // Pull-down to close, following the finger; the offset is read only in the layer
    val pull = remember(scope) { PlayerPull(scope) }
    // Shown again while MainScreen was hiding it (a reopen during the exit animation): back to the top
    LaunchedEffect(pull, shown) { if (shown) pull.settle() }
    var heightPx by remember { mutableFloatStateOf(0f) }
    val sheetShare = if (isLandscape) QueueSheetHeight.FULL else QueueSheetHeight.PART
    val cornerPx = with(LocalDensity.current) { 28.dp.toPx() }

    // The active queue's account has no Plus (D101): the panel takes the cover's place
    val plusBlock = org.tegro.yamp.presentation.common.LocalPlusBlock.current
    // No carousel: a sideways swipe skips as it is, on the cover and beside it
    val plainSwipe = LocalHiFiLite.current || track.isRadio || plusBlock != null
    val latestPlainSwipe by rememberUpdatedState(plainSwipe)
    val animatePlainDrag by rememberUpdatedState(!track.isRadio && plusBlock == null)
    val latestSwipePrevious by rememberUpdatedState(onSwipePrevious)
    val latestNext by rememberUpdatedState(onNextClick)
    val cover = @Composable { modifier: Modifier ->
        Box(modifier.then(coverGestures).testTag(PLAYER_COVER_TAG), contentAlignment = Alignment.Center) {
            if (plusBlock != null) {
                org.tegro.yamp.presentation.common.PlusPanel(plusBlock, radio = track.isRadio, big = false, onQueues = onQueues)
            } else {
                PlayerCover(track, direction, isPlaying, coverModifier, onSwipePrevious, onNextClick, carousel, plainSwipe, Modifier.fillMaxSize())
                LikeBurst(burst)
            }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged {
                heightPx = it.height.toFloat()
                // The sheet's own height: a drag moves it by the finger's distance over that height
                sheet.heightPx = heightPx * sheetShare
            }
            .graphicsLayer {
                val pulled = pull.offset
                val p = back.value
                translationY = pulled
                val s = 1f - 0.08f * p - 0.05f * (pulled / size.height.coerceAtLeast(1f))
                scaleX = s
                scaleY = s
                if (pulled > 0f || p > 0f) {
                    shape = RoundedCornerShape(cornerPx)
                    clip = true
                }
            }
            .background(HiFi.Ground)
            .draggable(
                orientation = Orientation.Vertical,
                // A drag that runs is never switched off mid-way (the sheet becoming visible under a drag up): a
                // disabled draggable would drop the gesture without its end
                enabled = !showQueue || pull.dragging,
                onDragStarted = {
                    hasQueue = !track.isRadio
                    pull.start()
                },
                state = rememberDraggableState { delta ->
                    // A drag up raises the sheet with the finger (and it sinks back if the finger goes down again)
                    if (PlayerGesture.sheetTakesDrag(hasQueue, pull.offset, delta, sheet.fraction)) sheet.dragBy(delta)
                    else pull.dragBy(delta)
                },
                // Lifted, flung or cancelled (velocity 0): the sheet or the player settles at an anchor
                onDragStopped = { velocity ->
                    if (hasQueue && sheet.fraction > 0f) {
                        // This drag is enabled only with the sheet hidden, so it started closed
                        sheet.settle(scope, velocity, startedClosed = true)
                        pull.end(0f, heightPx, onClose = {})
                    } else {
                        pull.end(velocity, heightPx, onCollapse)
                    }
                }
            )
            // A sideways swipe anywhere (D122). The cover's own handler comes first and consumes, so one swipe is one skip;
            // nothing here while the queue sheet lies over the player (the menus, panels and dialogs are windows of their own)
            .pointerInput(carousel, sheet) {
                var travelled = 0f
                val plain = SwipeTarget(
                    start = { travelled = 0f },
                    dragBy = {
                        travelled += it
                        if (animatePlainDrag) carousel.plainDragPx = travelled.coerceIn(-SWIPE_MAX_PX, SWIPE_MAX_PX)
                    },
                    release = {
                        carousel.plainDragPx = 0f
                        when (PlayerGesture.plainSwipe(travelled, PlayerGesture.PLAIN_SWIPE_DP.dp.toPx())) {
                            SwipeDirection.PREVIOUS -> latestSwipePrevious()
                            SwipeDirection.NEXT -> latestNext()
                            null -> Unit
                        }
                    },
                    cancel = { carousel.plainDragPx = 0f }
                )
                detectPlayerSwipe {
                    when {
                        sheet.isVisible -> null
                        latestPlainSwipe -> plain
                        else -> carousel.swipe
                    }
                }
            }
    ) {
        // Living background: the app tint and (Android 12+) the cover itself, blurred; then a vignette
        // around the cover and a fade to the ground under the controls
        HiFiBackdrop(coverUrl = if (track.isRadio) null else track.coverUri.toCoverUrl(CoverSize.Small), bottomFade = false, grain = false)
        // Portrait only: the wide layouts shade their own wheel side over the whole screen (no band under the bars)
        if (!isLandscape) Box(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val vignette = Brush.radialGradient(
                        0.3f to Color.Transparent,
                        1f to HiFi.Ground.copy(alpha = 0.80f),
                        center = Offset(size.width / 2f, size.height * 0.3f),
                        radius = maxOf(size.width, size.height) * 0.62f
                    )
                    val fade = Brush.verticalGradient(
                        0f to Color.Transparent,
                        1f to HiFi.Ground,
                        startY = size.height * 0.45f,
                        endY = size.height * 0.84f
                    )
                    onDrawBehind {
                        drawRect(vignette)
                        drawRect(fade)
                    }
                }
        )

        if (isLandscape) {
            WidePlayer(
                spec = if (carLayout) WideSpec.Car else WideSpec.Phone,
                track = track,
                isPlaying = isPlaying,
                isLoading = isLoading,
                isLiked = isLiked,
                progress = progress,
                durationMs = durationMs,
                caption = caption,
                upcoming = shownUpcoming,
                upcomingLoading = upcomingLoading,
                nextThree = nextThree,
                controlsOnLeft = controlsOnLeft,
                likeButtons = !likeGestures,
                canLike = canLike,
                canDislike = canDislike,
                queueName = queueName,
                queueAccount = queueAccount,
                onQueues = onQueues,
                onSearch = onSearch,
                onPlayPause = onPlayPauseClick,
                onPrev = onPrevClick,
                onNext = onNextClick,
                onLike = onToggleLike,
                onDislike = onDislikeClick,
                onSeek = onSeekTo,
                onUpcomingClick = pickUpcoming,
                onOpenQueue = openQueue,
                onSwipePrevious = onSwipePrevious,
                carousel = carousel,
                plainSwipe = plainSwipe,
                coverGestures = coverGestures,
                coverOverlay = { LikeBurst(burst) },
                showClock = showClock,
                waveActive = waveActive,
                waveTuning = waveTuning,
                trackWaveSeed = trackWaveSeed,
                onWaveTuningChange = onWaveTuningChange,
                onTrackWave = onTrackWave,
                onBackToMyWave = onBackToMyWave,
                initialTuneOpen = initialTuneOpen,
                sleepTimer = sleepTimer,
                onSleepTimer = onSleepTimer,
                onSleepAtEndOfTrack = onSleepAtEndOfTrack,
                onCancelSleepTimer = onCancelSleepTimer,
                onAddToPlaylist = onAddToPlaylist,
                canAddToPlaylist = canAddToPlaylist,
                onQuality = onAccountQuality,
                onDislikeWithUndo = onDislikeGesture,
                initialMoreOpen = initialMoreOpen,
            )
        } else {
            // Portrait (canvas `pl-player-*`, approved 2026-11-18): the top row ⋮ · queue (everything else in ⋮), the
            // cover, the labels centred between dislike and like, the progress with times, Prev · Play · Next and the
            // next track(s) — one plate, or three cards of the landscape kind. Swipe down closes, swipe up — the queue,
            // left / right — the next / previous track.
            var tuneOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialTuneOpen) }
            if (tuneOpen) androidx.activity.compose.BackHandler { tuneOpen = false }
            val hearts = !likeGestures && canLike
            val dislikes = !likeGestures && canDislike
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(max = 560.dp)
                    .align(Alignment.TopCenter)
                    .systemBarsPadding()
                    .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlayerMoreButton(
                        items = playerMenuItems(
                            likeGestures = likeGestures, supportsLikes = canLike, isRadio = track.isRadio,
                            waveActive = waveActive, canStartRadio = onTrackWave != null && track.supportsWaveControl, trackWave = trackWaveSeed != null,
                            canAddToPlaylist = canAddToPlaylist, canDislike = canDislike,
                            canOpenAlbum = track.album?.ref != null,
                            canOpenArtist = track.artists.any { it.ref != null && it.name.isNotBlank() }
                        ),
                        size = 44.dp, itemHeight = 48.dp, fontSize = 16.sp,
                        isLiked = isLiked, waveTuning = waveTuning, sleepTimer = sleepTimer,
                        onTune = { tuneOpen = true },
                        onStartRadio = { onTrackWave?.invoke() },
                        onBackToMyWave = onBackToMyWave,
                        onSearch = onSearch,
                        onSleepTimer = onSleepTimer,
                        onSleepAtEndOfTrack = onSleepAtEndOfTrack,
                        onCancelSleepTimer = onCancelSleepTimer,
                        onAddToPlaylist = onAddToPlaylist,
                        onQuality = onAccountQuality,
                        onLike = onToggleLike,
                        onDislike = onDislikeGesture,
                        initialOpen = initialMoreOpen,
                        onOpenAlbum = onOpenAlbum,
                        onOpenArtist = onOpenArtist,
                        albumName = track.album?.title.orEmpty(),
                        artistName = track.artists.firstOrNull { it.ref != null && it.name.isNotBlank() }?.name.orEmpty()
                    )
                    QueueDropdown(queueName, queueAccount, height = 44.dp, fontSize = 17.sp, onClick = onQueues, modifier = Modifier.weight(1f, fill = false))
                }
                SleepTimerCaption(state = sleepTimer)
                cover(Modifier.weight(1f).fillMaxWidth().padding(top = 16.dp, start = 22.dp, end = 22.dp))
                // On a short screen the dimmed controls give their room to the panel: its actions must stay visible
                val shortScreen = with(LocalDensity.current) { org.tegro.yamp.utils.currentWindowSizePx().height.toDp() } < 600.dp
                if (plusBlock == null || !shortScreen) Column(Modifier.plusDim(plusBlock)) {
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (dislikes) {
                        GlassRound(44.dp, androidx.compose.ui.res.stringResource(R.string.cd_ne_nravitsya), onDislikeClick) {
                            androidx.compose.material3.Icon(
                                Icons.Rounded.HeartBroken, contentDescription = null,
                                tint = Color.White.copy(alpha = 0.88f), modifier = Modifier.size(20.dp)
                            )
                        }
                    } else Spacer(Modifier.size(44.dp))
                    WideLabels(track, caption, 1f, WideSpec.Phone, Modifier.weight(1f).padding(horizontal = 12.dp))
                    if (hearts) {
                        GlassRound(44.dp, androidx.compose.ui.res.stringResource(R.string.cd_nravitsya), onToggleLike) {
                            androidx.compose.material3.Icon(
                                if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                contentDescription = null,
                                tint = if (isLiked) HiFi.Love else Color.White.copy(alpha = 0.88f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    } else Spacer(Modifier.size(44.dp))
                }
                Spacer(Modifier.height(12.dp))
                if (track.isRadio) {
                    HiFiLiveLine(height = 44f)
                    Spacer(Modifier.height(12.dp))
                } else {
                    PlayerTimeline(progress, durationMs, isPlaying, onSeekTo)
                }
                Spacer(Modifier.height(14.dp))
                // The likes sit beside the title now; the three knobs keep a gap that grows with the width
                PlayerControls(
                    isPlaying = isPlaying,
                    isLoading = isLoading,
                    isRadio = track.isRadio,
                    onPrev = onPrevClick,
                    onPlayPause = onPlayPauseClick,
                    onNext = onNextClick
                )
                if (!track.isRadio) {
                    Spacer(Modifier.height(18.dp))
                    // The place is kept while the queue loads, so the controls do not jump
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                        when {
                            nextTrack == null -> Spacer(Modifier.height(64.dp))
                            nextThree -> {
                                val card = (maxWidth - (NEXT_CARD_GAP * 2).dp) / 3
                                NextCards(shownUpcoming.take(3), upcomingLoading, 1f, WideSpec.Phone, card, onClick = pickUpcoming)
                            }
                            else -> NextPlate(nextTrack, onClick = openQueue)
                        }
                    }
                }
                }
            }
            if (tuneOpen) {
                // The same panel as the main screen
                org.tegro.yamp.presentation.main.components.WaveTuneSheet(waveTuning, onChange = onWaveTuningChange, onDismiss = { tuneOpen = false })
            }
        }

        // The swipe's neighbours: above the player's widgets, below the queue sheet; nothing is composed in it at rest
        CoverCarouselOverlay(carousel)

        QueueSheet(
            playingAccount = account,
            state = sheet,
            split = split,
            isPlaying = isPlaying,
            sourceLabel = sourceLabel,
            queueName = queueName,
            account = queueAccount,
            isFetchingMore = isFetchingMoreQueue,
            fullHeight = isLandscape,
            onDismiss = { sheet.close(scope) },
            onTrackSelect = onTrackSelect,
            onRemove = onRemoveFromQueue,
            onRemoveEntry = onRemoveEntry,
            onMove = onMoveInQueue,
            onLoadMore = onLoadMoreQueue,
            modes = queueModes,
            onEntrySelect = onEntrySelect,
            queueHearts = queueHearts
        )
    }
}

/** Which way the track changed (see [PlayerGesture.direction]); remembered between compositions, not state. */
@Composable
private fun rememberTrackDirection(trackId: String, queueIndex: Int): Int {
    val last = remember { IntArray(1) { queueIndex } }
    return remember(trackId) {
        val d = PlayerGesture.direction(last[0], queueIndex)
        last[0] = queueIndex
        d
    }
}
