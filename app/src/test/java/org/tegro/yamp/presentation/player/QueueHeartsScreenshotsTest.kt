package org.tegro.yamp.presentation.player

import org.tegro.yamp.presentation.common.supportsDislikes
import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.CarPlayerForTest
import org.tegro.yamp.presentation.account.accountTags
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.main.components.LocalTrackMarks
import org.tegro.yamp.presentation.main.components.TrackMarkState
import org.tegro.yamp.presentation.main.queueHeartsOf
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 11-a A goldens, canvas `qh-open`, `qh-long`, `qh-car`, `qh-two-accounts` (`Design/yamp/queueprev.jsx`): the queue
 * list's hearts on Previous, Now playing and Next rows, as `PlayerHost` builds them ([queueHeartsOf]). Behaviour is in
 * [QueueHeartsTest]; the goldens without hearts (`queue_prev_*`, `player_queue*`, `player_car_queue_open`) stay as they were.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class QueueHeartsScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).build())
    }

    private val anna = AccountId.yandex("1001")

    /** The canvas' sample names (`qpTrack`), by position in the queue. */
    private val names = listOf(
        "Speak to Me" to "Pink Floyd", "Breathe" to "Pink Floyd", "Кукушка" to "Кино", "Ветер" to "Мельница",
        "Time" to "Pink Floyd", "Группа крови" to "Кино", "Us and Them" to "Pink Floyd", "Highway Star" to "Deep Purple",
        "Ночная кобыла" to "Мельница", "Money" to "Pink Floyd", "Child in Time" to "Deep Purple", "Wish You Were Here" to "Pink Floyd",
        "Shine On You Crazy Diamond" to "Pink Floyd", "Дороги" to "Мельница", "Comfortably Numb" to "Pink Floyd",
        "Звезда по имени Солнце" to "Кино", "Smoke on the Water" to "Deep Purple", "Echoes" to "Pink Floyd"
    )

    /** `QhLongTracks` of the canvas: very long titles and "artist · album" lines, for the 360 dp board. */
    private val longNames = mapOf(
        10 to ("Whispers Under the Overpass at Midnight (Extended Radio Mix)" to "Lumen Lane" to "Night Drive Sessions, Vol. 2 (Deluxe Edition)"),
        11 to ("A Very Long Title That Will Not Fit Into This Row At All" to "Hollow Pines" to "The Quiet Coast Collection"),
        12 to ("Letters From a Lighthouse Keeper, Part Two (2011 Remaster)" to "Static Bloom" to "Copper Sky Sessions (Expanded)"),
        13 to ("Paper Lanterns Over the Frozen Harbour at the End of Winter" to "The Quiet Coast" to "Field Notes, Volume Three"),
        14 to ("Morning Tide Comes Back for Everyone Who Waited by the Sea" to "Field Notes" to "Headlights, Exit 14 and Other Stories")
    )

    /** Track [i] of the canvas' 48-track queue; the ids are `t<i>`. */
    private fun at(i: Int, long: Boolean = false): Track {
        val l = if (long) longNames[i] else null
        val (title, artist) = if (l != null) l.first.first to l.first.second else names[i % names.size]
        val album = l?.second ?: "Wish You Were Here"
        return Track(TrackRef.yandex("t$i"), title, listOf(ArtistBrief(null, artist)), AlbumBrief(null, album), 215_000L, null, explicit = false)
    }

    private fun settle() = repeat(20) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /** [noHeart] ids: tracks the account's provider will not heart (the board's row without a heart). */
    private fun hearts(noHeart: Set<String>) = object : TrackHearts {
        override fun canHeart(track: Track, account: AccountId) = track.ref.id !in noHeart
        override fun canHeartIn(account: AccountId) = true
        override fun canHeartByRef(track: Track) = true
    }

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme { Box(Modifier.fillMaxSize()) { HiFiBackdrop(); content() } }
        }
        settle()
    }

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    private fun queueHearts(liked: Set<String>, queueAccount: AccountId = anna) = queueHeartsOf(
        queueAccount = queueAccount.value, signedIn = listOf(queueAccount.value), playingAccount = queueAccount,
        liked = { liked }, onToggle = { _, _ -> }
    )

    @Composable
    private fun Player(
        list: List<Track>, cursor: Int, hearts: QueueHearts,
        queueAccount: org.tegro.yamp.presentation.account.AccountTag? = null
    ) = FullScreenPlayer(
        coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
        account = anna,
        track = list[cursor], canDislike = list[cursor].supportsDislikes, isPlaying = true, isLiked = false, progress = { 82_000L }, queue = list,
        onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
        onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
        sourceLabel = "With family", initialQueueOpen = true, queueAccount = queueAccount,
        queueEntryIds = List(list.size) { 100L + it }, queueCursorIndex = cursor, queueHearts = hearts
    )

    private fun scrollToPreviousHeader(count: Int) {
        compose.onNodeWithText("Previous: $count", useUnmergedTree = true).performClick()
        settle()
    }

    /** Previous 8 · 9 · 10 (9 liked), Now 11 (liked), Next 12 · 13 (no heart) · 14 (downloaded mark): `qh-open`. */
    @Test
    fun phoneOpenWithHearts() {
        // Previous 8 · 9 · 10 are what the board's "up" view shows above Now playing: the queue starts at 8
        val list = (8..19).map { at(it) }
        val noHeart = setOf("t13")
        show {
            CompositionLocalProvider(
                LocalTrackHearts provides hearts(noHeart),
                LocalTrackMarks provides TrackMarkState(downloaded = setOf("t14"), offline = false, cacheTick = 0, inCache = { _, _ -> false })
            ) { Player(list, cursor = 3, hearts = queueHearts(setOf("t9", "t11"))) }
        }
        scrollToPreviousHeader(3)
        snap("queue_hearts_open")
    }

    /** 360 dp wide, very long titles, the downloaded mark on two rows: the tight case, `qh-long`. */
    @Test
    @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun narrowPhoneWithLongTitles() {
        // The canvas' prevFrom = 9: Previous 9 · 10, Now 11, Next 12 .. 19
        val list = (9..19).map { at(it, long = true) }
        show {
            CompositionLocalProvider(
                LocalTrackHearts provides hearts(setOf("t14")),
                LocalTrackMarks provides TrackMarkState(downloaded = setOf("t10", "t12"), offline = false, cacheTick = 0, inCache = { _, _ -> false })
            ) { Player(list, cursor = 2, hearts = queueHearts(setOf("t11"))) }
        }
        scrollToPreviousHeader(2)
        snap("queue_hearts_long_360")
    }

    /** The head unit's panel: heart and ✕ at 44 dp, `qh-car`. */
    @Test
    @Config(qualifiers = "w1760dp-h720dp-land-mdpi")
    fun headUnitPanel() {
        val list = (8..19).map { at(it) }
        show {
            CompositionLocalProvider(
                LocalTrackHearts provides hearts(setOf("t14")),
                LocalTrackMarks provides TrackMarkState(downloaded = setOf("t13"), offline = false, cacheTick = 0, inCache = { _, _ -> false })
            ) {
                CarPlayerForTest(
                    track = list[3], queue = list, initialQueueOpen = true, queueName = "With family", caption = "Queue · 12 of 48",
                    queueHearts = queueHearts(setOf("t9", "t11")), playingAccount = anna
                )
            }
        }
        scrollToPreviousHeader(3)
        snap("queue_hearts_car")
    }

    /** Two accounts: the queue's account (Anna) in the header; the hearts are hers, `qh-two-accounts`. */
    @Test
    fun twoAccounts() {
        val tags = accountTags(
            listOf(
                UserAccount(uid = "1001", login = "anna", displayName = "Anna", token = "t"),
                UserAccount(uid = "2002", login = "rock", displayName = "Rock", token = "t")
            )
        )
        val list = (8..19).map { at(it) }
        show {
            CompositionLocalProvider(
                LocalTrackHearts provides hearts(emptySet()),
                LocalTrackMarks provides TrackMarkState(downloaded = setOf("t12"), offline = false, cacheTick = 0, inCache = { _, _ -> false })
            ) { Player(list, cursor = 3, hearts = queueHearts(setOf("t11", "t13")), queueAccount = tags[0]) }
        }
        scrollToPreviousHeader(3)
        snap("queue_hearts_two_accounts")
    }
}
