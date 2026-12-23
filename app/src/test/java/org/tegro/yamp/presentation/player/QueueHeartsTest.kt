package org.tegro.yamp.presentation.player

import org.tegro.yamp.presentation.common.supportsDislikes
import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.tegro.yamp.R
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.main.components.LocalTrackMarks
import org.tegro.yamp.presentation.main.components.TrackMarkState
import org.tegro.yamp.presentation.main.queueHeartsOf
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 11-a A (canvas `qh-*`): a heart on every row of the player's queue list, through the production composable
 * ([FullScreenPlayer] with its sheet open) and the production construction ([queueHeartsOf]). A heart where the row's account
 * can heart the track (hidden, not disabled, where it cannot or there is no account); filled from the account's liked ids; a
 * tap toggles that account's like once and does not pick the row, remove it or close the sheet.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class QueueHeartsTest {

    @get:Rule
    val compose = createComposeRule()

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).build())
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val anna = AccountId.yandex("1001")
    private val rock = AccountId.yandex("2002")
    private val alex = AccountId.jellyfin("srv1", "u1")

    private fun song(ref: TrackRef, title: String) = Track(ref, title, listOf(ArtistBrief(null, "Pink Floyd")), null, 215_000L, null, explicit = false)
    private fun yandex(n: Int, title: String) = song(TrackRef.yandex("t$n"), title)

    /** Five Yandex tracks: two Previous, the playing one (index 2), two Next. */
    private val queue = listOf(yandex(0, "Speak to Me"), yandex(1, "Breathe"), yandex(2, "Time"), yandex(3, "Money"), yandex(4, "Echoes"))
    private val entries = List(queue.size) { 100L + it }

    private val liked = mutableStateOf<Map<String, Set<String>>>(emptyMap())
    private val toggled = mutableListOf<Pair<Track, AccountId>>()
    private var picked: Long? = null
    private var removed: Long? = null

    /** What the providers say: every account in [heartAccounts] can heart tracks. */
    private class Says(private val heartAccounts: Set<AccountId>) : TrackHearts {
        override fun canHeart(track: Track, account: AccountId) = account in heartAccounts
        override fun canHeartIn(account: AccountId) = account in heartAccounts
        override fun canHeartByRef(track: Track) = false
    }

    private fun settle() = repeat(20) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * The player with its sheet up. The hearts are built as `PlayerHost` builds them: [queueHeartsOf] over the queue's account
     * ([queueAccount], signed in as [signedIn]), the playing entry's ([playing]) and the liked map.
     */
    private fun show(
        list: List<Track> = queue,
        cursor: Int = 2,
        queueAccount: AccountId? = anna,
        signedIn: List<AccountId> = listOf(anna, rock),
        playing: AccountId? = queueAccount,
        says: TrackHearts = Says(setOf(anna, rock, alex)),
        hearts: Boolean = true,
        marks: TrackMarkState? = null
    ) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalTrackHearts provides says, LocalTrackMarks provides marks) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop()
                        val queueHearts = queueHeartsOf(
                            queueAccount = queueAccount?.value, signedIn = signedIn.map { it.value }, playingAccount = playing,
                            liked = { account -> liked.value[account.value].orEmpty() },
                            onToggle = { track, account -> toggled += track to account }
                        )
                        FullScreenPlayer(
                            coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
                            account = playing,
                            track = list[cursor], canDislike = list[cursor].supportsDislikes, isPlaying = true, isLiked = false, progress = { 82_000L }, queue = list,
                            onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
                            onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
                            onRemoveEntry = { removed = it },
                            sourceLabel = "With family", initialQueueOpen = true,
                            queueEntryIds = entries.take(list.size), queueCursorIndex = cursor, onEntrySelect = { picked = it },
                            queueHearts = if (hearts) queueHearts else null
                        )
                    }
                }
            }
        }
        settle()
    }

    private fun like(title: String) = context.getString(R.string.cd_queue_like, title)
    private fun unlike(title: String) = context.getString(R.string.cd_queue_unlike, title)
    private fun heartOf(title: String): SemanticsNodeInteraction =
        compose.onNode(hasContentDescription(like(title)) or hasContentDescription(unlike(title)))

    private fun heartCount(): Int =
        queue.sumOf { compose.onAllNodes(hasContentDescription(like(it.title)) or hasContentDescription(unlike(it.title))).fetchSemanticsNodes().size }

    // --- which rows have a heart

    @Test
    fun everyRowHasAHeartThatNamesItsTrack() {
        show()
        for (title in listOf("Speak to Me", "Breathe", "Time", "Money", "Echoes")) heartOf(title).assertIsDisplayed()
        assertEquals("Previous 2 + Now playing + Next 2", 5, heartCount())
        assertEquals("the player's own heart is another node", 1, compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya)).fetchSemanticsNodes().size)
    }

    @Test
    fun noHeartsWithoutTheHoldersParameter() {
        show(hearts = false)
        assertEquals(0, heartCount())
    }

    @Test
    fun noHeartWhereTheAccountsProviderCannotHeartTracks() {
        show(says = Says(emptySet()))
        assertEquals("hidden, not disabled", 0, heartCount())
    }

    @Test
    fun aRowWithNoAccountHasNoHeart() {
        // The queue has none and nothing plays under one: nothing to write to
        show(queueAccount = null, playing = null)
        assertEquals(0, heartCount())
    }

    @Test
    fun aRadioEntryAndATrackThatDoesNotFitHaveNoHeartWhileTheOthersKeepTheirs() {
        val station = song(TrackRef.of(MediaRef.PROVIDER_RADIO, "radio_7"), "Radio Seven")
        val foreign = song(JellyfinRefs("srv1").track("j1"), "Night Drive")
        show(list = listOf(queue[0], queue[1], queue[2], station, foreign))
        assertEquals(0, compose.onAllNodes(hasContentDescription(like("Radio Seven")) or hasContentDescription(unlike("Radio Seven"))).fetchSemanticsNodes().size)
        assertEquals("a Jellyfin track in a Yandex queue", 0, compose.onAllNodes(hasContentDescription(like("Night Drive"))).fetchSemanticsNodes().size)
        assertEquals(3, heartCount())
    }

    @Test
    fun aJellyfinQueueGetsHeartsForItsOwnServersTracks() {
        val jf = JellyfinRefs("srv1")
        val list = listOf(song(jf.track("a"), "Night Drive"), song(jf.track("b"), "Coastal Road"), song(jf.track("c"), "Lumen"))
        show(list = list, cursor = 1, queueAccount = alex, signedIn = listOf(alex), playing = alex)
        for (t in list) heartOf(t.title).assertIsDisplayed()
    }

    // --- state

    @Test
    fun aRowIsFilledWhenItsAccountLikedItAndOutlineWhenNot() {
        liked.value = mapOf(anna.value to setOf("t1", "t2", "t4"))
        show()
        // Previous "Breathe", Now playing "Time" and Next "Echoes" are liked; the rest are not
        for (title in listOf("Breathe", "Time", "Echoes")) {
            compose.onNode(hasContentDescription(unlike(title))).assertIsOn()
            assertEquals(0, compose.onAllNodes(hasContentDescription(like(title))).fetchSemanticsNodes().size)
        }
        for (title in listOf("Speak to Me", "Money")) compose.onNode(hasContentDescription(like(title))).assertIsOff()
    }

    @Test
    fun theRowsReadTheirAccountsLikesNotAnotherAccountsOfTheSameProvider() {
        liked.value = mapOf(rock.value to setOf("t0", "t1", "t2", "t3", "t4"))
        show()
        assertEquals("Rock liked all five, the queue is Anna's", 0, queue.sumOf { compose.onAllNodes(hasContentDescription(unlike(it.title))).fetchSemanticsNodes().size })
    }

    @Test
    fun aLikeChangeFlipsTheRowWithoutReopeningTheSheet() {
        show()
        compose.onNode(hasContentDescription(like("Money"))).assertIsOff()
        compose.runOnIdle { liked.value = mapOf(anna.value to setOf("t3")) }
        settle()
        compose.onNode(hasContentDescription(unlike("Money"))).assertIsOn()
        compose.onNode(hasContentDescription(like("Echoes"))).assertIsOff()
    }

    @Test
    fun aTrackInTheQueueTwiceShowsTheSameStateOnBothRows() {
        val again = yandex(0, "Speak to Me")
        liked.value = mapOf(anna.value to setOf("t0"))
        show(list = listOf(queue[0], queue[1], queue[2], again, queue[4]))
        val both = compose.onAllNodes(hasContentDescription(unlike("Speak to Me")))
        assertEquals(2, both.fetchSemanticsNodes().size)
        both[0].assertIsOn()
        both[1].assertIsOn()
    }

    // --- the tap

    @Test
    fun aTapOnAPreviousOrNextRowsHeartTogglesTheQueuesAccountOnceAndTouchesNothingElse() {
        show(playing = rock)
        heartOf("Breathe").performClick()
        settle()
        assertEquals(listOf(queue[1] to anna), toggled)
        heartOf("Money").performClick()
        settle()
        assertEquals(listOf(queue[1] to anna, queue[3] to anna), toggled)
        assertNull("not a pick", picked)
        assertNull("not a remove", removed)
        compose.onNode(hasText("With family"), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun theNowPlayingRowsHeartIsTheFullPlayersAccountNotTheQueues() {
        // Anna's queue plays a track under Rock: the row's heart is the player heart's (Rock's), exactly as before
        liked.value = mapOf(rock.value to setOf("t2"))
        show(playing = rock)
        compose.onNode(hasContentDescription(unlike("Time"))).assertIsOn()
        compose.onNode(hasContentDescription(unlike("Time"))).performClick()
        settle()
        assertEquals(listOf(queue[2] to rock), toggled)
    }

    @Test
    fun aTapThatDoesNotChangeTheStateYetKeepsTheRowAsItWasUntilTheModelSaysSo() {
        // No optimistic row-local state: the row follows the liked set, not the tap
        show()
        heartOf("Money").performClick()
        settle()
        assertEquals(1, toggled.size)
        compose.onNode(hasContentDescription(like("Money"))).assertIsOff()
        assertEquals(0, compose.onAllNodes(hasContentDescription(unlike("Money"))).fetchSemanticsNodes().size)
    }

    @Test
    fun theSheetStaysUpAfterATapAndTheRowIsStillThere() {
        show()
        heartOf("Echoes").performClick()
        settle()
        assertTrue(compose.onAllNodes(hasText("With family"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertNotNull(heartOf("Echoes").fetchSemanticsNode())
    }

    @Test
    fun anOfflineGreyedRowKeepsItsHeartAndItStaysClickable() {
        // Offline, nothing downloaded or cached: every row is greyed (dimmed), the hearts too, but a tap still toggles
        liked.value = mapOf(anna.value to setOf("t3"))
        show(marks = TrackMarkState(downloaded = emptySet(), offline = true, cacheTick = 0, inCache = { _, _ -> false }))
        assertEquals(5, heartCount())
        compose.onNode(hasContentDescription(unlike("Money"))).assertIsOn()
        heartOf("Echoes").performClick()
        settle()
        assertEquals(listOf(queue[4] to anna), toggled)
    }

    // --- the construction from the view model's inputs

    private val noLikes: (AccountId) -> Set<String> = { emptySet() }
    private val noToggle: (Track, AccountId) -> Unit = { _, _ -> }

    @Test
    fun theQueuesAccountIsUsedWhenItIsSignedIn() {
        val hearts = queueHeartsOf(anna.value, listOf(anna.value, rock.value), rock, noLikes, noToggle)
        assertEquals(anna, hearts.account)
    }

    @Test
    fun aQueueAccountThatIsNotSignedInFallsBackToThePlayingEntrysAccount() {
        assertEquals(rock, queueHeartsOf(anna.value, listOf(rock.value), rock, noLikes, noToggle).account)
        assertEquals(rock, queueHeartsOf(null, listOf(rock.value), rock, noLikes, noToggle).account)
    }

    @Test
    fun withNoAccountAtAllThereIsNoAccount() {
        assertNull(queueHeartsOf(null, emptyList(), null, noLikes, noToggle).account)
        assertNull(queueHeartsOf(anna.value, emptyList(), null, noLikes, noToggle).account)
    }

    @Test
    fun theConstructionPassesTheLikedReadAndTheToggleThrough() {
        val calls = mutableListOf<Pair<Track, AccountId>>()
        val hearts = queueHeartsOf(
            anna.value, listOf(anna.value), anna,
            liked = { if (it == anna) setOf("t1") else emptySet() },
            onToggle = { t, a -> calls += t to a }
        )
        assertEquals(setOf("t1"), hearts.liked(anna))
        assertEquals(emptySet<String>(), hearts.liked(rock))
        hearts.onToggle(queue[0], anna)
        assertEquals(listOf(queue[0] to anna), calls)
    }
}
