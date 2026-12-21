package org.tegro.yamp.presentation.queues

import android.app.Application
import android.os.Looper
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.hifi.PanelSide
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** The switcher opens at the current queue when it is below the fold (user, 2026-12-08). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class QueueSwitcherScrollTest {

    @get:Rule
    val compose = createComposeRule()

    private fun settle() = repeat(20) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun show(state: QueueSwitcherUiState) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                QueueSwitcherSheet(
                    newAccount = null,
                    state = state, car = false, side = PanelSide.RIGHT,
                    onDismiss = {}, onSelect = {}, onLongPress = {}, onNew = {}
                )
            }
        }
        settle()
    }

    private fun queue(id: Long, name: String, active: Boolean = false, account: String? = null) = QueueRowState(
        id = id, name = name, kind = QueueKind.STATIC, trackTitle = "Track", artist = "Artist", coverUrl = null,
        progress = 0f, position = 1, total = 10, isActive = active, account = account
    )

    @Test
    fun opensAtTheCurrentQueue() {
        val queues = (1..20).map { queue(it.toLong(), "Queue $it", active = it == 18) }
        show(QueueSwitcherUiState(queues, activeId = 18L, mode = QueueSwitcherRequest.Switch()))
        compose.onNodeWithText("Queue 18").assertIsDisplayed()
    }

    @Test
    fun opensAtTheCurrentQueueInAGroupedList() {
        val anna = AccountTag("anna", "Anna", "A", Color(0xFF3F6FC4))
        val rock = AccountTag("rock", "Rock", "R", Color(0xFFC44F3F))
        val queues = (1..6).map { queue(100L + it, "Anna $it", account = anna.key) } +
            (1..6).map { queue(200L + it, "Rock $it", active = it == 6, account = rock.key) }
        show(
            QueueSwitcherUiState(
                queues, activeId = 206L, mode = QueueSwitcherRequest.Switch(), accounts = listOf(anna, rock)
            )
        )
        compose.onNodeWithText("Rock 6").assertIsDisplayed()
    }
}
