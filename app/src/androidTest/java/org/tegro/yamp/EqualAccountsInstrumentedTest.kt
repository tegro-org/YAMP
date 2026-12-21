package org.tegro.yamp

import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridge
import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.data.queue.RoomQueueStore
import org.tegro.yamp.di.DefaultDispatchers
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.account.JellyfinAccountRow
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.hifi.PanelSide
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.queues.QueueRowState
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest
import org.tegro.yamp.presentation.queues.QueueSwitcherSheet
import org.tegro.yamp.presentation.queues.QueueSwitcherUiState
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** No device accounts, live server or persisted queues: both users can see the very same reference. */
@RunWith(AndroidJUnit4::class)
class EqualAccountsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val a = AccountId.jellyfin("home", "alex")
    private val b = AccountId.jellyfin("home", "sam")
    private val tags = listOf(AccountTag(a.value, "Alex", "A", Color.Blue), AccountTag(b.value, "Sam", "S", Color.Red))
    private val song = Track(TrackRef.of("jellyfin@home", "song"), "Song", emptyList(), null, null, null, false)

    @Test
    fun secondSectionPlaysAsItsOwnUserAndOneTapShowsBothAccounts() {
        val activity = compose.activity
        val actions = testSettingsActions()
        val entries = accountEntries(emptyList(), tags.map { JellyfinAccountRow(it, "Jellyfin") }, tags.map { it.key }, null)
        val accounts = org.tegro.yamp.presentation.account.AccountManagementUi(
            entries, actions.accounts.quality, { _, _ -> }, {}, {}, {}, {}, {}, null
        )
        val played = mutableListOf<AccountId>()
        compose.setContent {
            YandexMusicTheme {
                LibraryScreen(
                    sections = tags.map { AccountLibrary(AccountId(it.key), it.name, "Jellyfin") },
                    accountTags = tags, onOpenPage = {}, onRecentTrackClick = { _, _, _ -> },
                    onPlayFavourites = { account, _ -> played += account },
                    onDownloadAllClick = {}, onCancelDownload = {}, settingsActions = actions.copy(accounts = accounts)
                )
            }
        }
        compose.onAllNodesWithText(activity.getString(R.string.library_listen))[1].performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(b), played) }
        compose.onNodeWithContentDescription(activity.getString(R.string.library_settings)).performClick()
        compose.onNodeWithText(activity.getString(R.string.settings_accounts)).performClick()
        compose.onNodeWithText(activity.getString(R.string.add_account_title)).assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_group_queues_by_account)).assertExists()
        compose.onNodeWithText(activity.getString(R.string.settings_logout_all_yandex)).assertDoesNotExist()
    }

    @Test
    fun jellyfinPickerDoesNotOfferTheOtherUsersActiveQueue() {
        val rows = tags.mapIndexed { i, tag ->
            QueueRowState(i + 1L, "YAMP-test-${tag.name}", QueueKind.STATIC, null, null, null, 0f, null, 0, i == 0, account = tag.key)
        }
        val state = QueueSwitcherUiState(rows, 1, QueueSwitcherRequest.AddTo(listOf(song), song.title, b.value), tags)
        var selected: String? = null
        compose.setContent {
            YandexMusicTheme {
                QueueSwitcherSheet(state, car = false, side = PanelSide.LEFT, onDismiss = {},
                    onSelect = { selected = it.account }, onLongPress = null, onNew = {})
            }
        }
        compose.onNodeWithText(rows.first().name).assertDoesNotExist()
        compose.onNodeWithText(rows.last().name).performClick()
        compose.runOnIdle { assertEquals(b.value, selected) }
    }

    @Test
    fun roomKeepsBothCursorsAndRejectsASameServerEditAfterSwitch() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(compose.activity, CacheDatabase::class.java).build()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val store = RoomQueueStore(db)
            fun manager() = QueueManager(store, QueueTrackBridge(db.dao(), Json), scope, DefaultDispatchers)
            val queues = manager()
            queues.load()
            val first = checkNotNull(queues.playList(a, listOf(song), 0, "LIBRARY", "YAMP-test-A", null, false) { true })
            val second = checkNotNull(queues.playList(b, listOf(song, song), 1, "LIBRARY", "YAMP-test-B", 4100L, false) { true })
            assertFalse(queues.add(second.queue.id, listOf(song), a, activeOnly = true, next = true) { true })
            assertFalse(queues.add(first.queue.id, listOf(song), a, activeOnly = true, next = false) { true })
            val restored = manager().also { it.load() }
            assertEquals(b.value, restored.active.value?.queue?.account)
            assertEquals(1, restored.active.value?.cursorIndex)
            assertEquals(2, restored.active.value?.size)
            assertEquals(4100L, restored.queue(first.queue.id)?.positionMs)
            assertEquals(1, store.entries(first.queue.id).size)
        } finally {
            scope.cancel()
            db.close()
        }
    }
}
