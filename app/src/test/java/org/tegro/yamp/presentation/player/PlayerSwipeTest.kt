package org.tegro.yamp.presentation.player

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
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
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.common.LocalPlusBlock
import org.tegro.yamp.presentation.common.PlusBlock
import org.tegro.yamp.presentation.common.supportsDislikes
import org.tegro.yamp.presentation.hifi.LocalHiFiLite
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * The swipes work wherever the finger is (D122, docs/player-swipes.md): sideways skips, up opens the queue, down closes the player.
 * The queue sheet and the seek bar keep their own gestures; buttons and the cover's taps still work. All through the production
 * `FullScreenPlayer`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class PlayerSwipeTest {

    @get:Rule
    val compose = createComposeRule()

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).build())
    }

    private fun track(i: Int, title: String, durationMs: Long = 312_000) =
        TrackDetailsDto(id = JsonPrimitive("$i"), title = title, artists = listOf(ArtistDto(name = "Pink Floyd")), durationMs = durationMs)
            .toTrack()

    private val tracks = listOf("Wish You Were Here", "Shine On", "Dogs", "Pigs", "Sheep").mapIndexed { i, t -> track(i + 1, t) }

    private val station = Track(
        ref = TrackRef.of("radio", "fm1"), title = "FM One", artists = emptyList(), album = null, durationMs = null, cover = null, explicit = false
    )

    private var prevs = 0
    private var swipePrevs = 0
    private var nexts = 0
    private var plays = 0
    private var likes = 0
    private var dislikes = 0
    private var seeks = 0
    private var closes = 0
    private lateinit var carousel: CoverCarouselState

    private fun skips() = listOf(prevs, swipePrevs, nexts)

    private fun show(
        car: Boolean = false,
        lite: Boolean = false,
        playing: Track = tracks[1],
        queueOpen: Boolean = false,
        likeGestures: Boolean = false,
        plusBlock: PlusBlock? = null
    ) {
        val neighbours = if (playing.ref == station.ref) CoverNeighbours.NONE else ActiveQueue(
            queue = PlayQueue(id = 1L, name = "q", kind = QueueKind.STATIC),
            entries = tracks.mapIndexed { i, t ->
                QueueEntry(entryId = 100L + i, queueId = 1L, position = i, originalPosition = i, ref = t.ref, title = t.title, artist = "A")
            },
            tracks = tracks,
            cursorIndex = 1
        ).coverNeighbours(isRadio = false, skipExplicit = false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalHiFiLite provides lite, LocalPlusBlock provides plusBlock) {
                    carousel = rememberCoverCarouselState()
                    FullScreenPlayer(
                        coverNeighbours = neighbours, onSwipePrevious = { swipePrevs++ }, carousel = carousel, account = null,
                        track = playing, canDislike = playing.supportsDislikes, isPlaying = false, isLiked = false, progress = { 82_000L },
                        queue = tracks, onPlayPauseClick = { plays++ }, onToggleLike = { likes++ }, onNextClick = { nexts++ },
                        onPrevClick = { prevs++ }, onSeekTo = { seeks++ }, onTrackSelect = {}, onRemoveFromQueue = {},
                        onCollapse = { closes++ }, onCloseAndClear = {}, onDislikeClick = { dislikes++ }, carLayout = car,
                        likeGestures = likeGestures, initialQueueOpen = queueOpen
                    )
                }
            }
        }
        settle()
    }

    private fun settle(times: Int = 20) = repeat(times) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private val density get() = compose.density.density
    private fun rootWidth() = compose.onRoot().getUnclippedBoundsInRoot().width.value * density
    private fun rootHeight() = compose.onRoot().getUnclippedBoundsInRoot().height.value * density
    private fun sheetHeight(landscape: Boolean = false) = rootHeight() * (if (landscape) QueueSheetHeight.FULL else QueueSheetHeight.PART)

    private fun sheetShown() = compose.onAllNodesWithContentDescription("Закрыть", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** The cover's picture: portrait says "Обложка", the wide one carries the title. */
    private fun coverBounds(playing: Track = tracks[1]) = run {
        val portrait = compose.onAllNodesWithContentDescription("Обложка", useUnmergedTree = true)
        val node = if (portrait.fetchSemanticsNodes().isNotEmpty()) portrait[0]
        else compose.onAllNodesWithContentDescription(playing.title, useUnmergedTree = true)[0]
        node.getUnclippedBoundsInRoot()
    }

    private fun onCover() = coverBounds().let { Offset((it.left + it.width / 2).value * density, (it.top + it.height / 2).value * density) }

    /** Just outside the cover's right edge, at its middle: no widget of the cover's. */
    private fun besideCover() = coverBounds().let { Offset(it.right.value * density + 10f, (it.top + it.height / 2).value * density) }

    private fun centreOf(description: String) = compose.onNodeWithContentDescription(description, useUnmergedTree = true)
        .getUnclippedBoundsInRoot().let { Offset((it.left + it.width / 2).value * density, (it.top + it.height / 2).value * density) }

    /** A slow drag by [by] from [from]; the finger rests before it lifts, so nothing is a fling. */
    private fun drag(from: Offset, by: Offset) {
        compose.onRoot().performTouchInput {
            down(from)
            repeat(20) { moveBy(by / 20f, delayMillis = 16) }
            advanceEventTime(200)
            up()
        }
        settle()
    }

    private fun sideways(from: Offset, dx: Float) = drag(from, Offset(dx, 0f))

    // ---- left / right beside the cover ------------------------------------------------------------------------------

    /** Beside the cover the strip follows the finger as on the cover, needs the same travel, and one swipe is one skip. */
    private fun assertCarouselSwipeAnywhere(from: () -> Offset) {
        show()
        val at = from()
        compose.onRoot().performTouchInput {
            down(at)
            repeat(5) { moveBy(Offset(-24f, 0f), delayMillis = 16) }
        }
        settle(3)
        assertEquals("the strip is out", true, carousel.phase is CarouselMath.State.Dragging)
        assertEquals("and follows the finger", true, carousel.offsetPx < -60f)
        val pitch = carousel.pitchPx
        compose.onRoot().performTouchInput { cancel() }
        settle()

        sideways(at, -0.3f * pitch)
        assertEquals("short of the commit travel: nothing", listOf(0, 0, 0), skips())
        sideways(at, -0.5f * pitch)
        assertEquals("past it, to the left: one next", listOf(0, 0, 1), skips())
        sideways(at, 0.5f * pitch)
        assertEquals("to the right: the previous track, not the Prev button's call", listOf(0, 1, 1), skips())
    }

    @Test
    fun portraitSwipeBesideTheCover() = assertCarouselSwipeAnywhere { besideCover() }

    @Test
    @Config(qualifiers = "w891dp-h387dp-land-420dpi")
    fun phoneLandscapeSwipeBesideTheCover() = assertCarouselSwipeAnywhere { besideCover() }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun wideSwipeBesideTheCover() = assertCarouselSwipeAnywhere { besideCover() }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun carLayoutSwipeBesideTheCover() {
        assertCarouselSwipeAnywhereInTheCar()
    }

    private fun assertCarouselSwipeAnywhereInTheCar() {
        show(car = true)
        val at = besideCover()
        sideways(at, -400f)
        assertEquals("one next, never two", listOf(0, 0, 1), skips())
        sideways(at, 400f)
        assertEquals(listOf(0, 1, 1), skips())
    }

    @Test
    fun aSwipeFromAButtonSkipsAndDoesNotClickIt() {
        show()
        sideways(centreOf("Воспроизведение или пауза"), -500f)
        assertEquals(listOf(0, 0, 1), skips())
        assertEquals(0, plays)
    }

    @Test
    fun theButtonsStillWork() {
        show()
        compose.onRoot().performTouchInput { click(centreOf("Воспроизведение или пауза")) }
        compose.onRoot().performTouchInput { click(centreOf("Предыдущий трек")) }
        compose.onRoot().performTouchInput { click(centreOf("Следующий трек")) }
        settle()
        assertEquals(1, plays)
        assertEquals("the Prev button keeps its own call", listOf(1, 0, 1), skips())
    }

    @Test
    fun theCoversDoubleTapAndHoldStillWork() {
        show(likeGestures = true)
        compose.onRoot().performTouchInput { doubleClick(onCover()) }
        settle()
        assertEquals(1, likes)
        compose.onRoot().performTouchInput { longClick(onCover(), durationMillis = 1000) }
        settle()
        assertEquals(1, dislikes)
        assertEquals(listOf(0, 0, 0), skips())
        sideways(besideCover(), -500f)
        assertEquals("beside the picture, inside the taps' area: still a skip", listOf(0, 0, 1), skips())
    }

    // ---- the plain swipe: lite mode, a station, no Plus -------------------------------------------------------------

    /** Beside the cover the plain swipe needs the cover's own travel; to the right it is the previous track. */
    private fun assertPlainSwipeBesideTheCover(at: Offset) {
        sideways(at, 0.7f * SWIPE_SKIP_PX)
        assertEquals("short of the cover's travel", listOf(0, 0, 0), skips())
        sideways(at, 2f * SWIPE_SKIP_PX)
        assertEquals("right: the previous track", listOf(0, 1, 0), skips())
        sideways(at, -2f * SWIPE_SKIP_PX)
        assertEquals("left: the next one", listOf(0, 1, 1), skips())
        assertEquals("no strip", CarouselMath.State.Idle, carousel.phase)
    }

    /** A drag beside the cover moves it, as a drag on it does (head unit, 2026-12-24: it skipped but nothing moved). */
    private fun assertTheCoverFollowsADragBesideIt() {
        val resting = coverBounds().left.value * density
        val at = besideCover()
        compose.onRoot().performTouchInput {
            down(at)
            repeat(5) { moveBy(Offset(-40f, 0f), delayMillis = 16) }
        }
        settle()
        val moved = coverBounds().left.value * density - resting
        assertEquals("the cover follows the finger (moved $moved px)", true, moved < -100f)
        compose.onRoot().performTouchInput { cancel() }
        settle()
        assertEquals("and comes back", resting, coverBounds().left.value * density, 1f)
        assertEquals("a cancelled drag skips nothing", listOf(0, 0, 0), skips())
    }

    @Test
    fun liteModeTheCoverFollowsADragBesideIt() {
        show(lite = true)
        assertTheCoverFollowsADragBesideIt()
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun liteModeTheCarCoverFollowsADragBesideIt() {
        show(car = true, lite = true)
        assertTheCoverFollowsADragBesideIt()
    }

    @Test
    fun liteModeSwipeBesideTheCover() {
        show(lite = true)
        assertPlainSwipeBesideTheCover(besideCover())
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun liteModeSwipeBesideTheCoverInTheCar() {
        show(car = true, lite = true)
        assertPlainSwipeBesideTheCover(besideCover())
        sideways(onCover(), 300f)
        assertEquals("on the cover: once", listOf(0, 2, 1), skips())
    }

    @Test
    fun aStationSwipeBesideTheCover() {
        show(playing = station)
        assertPlainSwipeBesideTheCover(centreOf("Воспроизведение или пауза") - Offset(0f, 110f * density))
    }

    @Test
    fun thePlusPanelSwipes() {
        show(plusBlock = PlusBlock("Rock", canSwitch = true, onSubscribe = {}, onQueues = {}, onAddSource = {}))
        assertPlainSwipeBesideTheCover(Offset(rootWidth() / 2, rootHeight() * 0.2f))
    }

    // ---- up: the queue ----------------------------------------------------------------------------------------------

    private fun assertOpensFromAQuarter(from: Offset, landscape: Boolean = false) {
        drag(from, Offset(0f, -0.17f * sheetHeight(landscape)))
        assertEquals("short of a quarter: it sinks back", false, sheetShown())
        drag(from, Offset(0f, -0.33f * sheetHeight(landscape)))
        assertEquals("past a quarter: it opens", true, sheetShown())
        assertEquals(listOf(0, 0, 0), skips())
        assertEquals(0, closes)
    }

    @Test
    fun aSlowSwipeUpOnTheCoverOpensTheQueue() {
        show()
        assertOpensFromAQuarter(onCover())
    }

    @Test
    fun aSlowSwipeUpOnTheTitleOpensTheQueue() {
        show()
        val title = compose.onAllNodesWithText(tracks[1].title, useUnmergedTree = true)[0].getUnclippedBoundsInRoot()
        assertOpensFromAQuarter(Offset((title.left + title.width / 2).value * density, (title.top + title.height / 2).value * density))
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun theCarLayoutsCoverOpensTheQueueInLiteMode() {
        show(car = true, lite = true)
        assertOpensFromAQuarter(onCover(), landscape = true)
    }

    private fun flingUpSlanted(from: Offset) {
        compose.onRoot().performTouchInput {
            down(from)
            // The first move is past the slop both ways, mostly up
            repeat(4) { moveBy(Offset(60f, -200f), delayMillis = 16) }
            up()
        }
        settle()
    }

    @Test
    fun aQuickSlantedSwipeUpOnTheCoverOpensTheQueueAndSkipsNothing() {
        show()
        flingUpSlanted(onCover())
        assertEquals(true, sheetShown())
        assertEquals(listOf(0, 0, 0), skips())
        assertEquals(CarouselMath.State.Idle, carousel.phase)
    }

    @Test
    fun aQuickSlantedSwipeUpOnThePlainCoverOpensTheQueueAndSkipsNothing() {
        show(lite = true)
        flingUpSlanted(onCover())
        assertEquals(true, sheetShown())
        assertEquals(listOf(0, 0, 0), skips())
    }

    @Test
    fun aQuickSlantedSwipeUpBesideTheCoverOpensTheQueueAndSkipsNothing() {
        show()
        flingUpSlanted(besideCover())
        assertEquals(true, sheetShown())
        assertEquals(listOf(0, 0, 0), skips())
    }

    @Test
    fun aStationHasNoQueueToSwipeUp() {
        show(playing = station)
        drag(Offset(rootWidth() / 2, rootHeight() * 0.7f), Offset(0f, -0.5f * rootHeight()))
        assertEquals(false, sheetShown())
    }

    @Test
    fun aSwipeDownStillClosesFromAnywhere() {
        show()
        drag(onCover(), Offset(0f, 0.4f * rootHeight()))
        assertEquals(1, closes)
        assertEquals(listOf(0, 0, 0), skips())
    }

    @Test
    fun downThenPartWayUpInOneGestureStillCloses() {
        show()
        compose.onRoot().performTouchInput {
            down(Offset(centerX, height * 0.3f))
            repeat(20) { moveBy(Offset(0f, height * 0.02f), delayMillis = 16) }
            repeat(20) { moveBy(Offset(0f, -height * 0.005f), delayMillis = 16) }
            advanceEventTime(200)
            up()
        }
        settle()
        assertEquals(1, closes)
        assertEquals(false, sheetShown())
    }

    // ---- the queue sheet lies over the player -----------------------------------------------------------------------

    @Test
    fun nothingSkipsFromTheOpenSheetOrItsScrim() {
        show(queueOpen = true)
        val top = rootHeight() - sheetHeight()
        // The sheet's header, then the empty part of its list below the rows
        sideways(Offset(rootWidth() * 0.3f, top + 40f * density), 500f)
        sideways(Offset(rootWidth() * 0.7f, top + 40f * density), -500f)
        sideways(Offset(rootWidth() * 0.3f, rootHeight() - 40f), 500f)
        sideways(Offset(rootWidth() * 0.7f, rootHeight() - 40f), -500f)
        assertEquals(true, sheetShown())
        // The scrim above the sheet
        sideways(Offset(rootWidth() * 0.3f, top / 2), 500f)
        assertEquals(listOf(0, 0, 0), skips())
        assertEquals(CarouselMath.State.Idle, carousel.phase)
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun nothingSkipsBesideTheSheetOnAWideScreen() {
        show(car = true, lite = true, queueOpen = true)
        sideways(Offset(30f, rootHeight() / 2), 500f)
        assertEquals(listOf(0, 0, 0), skips())
    }

    @Test
    fun theOpenSheetStillClosesByTheHalfWayRule() {
        show(queueOpen = true)
        val header = Offset(rootWidth() * 0.3f, rootHeight() - sheetHeight() + 40f * density)
        drag(header, Offset(0f, 0.35f * sheetHeight()))
        assertEquals("above half: stays", true, sheetShown())
        drag(header, Offset(0f, 0.65f * sheetHeight()))
        assertEquals("below half: closes, though above a quarter", false, sheetShown())
        assertEquals(0, closes)
    }

    // ---- the seek bar takes its whole touch -------------------------------------------------------------------------

    private fun assertTheSeekBarKeepsItsTouch(landscape: Boolean, seeked: Int) {
        val bar = centreOf("Позиция в треке")
        sideways(bar, 500f)
        sideways(bar, -500f)
        drag(bar, Offset(0f, -0.5f * sheetHeight(landscape)))
        drag(bar, Offset(300f, -0.5f * sheetHeight(landscape)))
        assertEquals(listOf(0, 0, 0), skips())
        assertEquals(false, sheetShown())
        assertEquals(seeked, seeks)
    }

    @Test
    fun theSeekBarNeitherSkipsNorOpensTheQueue() {
        show()
        assertTheSeekBarKeepsItsTouch(landscape = false, seeked = 4)
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun theCarSeekBarNeitherSkipsNorOpensTheQueue() {
        show(car = true, lite = true)
        assertTheSeekBarKeepsItsTouch(landscape = true, seeked = 4)
    }

    @Test
    fun aSeekBarWithNoDurationKeepsItsTouchToo() {
        show(playing = track(2, "Shine On", durationMs = 0))
        assertTheSeekBarKeepsItsTouch(landscape = false, seeked = 0)
    }
}
