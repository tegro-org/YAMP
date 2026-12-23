package org.tegro.yamp.presentation.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.presentation.player.CarouselMath.Effect
import org.tegro.yamp.presentation.player.CarouselMath.Event
import org.tegro.yamp.presentation.player.CarouselMath.State

/** The pure numbers and the release state machine of the swipe with neighbour covers (canvas boards sw-rules, sw-ramp). */
class CarouselMathTest {
    private val pitch = 344f // a 328 dp cover + the 16 dp gap

    @Test
    fun theConstantsAreTheBoardsTable() {
        assertEquals(0.60f, CarouselMath.RAMP_END, 0f)
        assertEquals(0.90f, CarouselMath.NEIGHBOUR_START_SCALE, 0f)
        assertEquals(0.60f, CarouselMath.CURRENT_ALPHA_AT_RAMP_END, 0f)
        assertEquals(0.94f, CarouselMath.CURRENT_SCALE_AT_RAMP_END, 0f)
        assertEquals(0.375f, CarouselMath.COMMIT_TRAVEL, 0f)
        assertEquals(500f, CarouselMath.FLICK_DP_PER_S, 0f)
        assertEquals(16f, CarouselMath.SLOT_GAP_DP, 0f)
        assertEquals(0.35f, CarouselMath.RESISTANCE, 0f)
        assertEquals(220, CarouselMath.RELEASE_ANIMATION_MS)
        assertEquals(400L, CarouselMath.NO_CHANGE_TIMEOUT_MS)
    }

    @Test
    fun thePitchIsTheCoverPlusTheGapAndTheTravelIsSignedAndWithinOneSlot() {
        assertEquals(344f, CarouselMath.pitch(328f), 0f)
        assertEquals(0.5f, CarouselMath.travel(172f, 344f), 1e-6f)
        assertEquals(-0.5f, CarouselMath.travel(-172f, 344f), 1e-6f)
        assertEquals(1f, CarouselMath.travel(900f, 344f), 0f)
        assertEquals(-1f, CarouselMath.travel(-900f, 344f), 0f)
        assertEquals("no pitch yet", 0f, CarouselMath.travel(50f, 0f), 0f)
    }

    @Test
    fun theRampAt25_50_70PercentIsTheBoards() {
        assertEquals(0.38f, CarouselMath.neighbourAlpha(0.25f), 0.005f)
        assertEquals(0.93f, CarouselMath.neighbourAlpha(0.50f), 0.005f)
        assertEquals(1.00f, CarouselMath.neighbourAlpha(0.70f), 0f)
        assertEquals(0f, CarouselMath.neighbourAlpha(0f), 0f)
        assertEquals("symmetric: the travel is unsigned", CarouselMath.neighbourAlpha(0.25f), CarouselMath.neighbourAlpha(-0.25f), 0f)
    }

    @Test
    fun theScalesAndTheCurrentCoverFollowTheSameCurve() {
        assertEquals(0.90f, CarouselMath.neighbourScale(0f), 0f)
        assertEquals(1.00f, CarouselMath.neighbourScale(0.60f), 1e-6f)
        assertEquals(1.00f, CarouselMath.neighbourScale(1f), 1e-6f)
        assertEquals(0.90f + 0.10f * CarouselMath.ramp(0.25f), CarouselMath.neighbourScale(0.25f), 1e-6f)
        assertEquals(1f, CarouselMath.currentAlpha(0f), 0f)
        assertEquals(0.60f, CarouselMath.currentAlpha(0.60f), 1e-6f)
        assertEquals(0.60f, CarouselMath.currentAlpha(1f), 1e-6f)
        assertEquals(1f, CarouselMath.currentScale(0f), 0f)
        assertEquals(0.94f, CarouselMath.currentScale(0.60f), 1e-6f)
        assertEquals("25 %: the current cover is only part-way", 1f - 0.4f * CarouselMath.ramp(0.25f), CarouselMath.currentAlpha(0.25f), 1e-6f)
    }

    @Test
    fun aReleaseCommitsByDistanceOrByFlick() {
        assertFalse(CarouselMath.shouldCommit(0.30f, 0f))
        assertTrue(CarouselMath.shouldCommit(0.375f, 0f))
        assertTrue(CarouselMath.shouldCommit(-0.40f, 0f))
        // a flick in the drag's direction commits a short drag, a slow one does not, and a flick against the drag does not
        assertTrue(CarouselMath.shouldCommit(0.10f, 500f))
        assertTrue(CarouselMath.shouldCommit(-0.10f, -900f))
        assertFalse(CarouselMath.shouldCommit(0.10f, 499f))
        assertFalse(CarouselMath.shouldCommit(0.10f, -900f))
        assertFalse("a jitter is no flick", CarouselMath.shouldCommit(0.02f, 900f))
    }

    @Test
    fun withoutANeighbourTheStripResistsAndNeverLeavesOneSlot() {
        assertEquals(100f, CarouselMath.stripOffset(100f, pitch, hasNeighbour = true), 0f)
        assertEquals(35f, CarouselMath.stripOffset(100f, pitch, hasNeighbour = false), 1e-4f)
        assertEquals(-35f, CarouselMath.stripOffset(-100f, pitch, hasNeighbour = false), 1e-4f)
        assertEquals(-pitch, CarouselMath.stripOffset(-1000f, pitch, hasNeighbour = true), 0f)
        assertEquals(pitch, CarouselMath.stripOffset(5000f, pitch, hasNeighbour = false), 0f)
    }

    // ---- the state machine ----

    private fun drag(vararg deltas: Float): State =
        deltas.fold(CarouselMath.reduce(State.Idle, Event.DragStart()).state) { s, d -> CarouselMath.reduce(s, Event.DragBy(d)).state }

    private fun release(s: State, velocity: Float = 0f, has: Boolean = true, target: Long? = 7L, now: Long = 1_000L) =
        CarouselMath.reduce(s, Event.Release(pitch, velocity, has, target, now))

    @Test
    fun aDragFollowsTheFingerAndAnIdleStripIgnoresDragsAndTimeouts() {
        assertEquals(State.Dragging(-30f), drag(-10f, -20f))
        assertEquals(State.Idle, CarouselMath.reduce(State.Idle, Event.DragBy(5f)).state)
        assertEquals(CarouselMath.Step(State.Idle), CarouselMath.reduce(State.Idle, Event.Timeout(9_999L)))
    }

    @Test
    fun aReleasePastTheThresholdCommitsAndCallsTheSkipInTheDirectionOfTheFinger() {
        val left = release(drag(-0.5f * pitch))
        assertEquals(State.Committing(SwipeDirection.NEXT, 7L, 1_000L), left.state)
        assertEquals(Effect.Skip(SwipeDirection.NEXT), left.effect)

        val right = release(drag(0.4f * pitch))
        assertEquals(State.Committing(SwipeDirection.PREVIOUS, 7L, 1_000L), right.state)
        assertEquals(Effect.Skip(SwipeDirection.PREVIOUS), right.effect)

        val flick = release(drag(-0.1f * pitch), velocity = -700f)
        assertEquals(Effect.Skip(SwipeDirection.NEXT), flick.effect)
    }

    @Test
    fun aShortReleaseCancelsAndCallsNothing() {
        val step = release(drag(-0.2f * pitch))
        assertEquals(State.Cancelling, step.state)
        assertNull(step.effect)
        assertEquals(State.Idle, CarouselMath.reduce(step.state, Event.AnimationEnd).state)
    }

    @Test
    fun aReleaseWithNoDragIsNothing() {
        assertEquals(State.Idle, release(drag()).state)
    }

    @Test
    fun withNoNeighbourOnlyASwipeRightPastTheThresholdCallsTheRestart() {
        val first = release(drag(0.5f * pitch), has = false)
        assertEquals(State.Cancelling, first.state)
        assertEquals("the controller restarts the first entry", Effect.Skip(SwipeDirection.PREVIOUS), first.effect)

        val shortFirst = release(drag(0.1f * pitch), has = false)
        assertNull(shortFirst.effect)

        val last = release(drag(-0.9f * pitch), has = false, velocity = -3_000f)
        assertEquals("the last entry with repeat off: nothing happens", CarouselMath.Step(State.Cancelling), last)
    }

    @Test
    fun theCentreBecomingTheEntrySwipedToRebasesByOnePitchAndSettles() {
        val committing = release(drag(-0.5f * pitch)).state
        val next = CarouselMath.reduce(committing, Event.CentreChanged(newKey = 7L, previousKey = 3L, nextKey = 7L, pitchPx = pitch))
        assertEquals(State.Settled, next.state)
        assertEquals("the next slot was -1 pitch from the centre: it becomes the centre, the offset moves by +1 pitch", Effect.Rebase(pitch), next.effect)

        val back = release(drag(0.5f * pitch), target = 3L).state
        val previous = CarouselMath.reduce(back, Event.CentreChanged(3L, 3L, 7L, pitch))
        assertEquals(Effect.Rebase(-pitch), previous.effect)
        assertEquals(State.Idle, CarouselMath.reduce(previous.state, Event.AnimationEnd).state)
    }

    @Test
    fun aLoadingSlotIsReplacedByWhateverTheWaveDelivers() {
        val committing = release(drag(-0.5f * pitch), target = null).state
        val step = CarouselMath.reduce(committing, Event.CentreChanged(newKey = 42L, previousKey = 3L, nextKey = null, pitchPx = pitch))
        assertEquals(State.Settled, step.state)
        assertEquals(Effect.Rebase(pitch), step.effect)
    }

    @Test
    fun aCentreThatBecomesSomethingElseFallsBack() {
        val committing = release(drag(-0.5f * pitch)).state
        val step = CarouselMath.reduce(committing, Event.CentreChanged(newKey = 99L, previousKey = 3L, nextKey = 7L, pitchPx = pitch))
        assertEquals(State.FallingBack, step.state)
        assertEquals(Effect.FallBack, step.effect)
        assertEquals(State.Idle, CarouselMath.reduce(step.state, Event.AnimationEnd).state)

        val dragging = CarouselMath.reduce(drag(-10f), Event.CentreChanged(99L, 3L, 7L, pitch))
        assertEquals(Effect.FallBack, dragging.effect)
        val noCentre = CarouselMath.reduce(drag(-10f), Event.CentreChanged(null, null, null, pitch))
        assertEquals("no centre is no neighbour", Effect.FallBack, noCentre.effect)
    }

    @Test
    fun noChangeWithinTheTimeoutSpringsBackAndOnlyAfterIt() {
        val committing = release(drag(-0.5f * pitch), now = 1_000L).state
        assertEquals(CarouselMath.Step(committing), CarouselMath.reduce(committing, Event.Timeout(1_399L)))
        val step = CarouselMath.reduce(committing, Event.Timeout(1_400L))
        assertEquals(State.Cancelling, step.state)
        assertEquals(Effect.SpringBack, step.effect)
    }

    @Test
    fun aTrackThatArrivesAfterTheSpringBackFallsBackToTheNormalSlide() {
        val cancelling = CarouselMath.reduce(release(drag(-0.5f * pitch)).state, Event.Timeout(2_000L)).state
        assertEquals(Effect.FallBack, CarouselMath.reduce(cancelling, Event.CentreChanged(7L, 3L, 7L, pitch)).effect)
        // and at rest an automatic advance draws nothing of ours
        assertEquals(CarouselMath.Step(State.Idle), CarouselMath.reduce(State.Idle, Event.CentreChanged(7L, 3L, 7L, pitch)))
    }

    @Test
    fun aRapidSecondSwipeOnAMovingStripDoesNotJump() {
        // First swipe committed: the strip sits one slot to the left (offset -pitch), waiting for the engine
        val committing = release(drag(-0.5f * pitch)).state
        // The finger goes down again on the moving strip: it carries the drawn offset
        var s = CarouselMath.reduce(committing, Event.DragStart(carryPx = -pitch)).state
        assertEquals(State.Dragging(-pitch), s)
        val drawnBefore = s as State.Dragging
        // The engine's answer to the first skip arrives while the finger is down: the slots are renamed and the offset
        // moves by one pitch, so the entry swiped to stays exactly where it was drawn
        val step = CarouselMath.reduce(s, Event.CentreChanged(newKey = 7L, previousKey = 3L, nextKey = 7L, pitchPx = pitch))
        val rebased = step.state as State.Dragging
        assertEquals(Effect.Rebase(pitch), step.effect)
        assertEquals(drawnBefore.dragPx + pitch, rebased.dragPx, 1e-4f)
        s = CarouselMath.reduce(rebased, Event.DragBy(-0.5f * pitch)).state
        val second = release(s, target = 8L, now = 1_100L)
        assertEquals("the second swipe is judged on its own distance", Effect.Skip(SwipeDirection.NEXT), second.effect)
    }

    @Test
    fun anAutomaticAdvanceWhileDraggingRebasesBothWays() {
        val next = CarouselMath.reduce(drag(-0.3f * pitch), Event.CentreChanged(7L, 3L, 7L, pitch))
        assertEquals(0.7f * pitch, (next.state as State.Dragging).dragPx, 1e-3f)
        val previous = CarouselMath.reduce(drag(0.3f * pitch), Event.CentreChanged(3L, 3L, 7L, pitch))
        assertEquals(-0.7f * pitch, (previous.state as State.Dragging).dragPx, 1e-3f)
    }

    @Test
    fun aTrackQueuedTwiceIsToldApartByItsEntryNotItsTrack() {
        // entries 10 and 11 are the same track: the centre key (the entry id) still changes from 10 to 11
        val committing = release(drag(-0.5f * pitch), target = 11L).state
        val step = CarouselMath.reduce(committing, Event.CentreChanged(newKey = 11L, previousKey = 9L, nextKey = 11L, pitchPx = pitch))
        assertEquals(State.Settled, step.state)
    }

    @Test
    fun aCancelledGestureSpringsBackAndCallsNothingWhateverTheDistance() {
        val step = CarouselMath.reduce(drag(-0.9f * pitch), Event.Cancel)
        assertEquals(State.Cancelling, step.state)
        assertNull("a cancel is not a lift: no skip", step.effect)
        assertEquals("only a drag can be cancelled", State.Idle, CarouselMath.reduce(State.Idle, Event.Cancel).state)
    }
}
