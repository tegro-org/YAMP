package org.tegro.yamp.presentation.player

import android.os.SystemClock
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.tegro.yamp.domain.media.Track as MediaTrack
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.hifi.HiFi
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** The previous neighbour's overlay node (the tests find it by this tag; it is composed only while the finger drags). */
internal const val NEIGHBOUR_PREVIOUS_TAG = "cover_neighbour_previous"

/** The next neighbour's overlay node. */
internal const val NEIGHBOUR_NEXT_TAG = "cover_neighbour_next"

/** A finger that rested this long before it lifted is no flick, whatever the velocity of the earlier moves. */
private const val FLICK_STALE_MS = 80L

private val ReleaseEasing = CubicBezierEasing(0.33f, 1f, 0.68f, 1f)

/**
 * The swipe with neighbour covers (Phase 11-a, C; canvas `sw-*`): the drag, the release and the neighbours' poses, hoisted to the
 * player's root so that the overlay ([CoverCarouselOverlay]) can draw the neighbours above every other widget and unclipped, while
 * the cover ([CarouselCover]) reports its bounds; it and the player's root host the gesture. The rules are [CarouselMath]'s:
 * this class feeds its reducer with the gesture, the engine's answer ([accept]) and the clock, and carries out its effects. It
 * never touches playback itself: the only calls are the two skip callbacks given to [accept] (`playNext()` / `playPreviousTrack()`).
 *
 * Everything runs on the main thread (the gesture, the animations, the composition's side effect).
 */
@Stable
class CoverCarouselState internal constructor(private val scope: CoroutineScope, private val clockMs: () -> Long) {
    /** What the strip is doing; [CarouselMath.State.Idle] = nothing is composed or drawn besides the cover. */
    var phase: CarouselMath.State by mutableStateOf(CarouselMath.State.Idle)
        private set

    /** Drag starting outside the artwork when the player uses a plain swipe. */
    internal var plainDragPx by mutableFloatStateOf(0f)

    /** Where the strip is drawn: the cover's and both neighbours' horizontal offset in px (+ = right). */
    var offsetPx by mutableFloatStateOf(0f)
        private set

    /** How far the old cover has left after a commit, 0..1 (it fades out by this). */
    var leave by mutableFloatStateOf(0f)
        private set

    /** The slots composed now: taken from the engine's answer when the drag starts, renamed when the centre changes. */
    var shown: CoverNeighbours by mutableStateOf(CoverNeighbours.NONE)
        private set

    /** The distance between slot centres, from the cover's width at the drag's start. */
    var pitchPx by mutableFloatStateOf(0f)
        private set

    /** The cover's bounds in the overlay's space, measured when the drag starts. */
    internal var coverBounds by mutableStateOf(Rect.Zero)
        private set

    internal var overlay: LayoutCoordinates? = null
    internal var cover: LayoutCoordinates? = null
    internal var density: Float = 1f
    internal var faceHolder: State<@Composable (MediaTrack?, Modifier) -> Unit>? = null

    private var inputs: CoverNeighbours = CoverNeighbours.NONE
    private var onNext: () -> Unit = {}
    private var onPrevious: () -> Unit = {}
    private var committedTrack: MediaTrack? = null
    private var animation: Job? = null
    private var timeout: Job? = null

    /** The finger's side of the swipe, for [detectPlayerSwipe]: on the cover and, beside it, on the player's root. */
    internal val swipe = SwipeTarget(start = ::start, dragBy = ::dragBy, release = ::release, cancel = ::cancel)

    /** The neighbours are composed and drawn (during a drag, a release animation and a wait for the engine). */
    internal val showsNeighbours: Boolean
        get() = when (phase) {
            is CarouselMath.State.Dragging, is CarouselMath.State.Committing, CarouselMath.State.Cancelling -> true
            else -> false
        }

    // ---- the engine's side -------------------------------------------------------------------------------------

    /**
     * The player's current neighbours and skip calls, handed over after every composition. A change of the centre entry
     * while the strip is out is the engine's answer to a skip (or an automatic advance): the reducer says rebase or fall back.
     */
    internal fun accept(neighbours: CoverNeighbours, next: () -> Unit, previous: () -> Unit) {
        onNext = next
        onPrevious = previous
        val before = inputs
        inputs = neighbours
        if (phase is CarouselMath.State.Idle) return
        if (neighbours.centre != before.centre) centreChanged(neighbours) else if (neighbours != shown) shown = neighbours
    }

    /**
     * True while the cover about to be shown is the neighbour the strip is bringing in: its own slide / fade must not play
     * on top of the overlay (the picture is already there). Asked by the cover's `AnimatedContent` when its track changes.
     */
    internal fun swallowsSlide(target: MediaTrack): Boolean = when (phase) {
        is CarouselMath.State.Committing -> committedTrack?.id == target.id
        is CarouselMath.State.Dragging ->
            (shown.previous as? CoverSlot.Entry)?.track?.id == target.id || (shown.next as? CoverSlot.Entry)?.track?.id == target.id
        else -> false
    }

    private fun centreChanged(now: CoverNeighbours) {
        val step = CarouselMath.reduce(
            phase,
            CarouselMath.Event.CentreChanged(
                newKey = now.centre, previousKey = keyOf(shown.previous), nextKey = keyOf(shown.next), pitchPx = pitchPx
            )
        )
        val was = phase
        phase = step.state
        when (step.effect) {
            is CarouselMath.Effect.Rebase -> {
                shown = now
                if (was is CarouselMath.State.Dragging) {
                    offsetPx = drawnOffset((step.state as CarouselMath.State.Dragging).dragPx)
                } else {
                    // The slots were renamed by one: the entry swiped to is the centre now, where the neighbour was drawn
                    timeout?.cancel()
                    leave = 0f
                    offsetPx += (step.effect as CarouselMath.Effect.Rebase).deltaPx
                    if (abs(offsetPx) < 0.5f) finish() else animateTo(0f, 0f) { animationEnd() }
                }
            }
            CarouselMath.Effect.FallBack -> {
                // Today's slide / fade plays by itself for the new centre; the strip is gone at once
                animation?.cancel()
                timeout?.cancel()
                offsetPx = 0f
                leave = 0f
                finish()
            }
            else -> Unit
        }
    }

    private fun keyOf(slot: CoverSlot): Long? = (slot as? CoverSlot.Entry)?.entryId

    // ---- the finger's side -------------------------------------------------------------------------------------

    /** A sideways drag on the player passed the touch slop: the neighbours are composed in the slots beside it. */
    internal fun start() {
        animation?.cancel()
        timeout?.cancel()
        measure()
        val carry = if (phase is CarouselMath.State.Idle) 0f else offsetPx
        if (phase is CarouselMath.State.Idle) {
            shown = inputs
            leave = 0f
        }
        phase = CarouselMath.reduce(phase, CarouselMath.Event.DragStart(carry)).state
    }

    /** The finger moved by [deltaPx]: the strip follows it 1:1 (with [CarouselMath.RESISTANCE] where there is no neighbour). */
    internal fun dragBy(deltaPx: Float) {
        if (phase !is CarouselMath.State.Dragging) return
        phase = CarouselMath.reduce(phase, CarouselMath.Event.DragBy(deltaPx)).state
        offsetPx = drawnOffset((phase as CarouselMath.State.Dragging).dragPx)
    }

    /** The finger lifted at [velocityPxPerS] (signed as the drag). The skip is called here, before anything animates. */
    internal fun release(velocityPxPerS: Float) {
        val dragging = phase as? CarouselMath.State.Dragging ?: return
        val direction = CarouselMath.directionOf(CarouselMath.travel(dragging.dragPx, pitchPx))
        val slot = direction?.let(::slotOf)
        val step = CarouselMath.reduce(
            phase,
            CarouselMath.Event.Release(
                pitchPx = pitchPx, velocityDpPerS = velocityPxPerS / density,
                hasNeighbour = slot != null && slot != CoverSlot.None, targetKey = slot?.let(::keyOf), nowMs = clockMs()
            )
        )
        phase = step.state
        when (val s = step.state) {
            CarouselMath.State.Idle -> finish()
            is CarouselMath.State.Committing -> {
                committedTrack = (slot as? CoverSlot.Entry)?.track
                val end = if (s.direction == SwipeDirection.NEXT) -pitchPx else pitchPx
                animateTo(end, 1f) {}
                timeout = scope.launch {
                    delay(CarouselMath.NO_CHANGE_TIMEOUT_MS)
                    timedOut(s)
                }
            }
            else -> animateTo(0f, 0f) { animationEnd() }
        }
        when (val effect = step.effect) {
            is CarouselMath.Effect.Skip -> if (effect.direction == SwipeDirection.NEXT) onNext() else onPrevious()
            else -> Unit
        }
    }

    /** The system took the gesture: back to the cover, nothing called. */
    internal fun cancel() {
        val step = CarouselMath.reduce(phase, CarouselMath.Event.Cancel)
        if (step.state != CarouselMath.State.Cancelling) return
        phase = step.state
        animateTo(0f, 0f) { animationEnd() }
    }

    private fun timedOut(committing: CarouselMath.State.Committing) {
        if (phase != committing) return
        val step = CarouselMath.reduce(phase, CarouselMath.Event.Timeout(max(clockMs(), committing.startedAtMs + CarouselMath.NO_CHANGE_TIMEOUT_MS)))
        phase = step.state
        if (step.effect == CarouselMath.Effect.SpringBack) animateTo(0f, 0f) { animationEnd() }
    }

    // ---- animation and the end -----------------------------------------------------------------------------------

    private fun animateTo(targetOffset: Float, targetLeave: Float, onEnd: () -> Unit) {
        animation?.cancel()
        val fromOffset = offsetPx
        val fromLeave = leave
        animation = scope.launch {
            animate(0f, 1f, animationSpec = tween(CarouselMath.RELEASE_ANIMATION_MS, easing = ReleaseEasing)) { p, _ ->
                offsetPx = fromOffset + (targetOffset - fromOffset) * p
                leave = fromLeave + (targetLeave - fromLeave) * p
            }
            onEnd()
        }
    }

    private fun animationEnd() {
        phase = CarouselMath.reduce(phase, CarouselMath.Event.AnimationEnd).state
        if (phase is CarouselMath.State.Idle) finish()
    }

    /** The strip is gone: nothing is composed beside the cover any more. */
    private fun finish() {
        // A release animation still running must stop with the strip: it writes the offset on every frame, and a drag of a whole
        // slot (its end = where it started) answered before it ends left the cover drawn one slot to the side, for good
        animation?.cancel()
        timeout?.cancel()
        phase = CarouselMath.State.Idle
        offsetPx = 0f
        leave = 0f
        shown = CoverNeighbours.NONE
        committedTrack = null
    }

    // ---- geometry and poses --------------------------------------------------------------------------------------

    internal fun measure() {
        val o = overlay
        val c = cover
        val attached = o?.isAttached == true && c?.isAttached == true
        if (attached) coverBounds = o!!.localBoundingBoxOf(c!!, clipBounds = false)
        pitchPx = CarouselMath.pitch(coverBounds.width, CarouselMath.SLOT_GAP_DP * density)
    }

    private fun slotOf(direction: SwipeDirection): CoverSlot = if (direction == SwipeDirection.PREVIOUS) shown.previous else shown.next

    private fun hasNeighbour(direction: SwipeDirection?): Boolean = direction != null && slotOf(direction) != CoverSlot.None

    private fun drawnOffset(dragPx: Float): Float {
        val direction = CarouselMath.directionOf(CarouselMath.travel(dragPx, pitchPx))
        return CarouselMath.stripOffset(dragPx, pitchPx, hasNeighbour(direction))
    }

    private val travel: Float get() = CarouselMath.travel(offsetPx, pitchPx)

    /** The neighbour on [direction]'s side: its alpha follows the ramp on its own side of the cover and is 0 on the other. */
    internal fun neighbourAlpha(direction: SwipeDirection): Float =
        if (CarouselMath.directionOf(travel) == direction && hasNeighbour(direction)) CarouselMath.neighbourAlpha(travel) else 0f

    internal fun neighbourScale(direction: SwipeDirection): Float =
        CarouselMath.neighbourScale(if (CarouselMath.directionOf(travel) == direction) travel else 0f)

    /** The cover's own pose: faded and shrunk by the ramp where a neighbour comes in; as the neighbour was once it settled. */
    internal val coverAlpha: Float
        get() = when (phase) {
            CarouselMath.State.Idle -> 1f
            CarouselMath.State.Settled -> CarouselMath.neighbourAlpha(1f - abs(travel))
            else -> CarouselMath.currentAlpha(coverRamp) * (1f - leave)
        }

    internal val coverScale: Float
        get() = when (phase) {
            CarouselMath.State.Idle -> 1f
            CarouselMath.State.Settled -> CarouselMath.neighbourScale(1f - abs(travel))
            else -> CarouselMath.currentScale(coverRamp)
        }

    private val coverRamp: Float get() = if (hasNeighbour(CarouselMath.directionOf(travel))) travel else 0f
}

/** The state for the player's cover and overlay; one per full player. */
@Composable
fun rememberCoverCarouselState(): CoverCarouselState {
    val scope = rememberCoroutineScope()
    return remember(scope) { CoverCarouselState(scope) { SystemClock.uptimeMillis() } }
}

/**
 * The cover's host of the swipe: it reports its bounds, hosts the drag gesture (outside the moving layer, so that the finger's
 * position does not shift with the cover) and moves, fades and shrinks its content by the hoisted state. [face] draws a
 * neighbour for the overlay (a track, or null = the loading placeholder) in this layout's look.
 */
@Composable
internal fun CarouselCover(
    carousel: CoverCarouselState,
    face: @Composable (MediaTrack?, Modifier) -> Unit,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val latestFace = rememberUpdatedState(face)
    val density = LocalDensity.current.density
    SideEffect { carousel.density = density }
    DisposableEffect(carousel) {
        carousel.faceHolder = latestFace
        onDispose {
            if (carousel.faceHolder === latestFace) carousel.faceHolder = null
            carousel.cover = null
        }
    }
    Box(
        modifier
            .onGloballyPositioned { carousel.cover = it }
            .pointerInput(carousel) { detectPlayerSwipe { carousel.swipe } }
            .graphicsLayer {
                translationX = carousel.offsetPx
                val scale = carousel.coverScale
                scaleX = scale
                scaleY = scale
                alpha = carousel.coverAlpha
                // The soft shadow is drawn behind the cover and outside its box: an offscreen layer (the default for alpha < 1)
                // cuts it at the box and leaves grey squares at the rounded corners, so the fade is applied per draw call
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        content = content
    )
}

/** What a sideways drag drives: the carousel's strip ([CoverCarouselState.swipe]) or a plain skip. */
internal class SwipeTarget(
    val start: () -> Unit,
    val dragBy: (deltaPx: Float) -> Unit,
    /** The finger lifted, at this horizontal velocity (px/s, signed as the drag). */
    val release: (velocityPxPerS: Float) -> Unit,
    val cancel: () -> Unit
)

/**
 * The player's sideways drag, shared by the covers and the player's root: what `detectHorizontalDragGestures` does, plus the
 * velocity at the lift (none when the finger rested before it) and a separate cancel. [target] is asked when the finger goes
 * down; null = no swipe now. The drag is taken only when it is more sideways than up or down as it passes the touch slop, so a
 * quick, slanted swipe up or down stays the vertical drag's (the queue, closing the player). Nothing is consumed before the
 * slop, so taps, the double tap / long press and the vertical pull keep working, and a drag a child has consumed is left to it:
 * one swipe is one skip.
 */
internal suspend fun PointerInputScope.detectPlayerSwipe(target: () -> SwipeTarget?) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val swipe = target() ?: return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPointerInputChange(down)
        var over = 0f
        var upOrDown = false
        val slop = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
            val moved = change.position - down.position
            // Once up or down, the gesture is never taken back, however it turns
            if (abs(moved.y) > abs(moved.x)) upOrDown = true
            if (!upOrDown) {
                change.consume()
                over = overSlop
            }
        } ?: return@awaitEachGesture
        tracker.addPointerInputChange(slop)
        var lastMove = slop.uptimeMillis
        swipe.start()
        swipe.dragBy(over)
        val lifted = horizontalDrag(slop.id) { change ->
            tracker.addPointerInputChange(change)
            lastMove = change.uptimeMillis
            swipe.dragBy(change.positionChange().x)
            change.consume()
        }
        if (!lifted) {
            swipe.cancel()
            return@awaitEachGesture
        }
        val up = currentEvent.changes.firstOrNull { it.id == slop.id }
        val rested = up != null && up.uptimeMillis - lastMove > FLICK_STALE_MS
        swipe.release(if (rested) 0f else tracker.calculateVelocity().x)
    }
}

/**
 * The overlay of the swipe, at the player's root above every other widget: the previous and next neighbours while the strip is
 * out (nothing at rest), moving with the finger, faded and scaled by the ramp, clipped to the screen. It has no pointer handling
 * at all (a tap meant for the seek bar or a knob under it goes through) and its nodes carry no description: they are decorative.
 */
@Composable
internal fun CoverCarouselOverlay(carousel: CoverCarouselState) {
    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .onGloballyPositioned { carousel.overlay = it }
    ) {
        if (!carousel.showsNeighbours) return@Box
        val face = carousel.faceHolder?.value ?: return@Box
        val bounds = carousel.coverBounds
        val pitch = carousel.pitchPx
        val density = LocalDensity.current
        val width = with(density) { bounds.width.toDp() }
        val height = with(density) { bounds.height.toDp() }
        listOf(SwipeDirection.PREVIOUS, SwipeDirection.NEXT).forEach { direction ->
            val slot = if (direction == SwipeDirection.PREVIOUS) carousel.shown.previous else carousel.shown.next
            if (slot == CoverSlot.None) return@forEach
            val side = if (direction == SwipeDirection.PREVIOUS) -pitch else pitch
            Box(
                Modifier
                    .offset { IntOffset((bounds.left + side).roundToInt(), bounds.top.roundToInt()) }
                    .size(width, height)
                    .graphicsLayer {
                        translationX = carousel.offsetPx
                        val scale = carousel.neighbourScale(direction)
                        scaleX = scale
                        scaleY = scale
                        alpha = carousel.neighbourAlpha(direction)
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    }
                    .clearAndSetSemantics { testTag = if (direction == SwipeDirection.PREVIOUS) NEIGHBOUR_PREVIOUS_TAG else NEIGHBOUR_NEXT_TAG }
            ) {
                face((slot as? CoverSlot.Entry)?.track, Modifier.fillMaxSize())
            }
        }
    }
}

/** A wave's loading slot: a placeholder card in the cover's [shape] with a ring (canvas `sw-p-wave-end`). */
@Composable
internal fun CoverLoadingCard(shape: Shape, modifier: Modifier) {
    Box(
        modifier
            .clip(shape)
            .background(HiFi.Placeholder)
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator(
            modifier = Modifier.fillMaxSize(0.2f),
            color = Color.White,
            trackColor = Color.White.copy(alpha = 0.16f),
            strokeWidth = 3.dp
        )
    }
}
