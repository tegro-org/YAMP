package org.tegro.yamp

import org.tegro.yamp.presentation.common.supportsDislikes
import org.tegro.yamp.data.provider.yandex.toTrack
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performTouchInput
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.presentation.player.FullScreenPlayer
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The full-screen player on a real renderer: the timeline seeks, the time follows the position, the
 * "Далее" plate opens the queue sheet, a track can be removed from it, and Back closes the sheet before
 * the player. Screenshots land in /data/local/tmp for a look at the real rendering.
 */
@RunWith(AndroidJUnit4::class)
class FullPlayerInstrumentedTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun track(id: String, title: String, artist: String) =
        TrackDetailsDto(id = JsonPrimitive(id), title = title, artists = listOf(ArtistDto(name = artist)), durationMs = 215_000)

    private val queue = listOf(track("1", "Первая песня", "Группа"), track("2", "Вторая песня", "Кино"), track("3", "Третья песня", "Сплин"))

    /** A real screen capture (the shell may write to /data/local/tmp, the app may not). */
    private fun save(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("screencap -p /data/local/tmp/$name.png")
            .use { fd -> java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() } }
    }

    @Test
    fun timelineQueueAndBack() {
        val position = mutableLongStateOf(82_000L)
        var sought = -1L
        var removed: String? = null
        var collapsed = 0
        compose.setContent {
            YandexMusicTheme {
                FullScreenPlayer(
                    coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
                    account = null,
                    track = queue[0].toTrack(), canDislike = queue[0].toTrack().supportsDislikes, isPlaying = false, isLiked = true, progress = { position.longValue }, queue = queue.map { it.toTrack() },
                    onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {},
                    onSeekTo = { sought = it }, onTrackSelect = {}, onRemoveFromQueue = { removed = it },
                    onCollapse = { collapsed++ }, onCloseAndClear = {}, onDislikeClick = {}, sourceLabel = androidx.compose.ui.res.stringResource(R.string.wave_title)
                )
            }
        }

        // Elapsed and remaining time, and they follow the position
        compose.onNodeWithText("1:22").assertExists()
        compose.onNodeWithText("−2:13").assertExists()
        position.longValue = 125_000L
        compose.waitForIdle()
        compose.onNodeWithText("2:05").assertExists()
        compose.onNodeWithText("−1:30").assertExists()
        save("full_player_real")

        // The timeline is adjustable for accessibility services and seeks the player
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.car_timeline)).performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        assertEquals(107_500L, sought)

        // "Далее" shows the next track and opens the queue
        compose.onNodeWithText(compose.activity.getString(R.string.full_player_up_next)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(compose.activity.getString(R.string.player_queue_title)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.wave_title) + " · " + compose.activity.resources.getQuantityString(R.plurals.queue_tracks, 3, 3)).assertExists()
        save("player_queue_real")

        // Only the tracks after the current one can be removed
        val removeButtons = compose.onAllNodesWithContentDescription(compose.activity.getString(R.string.cd_remove_from_queue)).fetchSemanticsNodes()
        assertEquals(2, removeButtons.size)
        compose.onAllNodesWithContentDescription(compose.activity.getString(R.string.cd_remove_from_queue))[0].performClick()
        assertEquals("2", removed)

        // Back closes the sheet first, the player stays open
        Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText(compose.activity.getString(R.string.player_queue_title)).assertDoesNotExist()
        assertEquals(0, collapsed)
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(1, collapsed)
    }

    /** Pulled down far enough the player closes; a short pull springs back. Queue rows move by TalkBack actions. */
    @Test
    fun pullDownClosesAndQueueRowsMove() {
        var collapsed = 0
        var moved: Pair<String, String>? = null
        compose.setContent {
            YandexMusicTheme {
                FullScreenPlayer(
                    coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
                    account = null,
                    track = queue[0].toTrack(), canDislike = queue[0].toTrack().supportsDislikes, isPlaying = false, isLiked = false, progress = { 0L }, queue = queue.map { it.toTrack() },
                    onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {},
                    onSeekTo = {}, onTrackSelect = {}, onRemoveFromQueue = {},
                    onCollapse = { collapsed++ }, onCloseAndClear = {}, onDislikeClick = {},
                    onMoveInQueue = { id, target -> moved = id to target }
                )
            }
        }
        // A short pull on the header area: nothing happens
        compose.onNodeWithText(compose.activity.getString(R.string.full_player_now_playing)).performTouchInput { swipeDown(startY = centerY, endY = centerY + 60f, durationMillis = 400) }
        compose.waitForIdle()
        assertEquals(0, collapsed)
        // A long pull closes it
        compose.onNodeWithText(compose.activity.getString(R.string.full_player_now_playing)).performTouchInput { swipeDown(startY = centerY, endY = centerY + 1400f, durationMillis = 500) }
        compose.waitForIdle()
        assertEquals(1, collapsed)

        // The queue: "Вторая песня" goes one down, below "Третья песня"
        compose.onNodeWithText(compose.activity.getString(R.string.full_player_up_next)).performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasCustomAction(compose.activity.getString(R.string.action_move_down)))[0].performCustomAction(compose.activity.getString(R.string.action_move_down))
        assertEquals("2" to "3", moved)
    }

    private fun hasCustomAction(label: String) = androidx.compose.ui.test.SemanticsMatcher("has action $label") { node ->
        val key = androidx.compose.ui.semantics.SemanticsActions.CustomActions
        key in node.config && node.config[key].any { it.label == label }
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.performCustomAction(label: String) {
        val action = fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.CustomActions].first { it.label == label }
        compose.runOnUiThread { action.action() }
    }
}
