package org.tegro.yamp.presentation.player

import org.tegro.yamp.presentation.testString
import org.tegro.yamp.R
import org.tegro.yamp.presentation.common.supportsDislikes
import android.app.Application
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.hifi.LocalHiFiLite
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlin.math.abs

/**
 * Swiping the cover sideways (user, head unit; Phase 11-a C): in portrait and in the wide player, the car layout included (a phone, a
 * foldable's inner screen or a head unit), the neighbours come in while the finger drags, the skip is called at release, and nothing
 * extra exists at rest; the player's screen-wide swipe ([PlayerSwipeTest]) never adds a second skip. Lite mode and a station keep the
 * plain swipe: the cover follows the finger, springs back and one swipe past the threshold skips exactly one track. All through the production `FullScreenPlayer`, wired as `PlayerHost` does:
 * `coverNeighbours` from an `ActiveQueue`, `onSwipePrevious` apart from the Prev button's `onPrevClick`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class CoverSwipeTest {

    @get:Rule
    val compose = createComposeRule()

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).build())
    }

    private val tracks = listOf("Wish You Were Here", "Shine On", "Dogs", "Pigs", "Sheep").mapIndexed { i, title ->
        TrackDetailsDto(id = JsonPrimitive("${i + 1}"), title = title, artists = listOf(ArtistDto(name = "Pink Floyd")), durationMs = 312_000)
            .toTrack()
    }

    /** What the "engine" does when a skip is called: nothing (a refused skip), the neighbour (as it should), or a jump elsewhere. */
    private enum class Engine { STAYS, FOLLOWS, JUMPS }

    private val cursor = mutableIntStateOf(1)
    private var engine = Engine.STAYS
    private var prevs = 0
    private var swipePrevs = 0
    private var nexts = 0
    private var plays = 0
    private var dislikes = 0
    private lateinit var carousel: CoverCarouselState

    /** Where the cover is at rest (px): fingers go down here, since the drag host stays in the slot while the cover moves. */
    private var restCentre = Offset.Zero

    /** `PlayerHost`'s derivation: the neighbours of an active queue of [tracks]. */
    private fun neighbours(at: Int, kind: QueueKind = QueueKind.STATIC, repeat: RepeatMode = RepeatMode.OFF) = ActiveQueue(
        queue = PlayQueue(id = 1L, name = "q", kind = kind, repeat = repeat),
        entries = tracks.mapIndexed { i, t -> QueueEntry(entryId = 100L + i, queueId = 1L, position = i, originalPosition = i, ref = t.ref, title = t.title, artist = "A") },
        tracks = tracks,
        cursorIndex = at
    ).coverNeighbours(isRadio = false, skipExplicit = false)

    private fun show(
        at: Int = 1,
        car: Boolean = false,
        likeGestures: Boolean = false,
        lite: Boolean = false,
        kind: QueueKind = QueueKind.STATIC,
        repeat: RepeatMode = RepeatMode.OFF,
        radio: Track? = null
    ) {
        cursor.intValue = at
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalHiFiLite provides lite) {
                    carousel = rememberCoverCarouselState()
                    val c = cursor.intValue
                    val playing = radio ?: tracks[c]
                    FullScreenPlayer(
                        coverNeighbours = if (radio != null) CoverNeighbours.NONE else neighbours(c, kind, repeat),
                        onSwipePrevious = {
                            swipePrevs++
                            if (engine == Engine.FOLLOWS) cursor.intValue = (cursor.intValue - 1).coerceAtLeast(0)
                        },
                        carousel = carousel,
                        account = null,
                        track = playing, canDislike = playing.supportsDislikes, isPlaying = false, isLiked = false, progress = { 82_000L }, queue = tracks,
                        onPlayPauseClick = { plays++ }, onToggleLike = {},
                        onNextClick = {
                            nexts++
                            when (engine) {
                                Engine.FOLLOWS -> cursor.intValue = (cursor.intValue + 1).coerceAtMost(tracks.lastIndex)
                                Engine.JUMPS -> cursor.intValue = 4
                                Engine.STAYS -> Unit
                            }
                        },
                        onPrevClick = { prevs++ },
                        onSeekTo = {}, onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {},
                        onDislikeClick = { dislikes++ }, carLayout = car, likeGestures = likeGestures
                    )
                }
            }
        }
        settle()
        restCentre = with(compose.density) {
            (if (radio != null) compose.onNodeWithTag(PLAYER_COVER_TAG, useUnmergedTree = true) else cover()).getUnclippedBoundsInRoot().let { Offset((it.left + it.width / 2).toPx(), (it.top + it.height / 2).toPx()) }
        }
    }

    private fun settle(times: Int = 20) = repeat(times) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** The portrait cover uses the cover description; the wide one carries the title. */
    private fun cover(): SemanticsNodeInteraction {
        val portrait = compose.onAllNodesWithContentDescription(testString(R.string.cd_cover), useUnmergedTree = true)
        return if (portrait.fetchSemanticsNodes().isNotEmpty()) portrait[0]
        else compose.onAllNodesWithContentDescription(tracks[cursor.intValue].title, useUnmergedTree = true)[0]
    }

    private fun left() = cover().getUnclippedBoundsInRoot().left.value

    private fun neighbourNodes(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true)

    private fun assertNoNeighboursComposed(why: String) {
        assertTrue("$why: phase ${carousel.phase}", carousel.phase == CarouselMath.State.Idle)
        neighbourNodes(NEIGHBOUR_NEXT_TAG).assertCountEquals(0)
        neighbourNodes(NEIGHBOUR_PREVIOUS_TAG).assertCountEquals(0)
    }

    /** Finger down on the cover and dragged by [steps] moves of [dx] px (negative = left), still held. */
    private fun hold(dx: Float, steps: Int) {
        compose.onRoot().performTouchInput {
            down(restCentre)
            repeat(steps) { moveBy(Offset(dx, 0f), delayMillis = 16) }
        }
        // The overlay is composed a frame or two after the drag starts
        settle(3)
    }

    /** The finger rests a moment (no flick) and lifts. */
    private fun lift() {
        advance(150)
        compose.onRoot().performTouchInput { up() }
    }

    /** A drag of [steps] x [dx] px and the lift with it (a quick swipe: it is a flick, too). */
    private fun swipe(dx: Float, steps: Int) = compose.onRoot().performTouchInput {
        down(restCentre)
        repeat(steps) { moveBy(Offset(dx, 0f), delayMillis = 16) }
        up()
    }

    private fun swipeLeft() = swipe(-30f, 14)
    private fun swipeRight() = swipe(30f, 14)

    private fun travel() = carousel.offsetPx / carousel.pitchPx

    // ---- the plain swipe (lite mode, a station) --------------------------------------------------------------

    /** The cover follows the finger and springs back; one swipe past the threshold skips one track (the plain swipe). */
    private fun assertFollowsAndSkips() {
        val rest = left()
        // Held part-way: the cover is where the finger took it
        cover().performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(24f, 0f), delayMillis = 16) }
        }
        settle()
        assertTrue("the cover follows the finger: $rest → ${left()}", left() > rest + 20f)
        cover().performTouchInput { up() }
        settle()
        assertEquals("a short drag springs back", rest, left(), 0.5f)
        assertEquals("a short drag skips nothing", 0 to 0, prevs to nexts)

        cover().performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(-30f, 0f), delayMillis = 16) }
            up()
        }
        settle()
        assertEquals("one swipe left: exactly one next", 0 to 1, prevs to nexts)
        assertEquals(rest, left(), 0.5f)
        cover().performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(30f, 0f), delayMillis = 16) }
            up()
        }
        settle()
        assertEquals("one swipe right: exactly one previous track, as with the carousel", 1 to 1, swipePrevs to nexts)
        assertEquals("the Prev button's restart rule is not used", 0, prevs)
        assertNoNeighboursComposed("the plain swipe draws no neighbours")
    }

    /**
     * The car layout (large controls on a phone on its side, a head unit, a big inner screen) has the carousel too: the neighbours come
     * in while the finger drags, and one swipe skips exactly once: the screen-wide swipe must not add a second skip.
     */
    private fun assertCarLayoutHasTheCarousel() {
        engine = Engine.FOLLOWS
        assertDragShowsTheNeighbourByTheRamp()
        swipeLeft()
        settle()
        assertEquals("one swipe left: exactly one next", 0 to 1, prevs to nexts)
        swipeRight()
        settle()
        assertEquals("one swipe right: exactly one previous, by the carousel's call, not the Prev button's", 1 to 1, swipePrevs to nexts)
        assertEquals("the Prev button's rule is not used", 0, prevs)
        assertNoNeighboursComposed("after the swipes")
    }

    /** "Large controls" on a phone on its side, with likes by gestures (double tap / hold on the cover): the car layout. */
    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun largeControlsWithLikeGestures() {
        show(car = true, likeGestures = true)
        assertCarLayoutHasTheCarousel()
    }

    /** A head unit in the car layout. */
    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun headUnitCarLayout() {
        show(car = true)
        assertCarLayoutHasTheCarousel()
    }

    /** A near-square inner screen of a foldable (2176 x 1812 px) with the car layout. */
    @Test
    @Config(qualifiers = "w840dp-h700dp-xhdpi")
    fun foldInnerScreenCarLayout() {
        show(car = true)
        assertCarLayoutHasTheCarousel()
    }

    /** Lite mode («Минимум» animations): today's plain swipe in every layout; no neighbour is ever composed. */
    @Test
    fun liteModeKeepsThePlainSwipe() {
        show(lite = true)
        assertFollowsAndSkips()
    }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun liteModeKeepsThePlainSwipeOnTheWidePlayer() {
        show(lite = true)
        assertFollowsAndSkips()
    }

    /** A station's cover (FM / radio): the plain swipe; to the right is the previous track's call (it steps the station). */
    @Test
    fun aStationKeepsThePlainSwipe() {
        val station = Track(
            ref = TrackRef.of("radio", "fm1"), title = "FM One", artists = emptyList(), album = null, durationMs = null, cover = null, explicit = false
        )
        show(radio = station)
        val side = compose.onNodeWithTag(PLAYER_COVER_TAG, useUnmergedTree = true)
        side.performTouchInput {
            down(center)
            repeat(14) { moveBy(Offset(30f, 0f), delayMillis = 16) }
            up()
        }
        settle()
        assertEquals("the plain swipe right is the previous track's call", 1 to 0, swipePrevs to nexts)
        assertEquals(0, prevs)
        assertNoNeighboursComposed("a station has no neighbours")
    }

    // ---- the carousel: portrait and the wide player ---------------------------------------------------------------

    /** Nothing is composed at rest; a drag composes the neighbours in the slots, the strip follows 1:1, the ramp sets the alphas. */
    private fun assertDragShowsTheNeighbourByTheRamp() {
        assertNoNeighboursComposed("at rest")
        val rest = left()
        hold(-30f, 6)
        settle(5)
        val carouselPitchDp = carousel.pitchPx / compose.density.density
        // Both slots are composed; the next one on the swipe side is faded in by the ramp, the other is invisible
        neighbourNodes(NEIGHBOUR_NEXT_TAG).assertCountEquals(1)
        neighbourNodes(NEIGHBOUR_PREVIOUS_TAG).assertCountEquals(1)
        val t = travel()
        assertTrue("the finger went left: $t", t < -0.05f)
        assertEquals(CarouselMath.neighbourAlpha(t), carousel.neighbourAlpha(SwipeDirection.NEXT), 1e-4f)
        assertTrue("the next neighbour is visible", carousel.neighbourAlpha(SwipeDirection.NEXT) > 0.05f)
        assertEquals("the other neighbour is not", 0f, carousel.neighbourAlpha(SwipeDirection.PREVIOUS), 0f)
        assertEquals(CarouselMath.neighbourScale(t), carousel.neighbourScale(SwipeDirection.NEXT), 1e-4f)
        assertEquals(CarouselMath.currentAlpha(t), carousel.coverAlpha, 1e-4f)
        assertEquals(CarouselMath.currentScale(t), carousel.coverScale, 1e-4f)
        // The neighbour sits one pitch (cover + 16 dp) to the right of the cover's own slot, the previous one to the left
        // (the semantics bounds include the layer's translation by the strip's offset and its scale about the centre)
        val d = compose.density.density
        val width = carousel.coverBounds.width
        val next = compose.onNodeWithTag(NEIGHBOUR_NEXT_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val previous = compose.onNodeWithTag(NEIGHBOUR_PREVIOUS_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val shiftNext = (carousel.offsetPx + width * (1f - carousel.neighbourScale(SwipeDirection.NEXT)) / 2f) / d
        val shiftPrevious = (carousel.offsetPx + width * (1f - carousel.neighbourScale(SwipeDirection.PREVIOUS)) / 2f) / d
        assertEquals(rest + carouselPitchDp + shiftNext, next.left.value, 0.6f)
        assertEquals(rest - carouselPitchDp + shiftPrevious, previous.left.value, 0.6f)
        // 1:1: the strip moves exactly as far as the finger does, and the alpha grows with the travel
        val offsetBefore = carousel.offsetPx
        val alphaBefore = carousel.neighbourAlpha(SwipeDirection.NEXT)
        compose.onRoot().performTouchInput { moveBy(Offset(-30f, 0f), delayMillis = 16) }
        settle(3)
        assertEquals("the strip follows the finger 1:1", -30f, carousel.offsetPx - offsetBefore, 0.5f)
        assertTrue(carousel.neighbourAlpha(SwipeDirection.NEXT) > alphaBefore)
        // Short of the threshold, with the finger resting: nothing is called and the strip is gone again
        lift()
        settle()
        assertEquals("a short drag skips nothing", 0 to 0, prevs + swipePrevs to nexts)
        assertNoNeighboursComposed("after a cancelled drag")
        assertEquals(rest, left(), 0.5f)
        assertEquals(1f, carousel.coverAlpha, 0f)
    }

    @Test
    fun portraitDragShowsTheNeighbour() {
        show()
        assertDragShowsTheNeighbourByTheRamp()
    }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun wideDragShowsTheNeighbour() {
        show()
        assertDragShowsTheNeighbourByTheRamp()
    }

    /** A head unit with the plain wide player (not the car layout) gets the neighbours too. */
    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun headUnitWithTheWidePlayerGetsTheNeighbours() {
        show()
        assertDragShowsTheNeighbourByTheRamp()
    }

    @Test
    fun portraitDragRightShowsThePreviousNeighbour() {
        show()
        hold(30f, 6)
        settle(3)
        assertTrue(travel() > 0.05f)
        assertEquals(CarouselMath.neighbourAlpha(travel()), carousel.neighbourAlpha(SwipeDirection.PREVIOUS), 1e-4f)
        assertEquals(0f, carousel.neighbourAlpha(SwipeDirection.NEXT), 0f)
        compose.onRoot().performTouchInput { up() }
        settle()
    }

    /** Past the threshold: the skip is called AT RELEASE, once; the neighbour slides in; with no answer the strip springs back. */
    private fun assertNextIsCalledAtReleaseAndSpringsBack() {
        val rest = left()
        swipeLeft()
        assertEquals("playNext at release, once", 1, nexts)
        assertEquals(0, swipePrevs + prevs)
        assertTrue("committing", carousel.phase is CarouselMath.State.Committing)
        advance(260)
        assertEquals("the neighbour is in the centre slot", -1f, travel(), 0.01f)
        assertEquals("and the old cover has left", 0f, carousel.coverAlpha, 0.02f)
        assertEquals(1f, carousel.neighbourAlpha(SwipeDirection.NEXT), 0.01f)
        // The engine did not answer: after 400 ms the strip springs back
        advance(300)
        settle()
        assertNoNeighboursComposed("after the timeout")
        assertEquals(rest, left(), 0.5f)
        assertEquals("the cover is back", 1f, carousel.coverAlpha, 0f)
        assertEquals("nothing more was called", 1, nexts)
    }

    @Test
    fun portraitCommitCallsNextAtReleaseAndSpringsBackWithoutAnAnswer() {
        show()
        assertNextIsCalledAtReleaseAndSpringsBack()
    }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun wideCommitCallsNextAtReleaseAndSpringsBackWithoutAnAnswer() {
        show()
        assertNextIsCalledAtReleaseAndSpringsBack()
    }

    @Test
    fun swipeRightCallsPlayPreviousTrackNotThePrevButtonsRule() {
        show()
        swipeRight()
        assertEquals("playPreviousTrack at release, once", 1, swipePrevs)
        assertEquals("not the Prev button's call (it restarts after 3 s)", 0, prevs)
        assertEquals(0, nexts)
        settle()
        assertNoNeighboursComposed("after the timeout")
    }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun wideSwipeRightCallsPlayPreviousTrack() {
        show()
        swipeRight()
        assertEquals(1, swipePrevs)
        assertEquals(0, prevs + nexts)
        settle()
        assertNoNeighboursComposed("after the timeout")
    }

    /** The engine answers with the neighbour: the strip is rebased, the new track is the cover, nothing is left of the overlay. */
    @Test
    fun theNeighbourSwipedToBecomesTheCover() {
        engine = Engine.FOLLOWS
        show()
        swipeLeft()
        assertEquals(1, nexts)
        settle()
        assertEquals("the engine moved on", 2, cursor.intValue)
        assertNoNeighboursComposed("after the rebase")
        assertEquals(1f, carousel.coverAlpha, 0f)
        assertEquals(1f, carousel.coverScale, 0f)
        assertEquals(0f, carousel.offsetPx, 0f)
        compose.onAllNodesWithContentDescription(testString(R.string.cd_cover), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun theNeighbourSwipedToBecomesTheCoverOnTheWidePlayer() {
        engine = Engine.FOLLOWS
        show()
        swipeRight()
        settle()
        assertEquals(1, swipePrevs)
        assertEquals(0, cursor.intValue)
        assertNoNeighboursComposed("after the rebase")
        assertEquals(1f, carousel.coverAlpha, 0f)
    }

    /** Dragged as far as the finger goes (the strip is a whole slot out) and answered at once: nothing of the strip is left, the cover is where it was. */
    private fun assertAFullSlotDragEndsAtRest() {
        engine = Engine.FOLLOWS
        show()
        val before = left()
        swipe(-150f, 30)
        settle()
        assertEquals(1, nexts)
        assertEquals(2, cursor.intValue)
        assertNoNeighboursComposed("after the long drag")
        assertEquals("the strip's offset is gone", 0f, carousel.offsetPx, 0f)
        assertEquals(1f, carousel.coverAlpha, 0f)
        assertEquals("the cover is back in its place", before, left(), 0.5f)
    }

    @Test
    fun portraitFullSlotDragEndsAtRest() = assertAFullSlotDragEndsAtRest()

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun wideFullSlotDragEndsAtRest() = assertAFullSlotDragEndsAtRest()

    /** The engine goes somewhere else (a jump, not the neighbour): the strip is gone at once and today's slide plays. */
    @Test
    fun aJumpInsteadOfTheNeighbourFallsBackToTheNormalSlide() {
        engine = Engine.JUMPS
        show()
        swipeLeft()
        settle()
        assertEquals(4, cursor.intValue)
        assertNoNeighboursComposed("after the fall back")
        assertEquals(1f, carousel.coverAlpha, 0f)
        assertEquals(0f, carousel.offsetPx, 0f)
        assertEquals(0f, carousel.leave, 0f)
    }

    /** Two swipes in a row, the second while the first is still moving: both are skips, and the strip always ends at rest. */
    @Test
    fun aRapidDoubleSwipeSkipsTwiceAndEndsAtRest() {
        engine = Engine.FOLLOWS
        show()
        swipeLeft()
        advance(60)
        swipeLeft()
        settle()
        assertEquals("two playNext calls, none lost", 2, nexts)
        assertEquals("the engine followed both", 3, cursor.intValue)
        assertNoNeighboursComposed("after the double swipe")
        assertEquals(1f, carousel.coverAlpha, 0f)
        assertEquals(0f, carousel.offsetPx, 0f)
    }

    /** The same with an engine that does not answer: the calls are not lost, and the strip still returns. */
    @Test
    fun aRapidDoubleSwipeWithoutAnAnswerEndsAtRest() {
        show()
        swipeLeft()
        advance(60)
        swipeLeft()
        settle()
        assertEquals(2, nexts)
        assertNoNeighboursComposed("after the double swipe")
        assertEquals(1f, carousel.coverAlpha, 0f)
    }

    // ---- the ends of the queue (Q7) ---------------------------------------------------------------------------------

    /** The first track, swipe right: no neighbour composed, the cover follows with resistance, the restart is called, the cover returns. */
    @Test
    fun firstTrackRightSwipeCallsPlayPreviousTrackAndTheCoverSpringsBack() {
        show(at = 0)
        val rest = left()
        hold(30f, 6)
        settle(3)
        neighbourNodes(NEIGHBOUR_PREVIOUS_TAG).assertCountEquals(0)
        assertEquals("no neighbour: nothing fades in", 0f, carousel.neighbourAlpha(SwipeDirection.PREVIOUS), 0f)
        assertEquals("and the cover is not faded", 1f, carousel.coverAlpha, 0f)
        val drag = carousel.offsetPx
        assertTrue("the cover follows with resistance: $drag px", drag > 20f)
        lift()
        settle()
        assertEquals(0 to 0, swipePrevs to nexts)
        // Past the threshold (a long drag): the restart is called, the cover is back at rest
        swipe(30f, 20)
        assertEquals("a swipe right on the first track is playPreviousTrack (the restart)", 1, swipePrevs)
        settle()
        assertNoNeighboursComposed("after the restart")
        assertEquals(rest, left(), 0.5f)
        assertEquals(0, nexts + prevs)
    }

    /** The last track, repeat OFF, swipe left: no neighbour, nothing is called, the cover returns. */
    @Test
    fun lastTrackLeftSwipeWithRepeatOffCallsNothing() {
        show(at = tracks.lastIndex)
        val rest = left()
        hold(-30f, 6)
        settle(3)
        neighbourNodes(NEIGHBOUR_NEXT_TAG).assertCountEquals(0)
        assertEquals(0f, carousel.neighbourAlpha(SwipeDirection.NEXT), 0f)
        compose.onRoot().performTouchInput { up() }
        settle()
        swipe(-30f, 20)
        settle()
        assertEquals("nothing to play: nothing is called", 0, nexts + swipePrevs + prevs)
        assertNoNeighboursComposed("after the swipe")
        assertEquals(rest, left(), 0.5f)
    }

    /** Repeat ALL on the last track: the first track is the next neighbour, and a swipe left calls playNext (it wraps). */
    @Test
    fun lastTrackWithRepeatAllShowsTheFirstTrackAsTheNeighbour() {
        show(at = tracks.lastIndex, repeat = RepeatMode.ALL)
        hold(-30f, 6)
        settle(3)
        neighbourNodes(NEIGHBOUR_NEXT_TAG).assertCountEquals(1)
        assertTrue(carousel.neighbourAlpha(SwipeDirection.NEXT) > 0.05f)
        assertEquals((carousel.shown.next as CoverSlot.Entry).track, tracks[0])
        compose.onRoot().performTouchInput { moveBy(Offset(-400f, 0f), delayMillis = 16); up() }
        assertEquals(1, nexts)
    }

    /** A wave at the end of its fetched list: the next slot is the loading placeholder; the skip is still called. */
    @Test
    fun waveEndShowsTheLoadingPlaceholderAndStillCallsNext() {
        show(at = tracks.lastIndex, kind = QueueKind.WAVE)
        hold(-30f, 6)
        settle(3)
        neighbourNodes(NEIGHBOUR_NEXT_TAG).assertCountEquals(1)
        assertEquals(CoverSlot.Loading, carousel.shown.next)
        assertTrue("the placeholder fades in by the ramp", carousel.neighbourAlpha(SwipeDirection.NEXT) > 0.05f)
        compose.onRoot().performTouchInput { moveBy(Offset(-400f, 0f), delayMillis = 16); up() }
        assertEquals("the skip is called as the Next button does", 1, nexts)
        // The wave does not answer in 400 ms: the strip springs back
        advance(300)
        settle()
        assertNoNeighboursComposed("after the timeout")
    }

    // ---- coexistence --------------------------------------------------------------------------------------------------

    /** Likes by gestures (double tap / hold on the cover): a swipe still swipes and neither likes nor dislikes. */
    @Test
    fun theSwipeCoexistsWithTheLikeGestures() {
        show(likeGestures = true)
        swipeLeft()
        assertEquals(1, nexts)
        assertEquals("a swipe is no long press", 0, dislikes)
        settle()
        assertNoNeighboursComposed("after the swipe")
    }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun theWideSwipeCoexistsWithTheLikeGestures() {
        show(likeGestures = true)
        swipeLeft()
        assertEquals(1, nexts)
        assertEquals(0, dislikes)
        settle()
        assertNoNeighboursComposed("after the swipe")
    }

    /**
     * The neighbour is drawn over the knobs, and has no pointer handling at all: a second finger taps Play while the first one
     * holds the drag, and the knob gets the tap.
     */
    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun theNeighbourOverTheKnobsTakesNoTouches() {
        show()
        val coverCentre = restCentre
        val play = compose.onNodeWithContentDescription(testString(R.string.cd_play_pause), useUnmergedTree = true).getUnclippedBoundsInRoot()
        val playCentre = with(compose.density) { Offset((play.left + play.width / 2).toPx(), (play.top + play.height / 2).toPx()) }
        compose.onRoot().performTouchInput {
            down(0, coverCentre)
            repeat(8) { moveBy(0, Offset(-60f, 0f), delayMillis = 16) }
        }
        settle(3)
        val nextBounds = compose.onNodeWithTag(NEIGHBOUR_NEXT_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("the strip is out and the next slot lies over the controls", carousel.neighbourAlpha(SwipeDirection.NEXT) > 0.3f)
        compose.onRoot().performTouchInput {
            down(1, playCentre)
            up(1)
        }
        settle(3)
        assertEquals("the knob got its tap through the overlay (the neighbour's slot: $nextBounds)", 1, plays)
        assertTrue("and the drag goes on", carousel.phase is CarouselMath.State.Dragging)
        compose.onRoot().performTouchInput { up(0) }
        settle()
        assertEquals("the lift past the threshold is the swipe's own skip, once", 1, nexts)
        assertNoNeighboursComposed("after the lift")
    }

    /** The same in portrait: Play under the neighbour on its way in. */
    @Test
    fun theNeighbourInPortraitTakesNoTouchesEither() {
        show()
        val coverCentre = restCentre
        val play = compose.onNodeWithContentDescription(testString(R.string.cd_play_pause), useUnmergedTree = true).getUnclippedBoundsInRoot()
        val playCentre = with(compose.density) { Offset((play.left + play.width / 2).toPx(), (play.top + play.height / 2).toPx()) }
        compose.onRoot().performTouchInput {
            down(0, coverCentre)
            repeat(8) { moveBy(0, Offset(-60f, 0f), delayMillis = 16) }
            down(1, playCentre)
            up(1)
        }
        settle(3)
        assertEquals(1, plays)
        assertTrue(abs(carousel.offsetPx) > 100f)
        compose.onRoot().performTouchInput { up(0) }
        settle()
    }
}
