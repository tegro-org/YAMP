package org.tegro.yamp.presentation

import org.tegro.yamp.R
import org.tegro.yamp.presentation.common.supportsDislikes
import org.tegro.yamp.data.provider.yandex.toPlaylist
import org.tegro.yamp.data.provider.yandex.toTrack
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.crossfade
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.tegro.yamp.data.auth.DeviceSignIn
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.player.LinkState
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.domain.model.WaveDiversity
import org.tegro.yamp.domain.model.WaveLanguage
import org.tegro.yamp.domain.model.WaveMood
import org.tegro.yamp.domain.model.WaveTuning
import org.tegro.yamp.presentation.auth.NoWebViewScreen
import org.tegro.yamp.presentation.auth.PhoneSignInScreen
import org.tegro.yamp.presentation.auth.PhoneSignInState
import org.tegro.yamp.presentation.car.LocalCarClock
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.HiFiSnackbar
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.hifi.LocalLinkState
import org.tegro.yamp.presentation.main.HomeScreen
import org.tegro.yamp.presentation.main.components.DockClearance
import org.tegro.yamp.presentation.main.components.DockBottomGap
import org.tegro.yamp.presentation.main.components.DockScrim
import org.tegro.yamp.presentation.main.components.FloatingGlassDock
import org.tegro.yamp.presentation.main.components.TrackContextMenu
import org.tegro.yamp.presentation.main.components.WaveTuneSheet
import org.tegro.yamp.presentation.main.waveShelfOf
import org.tegro.yamp.presentation.player.FullScreenPlayer
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/**
 * 1.12.0 references: the wave's settings and the wave by a track (wave page, player, menu, car), the
 * sign-in by code for devices without WebView — on a small phone, a phone, a phone on its side, head
 * units lying down and a head unit's standing 1440 × 1920 screen. Recorded and checked like [ScreenshotTest].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class Screenshots112Test {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .coroutineContext(Dispatchers.Unconfined)
                .components {
                    add(Interceptor { chain -> chain.withRequest(chain.request.newBuilder().crossfade(false).build()).proceed() })
                }
                .build()
        )
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
    }

    private fun track(id: String, title: String, artist: String = "Исполнитель") =
        TrackDetailsDto(id = JsonPrimitive(id), title = title, artists = listOf(ArtistDto(name = artist)), durationMs = 215_000)

    /** The fixture tracks as screens show them (phase 3 step 12–15). */
    private val shown get() = tracks.map { it.toTrack() }

    private val tracks = listOf(
        track("1", "Первая песня", "Группа"),
        track("2", "Очень длинное название трека, которое не помещается в одну строку", "Исполнитель с длинным именем"),
        track("3", "Третья песня")
    )
    private val shelfTracks = (2..7).map { track("$it", "Песня номер $it", "Кино") }
    private val playlists = listOf(UserPlaylistDto(kind = JsonPrimitive(1003), title = "В дорогу", trackCount = 42, revision = 7)).mapNotNull { it.toPlaylist() }
    private val tuned = WaveTuning(WaveDiversity.DISCOVER, WaveMood.CALM, WaveLanguage.FOREIGN)
    private val seed = track("9", "Звезда по имени Солнце", "Кино")
    private val longSeed = track("10", "Очень длинное название трека, по которому запущена волна", "Кино")
    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        content()
                    }
                }
            }
        }
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun snap(name: String) = compose.onRoot().captureRoboImage("src/test/screenshots/$name.png", options)

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snapScreen(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    // --- The wave page ---

    @Composable
    private fun Wave(tuning: WaveTuning = tuned, seedTrack: TrackDetailsDto? = null, contentBottom: androidx.compose.ui.unit.Dp = 100.dp) {
        HomeScreen(
            waveTrack = shown[0], canDislike = shown[0].supportsDislikes, isPlaying = true, isLoading = false, isLiked = true, progress = { 70_000L },
            shelf = waveShelfOf(true, shelfTracks.map { it.toTrack() }, emptyList()), shimmer = false,
            onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {},
            contentBottom = contentBottom, tuning = tuning, trackWaveSeed = seedTrack?.toTrack()
        )
    }

    @Composable
    private fun Docked(page: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize()) {
            page()
            DockScrim(Modifier.align(Alignment.BottomCenter))
            FloatingGlassDock(
                currentRoute = "home", onNavigate = {},
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = DockBottomGap),
                player = {}
            )
        }
    }

    @Test
    fun waveDefaultTuning() {
        show { Wave(tuning = WaveTuning()) }
        snap("v112_wave_default")
    }

    @Test
    fun waveTuned() {
        show { Wave() }
        snap("v112_wave_tuned")
    }

    @Test
    fun waveByTrackWeakLink() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Wave(seedTrack = longSeed) } }
        snap("v112_wave_by_track_weak")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun waveTunedSmallPhone() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Wave() } }
        snap("v112_small_wave_tuned")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun waveByTrackSmallPhone() {
        show { Wave(seedTrack = longSeed) }
        snap("v112_small_wave_by_track")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitWaveTuned() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Docked { Wave(contentBottom = DockClearance) } } }
        snap("v112_head_wave_tuned")
    }

    @Test
    @Config(qualifiers = OLD_HEAD_UNIT)
    fun oldHeadUnitWaveByTrack() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Docked { Wave(seedTrack = longSeed, contentBottom = DockClearance) } } }
        snap("v112_head_old_wave_by_track")
    }

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun phoneOnItsSideWaveByTrack() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Docked { Wave(seedTrack = longSeed, contentBottom = DockClearance) } } }
        snap("v112_phone_side_wave_by_track")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun headUnitWave() {
        show { Wave() }
        snap("v112_hu_wave")
    }

    // --- "Настроить волну" ---

    @Test
    fun waveTuneSheet() {
        show { WaveTuneSheet(tuned, onChange = {}, onDismiss = {}) }
        snapScreen("v112_wave_tune_sheet")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun waveTuneSheetSmallPhone() {
        show { WaveTuneSheet(tuned, onChange = {}, onDismiss = {}) }
        snapScreen("v112_small_wave_tune_sheet")
    }

    /** A foldable inner screen on its side, Russian: the chips wrap, nothing is cut («Спокойное» in full). */
    @Test
    @Config(qualifiers = "ru-rRU-w829dp-h690dp-land-420dpi")
    fun waveTuneSheetFoldInner() {
        show { WaveTuneSheet(tuned, onChange = {}, onDismiss = {}, onLeft = true) }
        snapScreen("wave_tune_foldable_inner_main")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun waveTuneSheetHeadUnit() {
        show { Docked { Wave(contentBottom = DockClearance) }; WaveTuneSheet(tuned, onChange = {}, onDismiss = {}) }
        snapScreen("v112_head_wave_tune_sheet")
    }

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun waveTuneSheetPhoneOnItsSide() {
        show { WaveTuneSheet(tuned, onChange = {}, onDismiss = {}) }
        snapScreen("v112_phone_side_wave_tune_sheet")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun waveTuneSheetStandingHeadUnit() {
        show { WaveTuneSheet(tuned, onChange = {}, onDismiss = {}) }
        snapScreen("v112_hu_wave_tune_sheet")
    }

    // --- Player, track menu, snackbar ---

    @Composable
    private fun Player() {
        CompositionLocalProvider(org.tegro.yamp.utils.LocalStreamQuality provides testString(R.string.quality_stream, "MP3", 320)) {
            FullScreenPlayer(
                coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
                account = null,
                track = tracks[1].toTrack(), canDislike = tracks[1].toTrack().supportsDislikes, isPlaying = true, isLiked = true, progress = { 82_000L }, queue = tracks.map { it.toTrack() },
                onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
                onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
                sourceLabel = testString(R.string.wave_title), onTrackWave = {}
            )
        }
    }

    @Test
    fun playerWithTrackWave() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Player() } }
        snap("v112_player_track_wave")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun playerWithTrackWaveSmallPhone() {
        show { Player() }
        snap("v112_small_player_track_wave")
    }

    @Test
    @Config(qualifiers = "+land")
    fun playerWithTrackWaveLandscape() {
        show { Player() }
        snap("v112_player_track_wave_land")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun playerWithTrackWaveHeadUnit() {
        show { Player() }
        snap("v112_head_player_track_wave")
    }

    @Test
    fun trackMenuWithTrackWave() {
        show {
            TrackContextMenu(
                accountTag = null,
                canLike = true,
                track = tracks[0].copy(
                    artists = listOf(ArtistDto(id = JsonPrimitive(7), name = "Группа")),
                    albums = listOf(org.tegro.yamp.data.dto.TrackAlbumDto(id = JsonPrimitive(2), title = "Группа крови"))
                ).toTrack(), inPlaylist = playlists[0], playlists = playlists, isLiked = false,
                startWithPlaylists = false, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                onCreatePlaylist = {}, onRemoveFromPlaylist = {}, onOpenArtist = {}, onOpenAlbum = {}, onTrackWave = {}
            )
        }
        snapScreen("v112_track_menu_wave")
    }

    /** D65: on My Wave the menu has both "wave by track" (top) and "Start radio" (next to "Add to queue"). */
    @Test
    fun trackMenuWithStartRadioOnMyWave() {
        show {
            TrackContextMenu(
                accountTag = null,
                canLike = true,
                track = shown[0], inPlaylist = null, playlists = playlists, isLiked = false,
                startWithPlaylists = false, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                onCreatePlaylist = {}, onRemoveFromPlaylist = {}, onTrackWave = {}, waveActive = true, onStartRadio = {}
            )
        }
        snapScreen("track_menu_start_radio_wave")
    }

    /** D65: on any other queue only the "Start radio" row next to "Add to queue" (no top row). */
    @Test
    fun trackMenuWithStartRadioOnAnotherQueue() {
        show {
            TrackContextMenu(
                accountTag = null,
                canLike = true,
                track = shown[0], inPlaylist = null, playlists = playlists, isLiked = false,
                startWithPlaylists = false, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                onCreatePlaylist = {}, onRemoveFromPlaylist = {}, onTrackWave = {}, waveActive = false, onStartRadio = {}
            )
        }
        snapScreen("track_menu_start_radio_queue")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun snackbarWithUndo() {
        show {
            Column(Modifier.fillMaxSize().padding(top = 40.dp)) {
                HiFiSnackbar(testString(R.string.wave_by_track_started, longSeed.title.orEmpty()), actionLabel = testString(R.string.action_undo))
                androidx.compose.foundation.layout.Spacer(Modifier.padding(8.dp))
                HiFiSnackbar(testString(R.string.wave_by_track_started, "Кукушка"), actionLabel = testString(R.string.action_undo))
                androidx.compose.foundation.layout.Spacer(Modifier.padding(8.dp))
                HiFiSnackbar(testString(R.string.wave_tuning_failed))
            }
        }
        snap("v112_snackbar_undo")
    }

    // --- В авто ---

    @Composable
    private fun Car(
        isLandscape: Boolean,
        wheelOnLeft: Boolean = true,
        tuneOpen: Boolean = false,
        seedTrack: TrackDetailsDto? = null,
        clock: Boolean = true,
        tuning: WaveTuning = tuned,
        next: List<TrackDetailsDto> = listOf(tracks[2], tracks[1], tracks[0]),
        loading: Boolean = false,
        source: PlaylistSource = PlaylistSource.VIBE,
        current: TrackDetailsDto = tracks[0]
    ) = CompositionLocalProvider(LocalCarClock provides { FIXED_TIME }, LocalLinkState provides LinkState.WEAK) {
        CarPlayerForTest(
            track = current.toTrack(), queue = (listOf(current) + next).map { it.toTrack() }, upcoming = next.map { it.toTrack() },
            upcomingLoading = loading, steeringWheelOnLeft = wheelOnLeft, waveActive = source == PlaylistSource.VIBE,
            showClock = clock, waveTuning = tuning, trackWaveSeed = seedTrack?.toTrack(), initialTuneOpen = tuneOpen
        )
    }

    @Test
    @Config(qualifiers = "+land")
    fun carWavePills() {
        show { Car(isLandscape = true) }
        snap("v112_car_pills")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carTuneOpenLeftWheel() {
        show { Car(isLandscape = true, tuneOpen = true) }
        snapScreen("v112_car_tune_left")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carTuneOpenRightWheel() {
        show { Car(isLandscape = true, wheelOnLeft = false, tuneOpen = true) }
        snapScreen("v112_car_tune_right")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carByTrackNoClock() {
        show { Car(isLandscape = true, seedTrack = longSeed, clock = false) }
        snap("v112_car_by_track_no_clock")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carByTrackWithClock() {
        show { Car(isLandscape = true, seedTrack = longSeed) }
        snap("v112_car_by_track")
    }

    @Test
    fun carPortraitTuneOpen() {
        show { Car(isLandscape = false, tuneOpen = true) }
        snapScreen("v112_car_portrait_tune")
    }

    @Test
    fun carPortraitPills() {
        show { Car(isLandscape = false, seedTrack = seed) }
        snap("v112_car_portrait_by_track")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitCarTuneOpen() {
        show { Car(isLandscape = true, tuneOpen = true) }
        snapScreen("v112_head_car_tune")
    }

    @Test
    @Config(qualifiers = OLD_HEAD_UNIT)
    fun oldHeadUnitCarPills() {
        show { Car(isLandscape = true, seedTrack = longSeed) }
        snap("v112_head_old_car_by_track")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun headUnitCar() {
        show { Car(isLandscape = false) }
        snap("v112_hu_car")
    }

    /** A standing 768 × 1024 screen (tablet-like head units), with the clock hidden. */
    @Test
    @Config(qualifiers = "w768dp-h1024dp-port-mdpi")
    fun tallHeadUnitCar() {
        show { Car(isLandscape = false, seedTrack = longSeed, clock = false) }
        snap("v112_tall_car_by_track")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun smallPhoneCarTuneOpen() {
        show { Car(isLandscape = false, tuneOpen = true) }
        snapScreen("v112_small_car_tune")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun headUnitStandingCarTuneOpen() {
        show { Car(isLandscape = false, tuneOpen = true) }
        snapScreen("v112_hu_car_tune")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carLandscapeScaledTuneOpen() {
        show {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density * 1.4f, base.fontScale)) {
                Car(isLandscape = true, tuneOpen = true)
            }
        }
        snapScreen("v112_car_scaled_tune")
    }

    // --- 1.12.2: "Далее" as a row of covers ---

    private val radio = tracks[0].copy(id = JsonPrimitive("radio_europa"), title = "Европа Плюс", isRadio = true)

    @Test
    @Config(qualifiers = "+land")
    fun carNextLoading() {
        show { Car(isLandscape = true, next = emptyList(), loading = true) }
        snap("v1122_car_next_loading")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carOneNextFromAPlaylist() {
        show { Car(isLandscape = true, next = listOf(tracks[1]), source = PlaylistSource.LIBRARY) }
        snap("v1122_car_one_next")
    }

    @Test
    @Config(qualifiers = OLD_HEAD_UNIT)
    fun oldHeadUnitCarNext() {
        show { Car(isLandscape = true, wheelOnLeft = false) }
        snap("v1122_head_old_car_next")
    }

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun phoneOnItsSideCarNext() {
        show { Car(isLandscape = true) }
        snap("v1122_phone_side_car_next")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun headUnitCarRadio() {
        show { Car(isLandscape = false, current = radio, next = emptyList(), source = PlaylistSource.RADIO) }
        snap("v1122_hu_car_radio")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun headUnitCarNextLoading() {
        show { Car(isLandscape = false, next = emptyList(), loading = true, clock = false) }
        snap("v1122_hu_car_loading")
    }

    // --- Sign-in by code (no WebView) ---

    private fun waiting() = PhoneSignInState.Waiting(
        DeviceSignIn.Code("dev", "6iyqf7ik", "https://ya.ru/device", 5, 300),
        expiresAt = SystemClock.elapsedRealtime() + 272_000L
    )

    @Test
    fun phoneSignIn() {
        show { PhoneSignInScreen(waiting(), onNewCode = {}) }
        snap("v112_sign_in_code")
    }

    @Test
    fun phoneSignInLargeFont() {
        show {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) { PhoneSignInScreen(waiting(), onNewCode = {}) }
        }
        snap("v112_sign_in_code_large_font")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun phoneSignInSmallPhone() {
        show { PhoneSignInScreen(waiting(), onNewCode = {}) }
        snap("v112_small_sign_in_code")
    }

    @Test
    fun phoneSignInGettingCode() {
        show { PhoneSignInScreen(PhoneSignInState.GettingCode, onNewCode = {}) }
        snap("v112_sign_in_getting_code")
    }

    @Test
    fun phoneSignInExpired() {
        show { PhoneSignInScreen(PhoneSignInState.Expired, onNewCode = {}) }
        snap("v112_sign_in_expired")
    }

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun phoneSignInPhoneOnItsSide() {
        show { PhoneSignInScreen(waiting(), onNewCode = {}) }
        snap("v112_phone_side_sign_in_code")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun phoneSignInHeadUnit() {
        show { PhoneSignInScreen(waiting(), onNewCode = {}) }
        snap("v112_head_sign_in_code")
    }

    @Test
    @Config(qualifiers = OLD_HEAD_UNIT)
    fun phoneSignInOldHeadUnit() {
        show { PhoneSignInScreen(waiting(), onNewCode = {}) }
        snap("v112_head_old_sign_in_code")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun phoneSignInStandingHeadUnit() {
        show { PhoneSignInScreen(waiting(), onNewCode = {}) }
        snap("v112_hu_sign_in_code")
    }

    @Test
    fun noWebView() {
        show { NoWebViewScreen(note = null, onRetry = {}) }
        snap("v112_no_webview")
    }

    @Test
    @Config(qualifiers = SMALL_PHONE)
    fun noWebViewSmallPhoneStillMissing() {
        show { NoWebViewScreen(note = testString(R.string.auth_webview_still_missing), onRetry = {}) }
        snap("v112_small_no_webview")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT_STANDING)
    fun noWebViewHeadUnit() {
        show { NoWebViewScreen(note = null, onRetry = {}) }
        snap("v112_hu_no_webview")
    }

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun noWebViewPhoneOnItsSide() {
        show { NoWebViewScreen(note = testString(R.string.auth_webview_still_missing), onRetry = {}) }
        snap("v112_phone_side_no_webview")
    }

    private companion object {
        const val FIXED_TIME = 1_792_567_800_000L
        const val SMALL_PHONE = "w360dp-h640dp-port-xhdpi"
        const val HEAD_UNIT = "w1280dp-h720dp-land-mdpi"
        const val OLD_HEAD_UNIT = "w1024dp-h600dp-land-mdpi"
        const val PHONE_ON_SIDE = "w800dp-h360dp-land-xhdpi"
        /** A standing head unit: 1440 × 1920, 240 dpi. */
        const val HEAD_UNIT_STANDING = "w960dp-h1280dp-port-hdpi"
    }
}
