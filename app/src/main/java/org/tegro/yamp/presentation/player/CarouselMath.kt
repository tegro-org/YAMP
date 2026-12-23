package org.tegro.yamp.presentation.player

import kotlin.math.abs

/** Which way a swipe on the cover goes: a finger to the right brings the previous track, to the left the next. */
enum class SwipeDirection { PREVIOUS, NEXT }

/**
 * The numbers and curves of the swipe with neighbour covers (Phase 11-a, C; canvas `Design/yamp/swipe.jsx`, boards
 * `sw-rules` and `sw-ramp`, approved). Pure: no Compose, no clock, no engine. Distances are px unless named `Dp`;
 * "travel" is the cover's distance in pitches (cover width + gap), signed: + = finger to the right = previous.
 */
object CarouselMath {
    /** The neighbour's alpha and scale and the current cover's fade are complete at this fraction of the travel. */
    const val RAMP_END = 0.60f

    /** The neighbour's scale at the start of the drag (1 at the ramp end). */
    const val NEIGHBOUR_START_SCALE = 0.90f

    /** The current cover's alpha at the ramp end (from 1). */
    const val CURRENT_ALPHA_AT_RAMP_END = 0.60f

    /** The current cover's scale at the ramp end (from 1). */
    const val CURRENT_SCALE_AT_RAMP_END = 0.94f

    /** Released past this fraction of the pitch the swipe commits. */
    const val COMMIT_TRAVEL = 0.375f

    /** A flick faster than this commits whatever the distance. */
    const val FLICK_DP_PER_S = 500f

    /** ... but only after the cover moved at least this far (a touch-down jitter is no flick; the board's 0.03). */
    const val FLICK_MIN_TRAVEL = 0.03f

    /** The gap between neighbouring slots; the pitch is the cover width plus this. */
    const val SLOT_GAP_DP = 16f

    /** The cover follows the finger this much where there is no neighbour (first / last track). */
    const val RESISTANCE = 0.35f

    /** The release animation (the neighbour slides into the centre, or the cover comes back). */
    const val RELEASE_ANIMATION_MS = 220

    /** After a commit with no change of the centre entry for this long, the strip springs back. */
    const val NO_CHANGE_TIMEOUT_MS = 400L

    /** A drag shorter than this fraction of the pitch is no swipe at all. */
    private const val DEAD_TRAVEL = 0.0005f

    /** The distance between the centres of neighbouring slots. */
    fun pitch(coverWidth: Float, gap: Float = SLOT_GAP_DP): Float = coverWidth + gap

    /** The signed travel of a drag of [dragPx] in pitches, within -1..1 (one slot at most). */
    fun travel(dragPx: Float, pitch: Float): Float = if (pitch <= 0f) 0f else (dragPx / pitch).coerceIn(-1f, 1f)

    fun directionOf(travel: Float): SwipeDirection? = when {
        travel > DEAD_TRAVEL -> SwipeDirection.PREVIOUS
        travel < -DEAD_TRAVEL -> SwipeDirection.NEXT
        else -> null
    }

    /** The one eased curve of all four values: smoothstep over the first [RAMP_END] of the (unsigned) travel [t]. */
    fun ramp(t: Float, rampEnd: Float = RAMP_END): Float {
        val x = (abs(t) / rampEnd).coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    fun neighbourAlpha(t: Float): Float = ramp(t)

    fun neighbourScale(t: Float): Float = NEIGHBOUR_START_SCALE + (1f - NEIGHBOUR_START_SCALE) * ramp(t)

    fun currentAlpha(t: Float): Float = 1f - (1f - CURRENT_ALPHA_AT_RAMP_END) * ramp(t)

    fun currentScale(t: Float): Float = 1f - (1f - CURRENT_SCALE_AT_RAMP_END) * ramp(t)

    /**
     * Released at [travel] (signed, pitches) moving at [velocityDpPerS] (signed the same way): past [COMMIT_TRAVEL], or
     * a flick in the direction of the drag.
     */
    fun shouldCommit(travel: Float, velocityDpPerS: Float): Boolean {
        val distance = abs(travel)
        if (distance >= COMMIT_TRAVEL) return true
        val sameWay = velocityDpPerS * travel > 0f
        return sameWay && abs(velocityDpPerS) >= FLICK_DP_PER_S && distance > FLICK_MIN_TRAVEL
    }

    /** Where the strip is drawn for a drag of [dragPx]: 1:1 with a neighbour, [RESISTANCE] without; one pitch at most. */
    fun stripOffset(dragPx: Float, pitch: Float, hasNeighbour: Boolean): Float =
        (if (hasNeighbour) dragPx else dragPx * RESISTANCE).coerceIn(-pitch, pitch)

    // ---- the release: a small state machine, pure --------------------------------------------------------------

    /** What the strip is doing. Entries are identified by ENTRY id (a track may be queued twice), never by track id. */
    sealed interface State {
        /** Nothing is composed or drawn beside the cover. */
        data object Idle : State

        /** The finger is down; [dragPx] is the strip's raw offset (+ = right), rebased when the centre changes. */
        data class Dragging(val dragPx: Float) : State

        /**
         * Released past the threshold; the skip was called at [startedAtMs]. [targetKey] is the entry swiped to, or
         * null where it is not known yet (a wave's loading slot).
         */
        data class Committing(val direction: SwipeDirection, val targetKey: Long?, val startedAtMs: Long) : State

        /** The centre became the entry swiped to and the strip was rebased; the animation to the rest is running. */
        data object Settled : State

        /** The strip springs back to the current cover (a short release, no neighbour, a timeout). */
        data object Cancelling : State

        /** The centre changed to something else: today's slide / fade plays, the strip is gone. */
        data object FallingBack : State
    }

    sealed interface Event {
        /** The finger went down; [carryPx] is where the strip is drawn now (a new swipe on a moving strip). */
        data class DragStart(val carryPx: Float = 0f) : Event

        data class DragBy(val deltaPx: Float) : Event

        /** The system took the gesture away (a cancel, not a lift): the strip springs back and nothing is called. */
        data object Cancel : Event

        /**
         * The finger lifted. [hasNeighbour]: the slot on the drag's side holds an entry or a loading placeholder;
         * [targetKey] its entry id (null for a placeholder). [pitchPx] and [velocityDpPerS] as in [shouldCommit].
         */
        data class Release(
            val pitchPx: Float,
            val velocityDpPerS: Float,
            val hasNeighbour: Boolean,
            val targetKey: Long?,
            val nowMs: Long
        ) : Event

        /** The centre entry is now [newKey]; [previousKey] / [nextKey] were the neighbours composed before the change. */
        data class CentreChanged(val newKey: Long?, val previousKey: Long?, val nextKey: Long?, val pitchPx: Float) : Event

        /** A scheduled check, [NO_CHANGE_TIMEOUT_MS] after the commit. */
        data class Timeout(val nowMs: Long) : Event

        /** The release / rebase / fall-back animation finished. */
        data object AnimationEnd : Event
    }

    /** What the UI must do now besides drawing the state. */
    sealed interface Effect {
        /** Call the controller: `playNext()` / `playPreviousTrack()` (the first entry's restart is the controller's). */
        data class Skip(val direction: SwipeDirection) : Effect

        /** Shift the strip's offset by [deltaPx] so that nothing jumps: the slots were renamed by one. */
        data class Rebase(val deltaPx: Float) : Effect

        /** Today's slide / fade for the new centre. */
        data object FallBack : Effect

        /** Animate the strip back to the rest. */
        data object SpringBack : Effect
    }

    data class Step(val state: State, val effect: Effect? = null)

    fun reduce(state: State, event: Event): Step = when (event) {
        is Event.DragStart -> Step(State.Dragging(event.carryPx))
        is Event.DragBy -> if (state is State.Dragging) Step(State.Dragging(state.dragPx + event.deltaPx)) else Step(state)
        is Event.Release -> if (state is State.Dragging) release(state, event) else Step(state)
        Event.Cancel -> if (state is State.Dragging) Step(State.Cancelling) else Step(state)
        is Event.CentreChanged -> centreChanged(state, event)
        is Event.Timeout ->
            if (state is State.Committing && event.nowMs - state.startedAtMs >= NO_CHANGE_TIMEOUT_MS) Step(State.Cancelling, Effect.SpringBack)
            else Step(state)
        Event.AnimationEnd -> when (state) {
            State.Settled, State.Cancelling, State.FallingBack -> Step(State.Idle)
            else -> Step(state)
        }
    }

    private fun release(state: State.Dragging, e: Event.Release): Step {
        val travel = travel(state.dragPx, e.pitchPx)
        val direction = directionOf(travel) ?: return Step(State.Idle)
        val passed = shouldCommit(travel, e.velocityDpPerS)
        return when {
            // No neighbour: the strip springs back; only a swipe right past the threshold calls the skip, which on the
            // first entry restarts the track as Prev does (a shuffled queue has no previous either); to the left, nothing.
            !e.hasNeighbour ->
                Step(State.Cancelling, if (passed && direction == SwipeDirection.PREVIOUS) Effect.Skip(direction) else null)
            !passed -> Step(State.Cancelling)
            else -> Step(State.Committing(direction, e.targetKey, e.nowMs), Effect.Skip(direction))
        }
    }

    private fun centreChanged(state: State, e: Event.CentreChanged): Step = when (state) {
        is State.Committing -> {
            val arrived = state.targetKey == null || e.newKey == state.targetKey
            if (arrived) Step(State.Settled, Effect.Rebase(rebase(state.direction, e.pitchPx))) else Step(State.FallingBack, Effect.FallBack)
        }
        // The slots are renamed by one under the finger (a rapid second swipe, an automatic advance): same picture
        is State.Dragging -> when (e.newKey) {
            null -> Step(State.FallingBack, Effect.FallBack)
            e.nextKey -> rebased(state, SwipeDirection.NEXT, e.pitchPx)
            e.previousKey -> rebased(state, SwipeDirection.PREVIOUS, e.pitchPx)
            else -> Step(State.FallingBack, Effect.FallBack)
        }
        State.Cancelling -> Step(State.FallingBack, Effect.FallBack)
        // Nothing drawn (Idle), or already on its way out: the normal slide-in plays by itself
        else -> Step(state)
    }

    /** The strip's offset change when the centre moves one slot to [direction]: next = +1 pitch, previous = -1. */
    private fun rebase(direction: SwipeDirection, pitchPx: Float): Float =
        if (direction == SwipeDirection.NEXT) pitchPx else -pitchPx

    private fun rebased(state: State.Dragging, direction: SwipeDirection, pitchPx: Float): Step {
        val delta = rebase(direction, pitchPx)
        return Step(State.Dragging(state.dragPx + delta), Effect.Rebase(delta))
    }
}
