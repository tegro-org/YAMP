package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import org.junit.Assert.assertEquals
import org.tegro.yamp.presentation.player.PLAYER_COVER_TAG
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.R
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.player.FullScreenPlayer
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import org.tegro.yamp.ui.theme.YandexMusicTheme
import java.util.TimeZone

/**
 * 5b step 7, canvas `p5-player-heart`, `p5-player-heart-local`, `p5-player-heart-head`: the player's heart is decided by the track's
 * own account, not by "Yandex". Revised by Phase 11-a (2026-12-23, D119): a Jellyfin or This device track has the heart on the right
 * and, as for a Yandex track, «Не нравится» on the left (for them it removes the playing entry from the queue); only a track whose
 * account offers it (`TrackReactions.dislikeOffered`, passed here as `canDislike`) has it. The slots are asserted on the semantics tree,
 * the three screens recorded.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class PlayerHeartScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).build())
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
    }

    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))

    /** What the app's `ProviderTrackHearts` answers when every provider can favourite tracks (the Yandex rule is not consulted). */
    private val everyProviderHearts = object : TrackHearts {
        override fun canHeart(track: Track, account: AccountId) = true
        override fun canHeartIn(account: AccountId) = true
        override fun canHeartByRef(track: Track) = true
    }

    /** A Jellyfin server older than the favourites API, a provider without favourites: nobody can heart. */
    private val nobodyHearts = object : TrackHearts {
        override fun canHeart(track: Track, account: AccountId) = false
        override fun canHeartIn(account: AccountId) = false
        override fun canHeartByRef(track: Track) = false
    }

    private fun show(hearts: TrackHearts = everyProviderHearts, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint, LocalTrackHearts provides hearts) {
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

    private fun track(ref: TrackRef, title: String, artist: String) =
        Track(ref, title, listOf(ArtistBrief(null, artist)), null, 312_000L, null, explicit = false)

    private val jellyfin = JellyfinRefs("srv1")
    private val jellyfinQueue = listOf(
        track(jellyfin.track("j1"), "Night Drive", "Lumen Lane"),
        track(jellyfin.track("j2"), "Shine On You Crazy Diamond", "Pink Floyd"),
        track(jellyfin.track("j3"), "Comfortably Numb", "Pink Floyd")
    )
    private val deviceQueue = listOf(
        track(TrackRef.of("local", "primary/Music/coastal-road.mp3"), "Coastal Road", "Lumen Lane"),
        track(TrackRef.of("local", "primary/Music/shine-on.mp3"), "Shine On You Crazy Diamond", "Pink Floyd"),
        track(TrackRef.of("local", "primary/Music/numb.mp3"), "Comfortably Numb", "Pink Floyd")
    )
    private val yandexQueue = listOf(
        track(TrackRef.yandex("1"), "Wish You Were Here", "Pink Floyd"),
        track(TrackRef.yandex("2"), "Shine On You Crazy Diamond", "Pink Floyd"),
        track(TrackRef.yandex("3"), "Comfortably Numb", "Pink Floyd")
    )

    @Composable
    private fun Phone(
        queue: List<Track>, liked: Boolean, canDislike: Boolean, likeGestures: Boolean = false, moreOpen: Boolean = false,
        onDislikeGesture: () -> Unit = {}, startRadio: Boolean = false
    ) = FullScreenPlayer(
        coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
        account = null,
        track = queue[0], isPlaying = true, isLiked = liked, progress = { 82_000L }, queue = queue,
        onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
        onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
        sourceLabel = "", likeGestures = likeGestures, caption = "Queue · 12 of 48", queueName = "With family",
        initialMoreOpen = moreOpen, canDislike = canDislike, onDislikeGesture = onDislikeGesture,
        onTrackWave = if (startRadio) ({}) else null, waveActive = !startRadio
    )

    private fun hearts() = compose.onAllNodesWithContentDescription(string(R.string.cd_nravitsya))
    private fun dislikes() = compose.onAllNodesWithContentDescription(string(R.string.cd_ne_nravitsya))
    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)

    // region slots (semantics)

    @Test
    fun aJellyfinTrackHasTheHeartAndTheSameDislikeAsYandex() {
        show { Phone(jellyfinQueue, liked = true, canDislike = true) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    fun theMenuOfAJellyfinTrackHasNoStartRadioWhileAYandexTracksHasIt() {
        // The wave is Yandex's (D54 / D65): the dislike reaching Jellyfin does not give it "Start radio"
        show { Phone(jellyfinQueue, liked = false, canDislike = true, moreOpen = true, startRadio = true) }
        compose.onAllNodesWithText(string(R.string.radio_start)).assertCountEquals(0)
    }

    @Test
    fun theMenuOfAYandexTrackOffersStartRadio() {
        show { Phone(yandexQueue, liked = false, canDislike = true, moreOpen = true, startRadio = true) }
        compose.onAllNodesWithText(string(R.string.radio_start)).assertCountEquals(1)
    }

    @Test
    fun aThisDeviceTrackHasTheHeartAndTheSameDislikeAsYandex() {
        show { Phone(deviceQueue, liked = false, canDislike = true) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    fun aYandexTrackKeepsBoth() {
        show { Phone(yandexQueue, liked = false, canDislike = true) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    fun aTrackWhoseAccountCannotFavouriteHasNoHeartButStillTheDislike() {
        // An old Jellyfin server: no favourites for tracks; the removal from the queue is not a favourite
        show(nobodyHearts) { Phone(jellyfinQueue, liked = false, canDislike = true) }
        hearts().assertCountEquals(0)
        dislikes().assertCountEquals(1)
    }

    @Test
    fun aTrackWhoseAccountOffersNeitherHasNeither() {
        // A stranded queue (its account was removed): the heart and the dislike are both gone
        show(nobodyHearts) { Phone(jellyfinQueue, liked = false, canDislike = false) }
        hearts().assertCountEquals(0)
        dislikes().assertCountEquals(0)
    }

    @Test
    fun theYandexHeartDoesNotDependOnTheRegistry() {
        // The pre-5b rule kept for the working path: a Yandex track has its heart and its dislike whatever the hearts say
        show(nobodyHearts) { Phone(yandexQueue, liked = false, canDislike = true) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun theWidePlayerFollowsTheSameRule() {
        show { Phone(jellyfinQueue, liked = true, canDislike = true) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "w1760dp-h720dp-land-mdpi")
    fun theHeadUnitPlayerFollowsTheSameRule() {
        show { CarPlayerForTest(jellyfinQueue[0], jellyfinQueue, canDislike = true) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "w1760dp-h720dp-land-mdpi")
    fun theHeadUnitPlayerKeepsBothForAYandexTrack() {
        show { CarPlayerForTest(yandexQueue[0], yandexQueue) }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    @Test
    fun withLikesByGesturesTheMenuOffersTheHeartAndTheDislikeToAJellyfinTrackToo() {
        show { Phone(jellyfinQueue, liked = false, canDislike = true, likeGestures = true, moreOpen = true) }
        compose.onAllNodesWithText(string(R.string.track_menu_like)).assertCountEquals(1)
        compose.onAllNodesWithText(string(R.string.cd_ne_nravitsya)).assertCountEquals(1)
    }

    @Test
    fun withLikesByGesturesAHoldOnTheCoverRemovesTheEntryEvenWithoutAHeart() {
        // An old server: no heart, so no double tap; the hold on the cover is the removal (the gesture is not built from the heart alone)
        var held = 0
        show(nobodyHearts) { Phone(jellyfinQueue, liked = false, canDislike = true, likeGestures = true, onDislikeGesture = { held++ }) }
        compose.onNodeWithTag(PLAYER_COVER_TAG).performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(1, held)
    }

    @Test
    fun homeShowsTheSameSlotsAsThePlayer() {
        show {
            org.tegro.yamp.presentation.main.HomeScreen(
                waveTrack = jellyfinQueue[0], isPlaying = true, isLoading = false, isLiked = true, progress = { 70_000L },
                shelf = org.tegro.yamp.presentation.main.waveShelfOf(false, jellyfinQueue.drop(1), emptyList()), shimmer = false,
                onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {}, canDislike = true
            )
        }
        hearts().assertCountEquals(1)
        dislikes().assertCountEquals(1)
    }

    // endregion

    // region goldens (canvas boards, see the Step 7 section of kb/changes/favourites-5b.md)

    @Test
    fun phoneJellyfinFavourite() {
        show { Phone(jellyfinQueue, liked = true, canDislike = true) }
        snap("player_heart_jellyfin_phone")
    }

    @Test
    fun phoneThisDeviceNotFavourite() {
        show { Phone(deviceQueue, liked = false, canDislike = true) }
        snap("player_heart_local_phone")
    }

    @Test
    @Config(qualifiers = "w1760dp-h720dp-land-mdpi")
    fun headUnitJellyfinFavourite() {
        show { CarPlayerForTest(jellyfinQueue[0], jellyfinQueue, caption = "Queue · 12 of 48", queueName = "With family", waveActive = false, canDislike = true) }
        snap("player_heart_jellyfin_head")
    }

    // endregion
}
