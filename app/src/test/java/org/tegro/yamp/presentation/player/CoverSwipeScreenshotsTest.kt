package org.tegro.yamp.presentation.player

import org.tegro.yamp.presentation.testString
import org.tegro.yamp.R
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.SuccessResult
import coil3.request.crossfade
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Cover
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.common.supportsDislikes
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlin.math.abs

/**
 * Mid-drag states of the swipe with neighbour covers (Phase 11-a C, canvas boards `sw-p-drag-next`, `sw-p-drag-prev`, `sw-l-drag-915`,
 * `sw-p-first`, `sw-p-wave-end`; `Design/yamp/swipe.jsx`), through the production `FullScreenPlayer` with its hoisted
 * [CoverCarouselState] held by the same calls the gesture makes (`start`, `dragBy`). The covers are coloured by an image
 * interceptor (the canvas' hues), so that the neighbour can be told from the cover. At rest nothing is drawn: the existing
 * player goldens are untouched.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class CoverSwipeScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    /** The canvas' `COVER_HUES` order of the sample queue: violet, teal, blue, amber, rose, green, rose. */
    private val hues = listOf(
        0xFF7B4FD0.toInt() to 0xFF3A2380.toInt(), 0xFF2FA89A.toInt() to 0xFF135E58.toInt(), 0xFF3F6FC4.toInt() to 0xFF1B2A6B.toInt(),
        0xFFE39A3C.toInt() to 0xFF8A4A12.toInt(), 0xFFD0507A.toInt() to 0xFF7A1F40.toInt(), 0xFF4FB06A.toInt() to 0xFF1F6B3A.toInt(),
        0xFFD0507A.toInt() to 0xFF7A1F40.toInt()
    )

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .coroutineContext(Dispatchers.Unconfined)
                .components {
                    // "hue:<n>" covers are a diagonal gradient of the canvas' hue n; no network, no crossfade
                    add(Interceptor { chain ->
                        val n = chain.request.data.toString().removePrefix("hue:").toIntOrNull() ?: return@Interceptor chain.proceed()
                        val (from, to) = hues[n % hues.size]
                        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                        Canvas(bitmap).drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 256f, 256f, from, to, Shader.TileMode.CLAMP) })
                        SuccessResult(image = bitmap.asImage(), request = chain.request.newBuilder().crossfade(false).build(), dataSource = DataSource.MEMORY)
                    })
                }
                .build()
        )
    }

    private val names = listOf(
        "Speak to Me" to "Pink Floyd", "Child in Time" to "Deep Purple", "Wish You Were Here" to "Pink Floyd",
        "Shine On You Crazy Diamond" to "Pink Floyd", "Дороги" to "Мельница", "Comfortably Numb" to "Pink Floyd", "Звезда по имени Солнце" to "Кино"
    )

    private val tracks = names.mapIndexed { i, (title, artist) ->
        Track(
            ref = TrackRef.yandex("t$i"), title = title, artists = listOf(ArtistBrief(null, artist)), album = AlbumBrief(null, "Album"), durationMs = 312_000L,
            cover = object : Cover {
                override val key = "hue:$i"
                override fun url(sizePx: Int) = "hue:$i"
            },
            explicit = false
        )
    }

    private lateinit var carousel: CoverCarouselState

    private fun neighboursOf(at: Int, kind: QueueKind) = ActiveQueue(
        queue = PlayQueue(id = 1L, name = "q", kind = kind, repeat = RepeatMode.OFF),
        entries = tracks.mapIndexed { i, t -> QueueEntry(entryId = 100L + i, queueId = 1L, position = i, originalPosition = i, ref = t.ref, title = t.title, artist = "A") },
        tracks = tracks,
        cursorIndex = at
    ).coverNeighbours(isRadio = false, skipExplicit = false)

    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))

    private fun show(at: Int, kind: QueueKind = QueueKind.STATIC, controlsOnLeft: Boolean = false) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        carousel = rememberCoverCarouselState()
                        Player(at, kind, controlsOnLeft)
                    }
                }
            }
        }
        settle()
    }

    @Composable
    private fun Player(at: Int, kind: QueueKind, controlsOnLeft: Boolean) = FullScreenPlayer(
        coverNeighbours = neighboursOf(at, kind),
        onSwipePrevious = {},
        carousel = carousel,
        account = null,
        track = tracks[at], canDislike = tracks[at].supportsDislikes, isPlaying = true, isLiked = true, progress = { 106_000L }, queue = tracks,
        onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
        onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
        sourceLabel = testString(R.string.wave_title), caption = testString(R.string.player_queue_position, 12, 48), queueName = "С семьёй", controlsOnLeft = controlsOnLeft
    )

    private fun settle(times: Int = 20) = repeat(times) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** The finger is held at [travel] of the pitch (+ = to the right = previous), as the gesture would have left the strip. */
    private fun holdAt(travel: Float) {
        compose.runOnIdle {
            carousel.start()
            carousel.dragBy(travel * carousel.pitchPx)
        }
        settle(5)
    }

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun snap(name: String) = compose.onRoot().captureRoboImage("src/test/screenshots/$name.png", options)

    /** Board `sw-p-drag-next`, 50 %: the amber neighbour from the right (alpha 0.93, scale 0.99), the blue cover at 0.63 / 0.94. */
    @Test
    fun portraitNextAt50() {
        show(at = 2)
        holdAt(-0.5f)
        assertEquals(0.93f, carousel.neighbourAlpha(SwipeDirection.NEXT), 0.01f)
        assertEquals(0.63f, carousel.coverAlpha, 0.01f)
        snap("cover_swipe_portrait_next50")
    }

    /** Board `sw-p-drag-prev`, 50 %: the teal neighbour from the left. */
    @Test
    fun portraitPreviousAt50() {
        show(at = 2)
        holdAt(0.5f)
        assertEquals(0.93f, carousel.neighbourAlpha(SwipeDirection.PREVIOUS), 0.01f)
        snap("cover_swipe_portrait_prev50")
    }

    /** Board `sw-l-drag-915`, cover on the left (right-hand wheel), the next neighbour enters from the right over the controls. */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun landscape915CoverLeftNextAt50() {
        show(at = 2, controlsOnLeft = false)
        holdAt(-0.5f)
        assertTrue(carousel.neighbourAlpha(SwipeDirection.NEXT) > 0.9f)
        snap("cover_swipe_land915_cover_left_next50")
    }

    /** Board `sw-l-drag-915`, cover on the right (left-hand wheel), the previous neighbour enters from the left over the controls. */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun landscape915CoverRightPreviousAt50() {
        show(at = 2, controlsOnLeft = true)
        holdAt(0.5f)
        assertTrue(carousel.neighbourAlpha(SwipeDirection.PREVIOUS) > 0.9f)
        snap("cover_swipe_land915_cover_right_prev50")
    }

    /** Board `sw-p-first`, 30 %: no previous neighbour, the cover follows with resistance and keeps its look. */
    @Test
    fun firstTrackRightAt30() {
        show(at = 0)
        holdAt(0.3f)
        assertEquals(0f, carousel.neighbourAlpha(SwipeDirection.PREVIOUS), 0f)
        assertEquals(1f, carousel.coverAlpha, 0f)
        assertTrue("resistance: ${carousel.offsetPx}", abs(carousel.offsetPx) < 0.3f * carousel.pitchPx)
        snap("cover_swipe_first_right30")
    }

    /** Board `sw-p-wave-end`, 50 %: the right slot is the loading placeholder. */
    @Test
    fun waveEndPlaceholderAt50() {
        show(at = tracks.lastIndex, kind = QueueKind.WAVE)
        holdAt(-0.5f)
        assertEquals(CoverSlot.Loading, carousel.shown.next)
        snap("cover_swipe_wave_end")
    }
}
