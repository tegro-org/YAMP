package org.tegro.yamp

import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.data.provider.yandex.toPlaylist
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.account.AccountManagementUi
import org.tegro.yamp.presentation.account.AccountQualityUi
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsActions
import org.tegro.yamp.presentation.main.components.TrackContextMenu
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A window opened from another one closes back to it: Settings stay open behind the account editor,
 * the playlist picker steps back to the track's actions, "new playlist" steps back to the picker.
 */
@RunWith(AndroidJUnit4::class)
class StepBackNavigationInstrumentedTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Первая песня", artists = listOf(ArtistDto(name = "Группа")), durationMs = 215_000)

    @Test
    fun oneTapOpensManagementAndBackReturnsToSettings() {
        val name = "Тестовый Аккаунт"
        val activity = compose.activity
        val wide = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        compose.setContent {
            YandexMusicTheme {
                LibraryScreen(
                    sections = emptyList(), accountTags = emptyList(), onOpenPage = {},
                    onRecentTrackClick = { _, _, _ -> }, onPlayFavourites = { _, _ -> },
                    onDownloadAllClick = {}, onCancelDownload = {},
                    settingsActions = testSettingsActions(name)
                )
            }
        }
        compose.onNodeWithContentDescription(activity.getString(R.string.library_settings)).performClick()
        compose.onNodeWithText(name).performClick()
        compose.onNodeWithText(activity.getString(R.string.add_account_title)).assertExists()
        compose.onNodeWithContentDescription(activity.getString(R.string.cd_account_menu)).performClick()
        compose.onNodeWithText(activity.getString(R.string.settings_remove_account)).assertExists()

        Espresso.pressBack()
        compose.onNodeWithText(activity.getString(R.string.add_account_title)).assertExists()

        Espresso.pressBack()
        compose.onNodeWithText(activity.getString(R.string.add_account_title)).assertDoesNotExist()
        if (!wide) compose.onNodeWithText(activity.getString(R.string.settings_section_playback)).assertExists()
    }

    @Test
    fun trackMenuStepsBackFromThePickerAndFromNewPlaylist() {
        var dismissed = 0
        compose.setContent {
            YandexMusicTheme {
                TrackContextMenu(
                    track = track.toTrack(), inPlaylist = null,
                    playlists = listOf(UserPlaylistDto(kind = JsonPrimitive(1003), title = "В дорогу", trackCount = 4, revision = 1)).mapNotNull { it.toPlaylist() },
                    isLiked = false, startWithPlaylists = false,
                    onDismiss = { dismissed++ }, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                    onCreatePlaylist = {}, onRemoveFromPlaylist = {}
                )
            }
        }
        compose.onNodeWithText("Добавить в плейлист").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("В дорогу").assertExists()

        // "New playlist" → Cancel: back to the picker
        compose.onNodeWithText("Новый плейлист").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Отмена").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("В дорогу").assertExists()
        assertEquals(0, dismissed)

        // Back from the picker: the track's actions again, the menu stays
        Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText("В дорогу").assertDoesNotExist()
        compose.onNodeWithText("Добавить в плейлист").assertExists()
        assertEquals(0, dismissed)

        // Back from the actions closes the menu
        Espresso.pressBack()
        compose.waitUntil(3_000) { dismissed == 1 }
    }
}

internal fun testSettingsActions(name: String = "Тестовый Аккаунт"): SettingsActions {
    val account = UserAccount("1", displayName = name, token = "t", hasPlus = true)
    return SettingsActions(
        accounts = AccountManagementUi(
            entries = accountEntries(listOf(account), emptyList(), listOf(AccountId.yandex(account.uid).value), null),
            quality = AccountQualityUi(emptyMap(), false, false, { _, _, _ -> }, {}),
            onMove = { _, _ -> }, onRemoveAccount = {}, onLogoutAllYandex = {},
            onOpenLocal = {}, onAddAccount = {}, onGroupQueuesChange = {}, debug = null
        ),
        onRetryDownload = { _, _ -> }
    )
}
