package org.tegro.yamp.presentation

import android.app.Application
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.data.provider.Sourced
import org.tegro.yamp.presentation.main.SearchScreen
import org.tegro.yamp.R
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.test.core.app.ApplicationProvider
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.player.StartAnswer
import org.tegro.yamp.data.player.StartChoice
import org.tegro.yamp.data.player.StartList
import org.tegro.yamp.data.player.StartOption
import org.tegro.yamp.data.player.StartQuestion
import org.tegro.yamp.data.player.StartRequest
import org.tegro.yamp.data.player.StartTarget
import org.tegro.yamp.data.player.StartWhy
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.StartQuestionSheet
import org.tegro.yamp.ui.theme.YandexMusicTheme
import org.tegro.yamp.utils.LocalAppWindowSize

/**
 * docs/ask-before-playing.md (D125), canvas section 27: the sheet on a phone and on the 1760×720 px head unit at 150 %, both
 * variants, six queues, two accounts, English and Russian.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class StartSheetScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF2C4FA8), Color(0xFF16254F))
    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private val anna = AccountId.yandex("1001")
    private val rock = AccountId.yandex("1002")
    private val tags = listOf(
        AccountTag(anna.value, "Anna", "A", Color(0xFF5B86DD)), AccountTag(rock.value, "Rock", "R", Color(0xFFD8694F))
    )

    private fun track(id: String, title: String) = Track(
        TrackRef.yandex(id), title, listOf(ArtistBrief(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9"), "Lumen Lane")),
        AlbumBrief(MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5"), "Night Drive"), durationMs = 215_000, cover = null, explicit = false
    )

    private val album = (1..9).map { track("$it", "Track $it") }
    private val song = track("1", "Copper Sky")

    private val songRequest = StartRequest.song(anna, album + song, song, PlaylistSource.SEARCH)
    private val listRequest = StartRequest.list(listOf(StartList(anna, album)), false, PlaylistSource.SEARCH, "Night Drive")

    private val queues = listOf("With family" to 48, "Solo drive" to 112, "Evening" to 23, "Road trip" to 64, "Workout" to 61, "For the kids" to 29)
        .mapIndexed { i, (name, size) -> StartTarget(i + 1L, name, size) }

    private fun question(request: StartRequest, answer: StartAnswer) =
        StartQuestion(request, listOf(StartOption(anna, request.addedFrom(request.lists.first()).size, answer)), anna)

    private fun here(request: StartRequest) = question(request, StartAnswer.Here(queues.first()))

    private fun elsewhere(request: StartRequest, count: Int) =
        question(request, StartAnswer.Elsewhere(queues.take(count), StartWhy.WAVE))

    private fun accounts(plain: Boolean): StartQuestion {
        val request = StartRequest.list(listOf(StartList(anna, album.take(4)), StartList(rock, album.take(4))), false, PlaylistSource.SEARCH, null)
        val answer = if (plain) StartAnswer.Play else StartAnswer.Here(queues.first())
        return StartQuestion(request, listOf(StartOption(anna, 4, answer), StartOption(rock, 4, answer)), anna)
    }

    private val chosen = mutableListOf<Pair<AccountId, StartChoice>>()
    private val switched = mutableListOf<AccountId>()
    private var cancelled = 0

    private fun show(scale: Float, windowPx: IntSize, question: StartQuestion) = draw(scale, windowPx) { Sheet(question) }

    private fun draw(scale: Float, windowPx: IntSize, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density * scale, base.fontScale),
                LocalAppWindowSize provides windowPx
            ) {
                YandexMusicTheme {
                    CompositionLocalProvider(LocalArtworkTint provides tint) {
                        Box(Modifier.fillMaxSize()) {
                            HiFiBackdrop(tint = tint)
                            content()
                        }
                    }
                }
            }
        }
        settle()
    }

    private fun settle() {
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Composable
    private fun Sheet(question: StartQuestion) = StartQuestionSheet(
        question, tags, onAccount = { switched += it }, onChoose = { a, c -> chosen += a to c }, onCancel = { cancelled++ }
    )

    private fun phone(question: StartQuestion) = show(1f, IntSize.Zero, question)
    private fun head(question: StartQuestion) = show(1.5f, IntSize(1760, 720), question)

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    @Test fun phoneSong() { phone(here(songRequest)); snap("start_song_phone") }
    @Test fun phonePlay() { phone(here(listRequest)); snap("start_play_phone") }
    @Test fun phoneElsewhere() { phone(elsewhere(listRequest, 2)); snap("start_other_phone") }
    @Test fun phoneSixQueues() { phone(elsewhere(listRequest, 6)); snap("start_other_six_phone") }
    @Test fun phoneAccounts() { phone(accounts(plain = false)); snap("start_accounts_phone") }
    @Test fun phoneAccountsOnly() { phone(accounts(plain = true)); snap("start_accounts_only_phone") }

    @Test @Config(qualifiers = HEAD_UNIT) fun headSong() { head(here(songRequest)); snap("start_song_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headPlay() { head(here(listRequest)); snap("start_play_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headElsewhere() { head(elsewhere(listRequest, 2)); snap("start_other_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headElsewhereSong() { head(elsewhere(songRequest, 2)); snap("start_other_song_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headSixQueues() { head(elsewhere(listRequest, 6)); snap("start_other_six_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headAccounts() { head(accounts(plain = false)); snap("start_accounts_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headAccountsOnly() { head(accounts(plain = true)); snap("start_accounts_only_head150") }

    @Test @Config(qualifiers = "+ru-rRU") fun phoneSongRu() { phone(here(songRequest)); snap("start_song_phone_ru") }
    @Test @Config(qualifiers = "ru-rRU-$HEAD_UNIT") fun headPlayRu() { head(here(listRequest)); snap("start_play_head150_ru") }
    @Test @Config(qualifiers = "ru-rRU-$HEAD_UNIT") fun headSixQueuesRu() { head(elsewhere(listRequest, 6)); snap("start_other_six_head150_ru") }
    @Test @Config(qualifiers = "+ru-rRU") fun phoneElsewhereRu() { phone(elsewhere(songRequest, 2)); snap("start_other_song_phone_ru") }

    /** Six queues at 150 %: the rows scroll, New queue and Cancel stay on screen and answer. */
    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun newQueueAndCancelStayInPlaceUnderSixQueues() {
        head(elsewhere(listRequest, 6))
        compose.onNodeWithText("New queue").performClick()
        compose.onNodeWithText("Cancel").performClick()
        settle()
        assertEquals(listOf(anna to StartChoice.NewQueue), chosen.toList())
        assertEquals(1, cancelled)
    }

    @Test
    fun theRowsAnswerForTheChosenAccount() {
        phone(accounts(plain = false))
        compose.onNodeWithText("Replace “With family”").performClick()
        compose.onNodeWithText("Rock").performClick()
        settle()
        assertEquals(listOf(anna to StartChoice.Replace), chosen.toList())
        assertEquals(listOf(rock), switched.toList())
    }

    @Test
    fun withNoQueueQuestionATapOnAnAccountPlaysItsResults() {
        phone(accounts(plain = true))
        compose.onNodeWithText("Rock").performClick()
        settle()
        assertEquals(listOf<Pair<AccountId, StartChoice>>(rock to StartChoice.Play), chosen.toList())
    }

    // region The new Play / Shuffle of the search's songs and of the two charts (§3a)

    private val played = mutableListOf<List<StartList>>()
    private val charted = mutableListOf<Pair<List<String>, String>>()

    private val found = listOf(
        Sourced(track("11", "Copper Sky"), anna), Sourced(track("12", "Copper Lines"), rock), Sourced(track("13", "Copper Coast"), anna)
    ) + (14..20).map { Sourced(track("$it", "Copper $it"), anna) }

    @Composable
    private fun Search(query: String) = SearchScreen(
        query = query, onQueryChange = {}, results = if (query.isEmpty()) emptyList() else found,
        weeklyHits = album, trendTracks = album.reversed(), isSearching = false, currentTrackId = null, isPlaying = false,
        onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> },
        onChartPlay = { chart, shuffle, name -> charted += chart.map { it.id } to "$name $shuffle" },
        onPlayResults = { lists, _ -> played += lists }, onToggleLike = { _, _ -> },
        onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap()
    )

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)

    @Test
    fun theSongsPlayTakesEveryLoadedResultByAccountInTheOrderShown() {
        draw(1f, IntSize.Zero) { Search("copper") }
        // The first such button is the best result's knob, the last the section's
        compose.onAllNodesWithContentDescription(string(R.string.cd_slushat)).onLast().performClick()
        val lists = played.single()
        assertEquals(listOf(anna, rock), lists.map { it.account })
        // All of them, not only the six «All» shows
        assertEquals(listOf("11", "13") + (14..20).map { "$it" }, lists[0].tracks.map { it.id })
        assertEquals(listOf("12"), lists[1].tracks.map { it.id })
    }

    @Test
    fun eachChartHasItsOwnPlayAndShuffle() {
        draw(1.5f, IntSize(1760, 720)) { Search("") }
        compose.onAllNodesWithContentDescription(string(R.string.cd_peremeshat)).onFirst().performClick()
        assertEquals(listOf(album.map { it.id } to "${string(R.string.search_hity_nedeli)} true"), charted.toList())
    }

    @Test @Config(qualifiers = HEAD_UNIT) fun headCharts() { draw(1.5f, IntSize(1760, 720)) { Search("") }; snap("start_charts_head150") }
    @Test @Config(qualifiers = HEAD_UNIT) fun headResults() { draw(1.5f, IntSize(1760, 720)) { Search("copper") }; snap("start_results_head150") }
    @Test fun phoneCharts() { draw(1f, IntSize.Zero) { Search("") }; snap("start_charts_phone") }

    // endregion

    private companion object {
        const val HEAD_UNIT = "w1760dp-h720dp-land-mdpi"
    }
}
