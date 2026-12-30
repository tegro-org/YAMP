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
import androidx.test.platform.app.InstrumentationRegistry
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.rememberSettingsWindow
import org.tegro.yamp.presentation.main.components.TrackContextMenu
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A window opened from another one closes back to it: the Accounts page stays behind a row's menu,
 * the playlist picker steps back to the track's actions, "new playlist" steps back to the picker.
 */
@RunWith(AndroidJUnit4::class)
class StepBackNavigationInstrumentedTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val track = TrackDetailsDto(id = JsonPrimitive("1"), title = "Первая песня", artists = listOf(ArtistDto(name = "Группа")), durationMs = 215_000)

    @Test
    fun theAccountsPageStaysOpenBehindItsRowMenu() {
        val account = UserAccount(uid = "1", login = "test", displayName = "Тестовый Аккаунт", token = "t")
        compose.setContent {
            YandexMusicTheme {
                LibraryScreen(
                    tracks = listOf(track.toTrack()), isLoading = false,
                    onTrackClick = {}, onPlayAccount = { _, _ -> },
                    onDownloadAllClick = {}, onCancelDownload = {},
                    settingsWindow = rememberSettingsWindow(),
                    accounts = accountsUi(accountEntries(listOf(account), emptyList(), emptyList()))
                )
            }
        }
        val menu = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.cd_account_menu)
        val remove = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.account_remove)
        val add = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.add_account_title)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.library_settings)).performClick()
        compose.waitForIdle()
        // The entry on the settings' root opens the accounts page: one level
        compose.onNodeWithText("Тестовый Аккаунт").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(menu).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(remove).assertExists()

        Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText(remove).assertDoesNotExist()
        compose.onNodeWithText(add).assertExists()

        // Back steps out of the page to the root list, then closes the settings
        Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText(add).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.settings_section_playback)).assertExists()
    }

    @Test
    fun trackMenuStepsBackFromThePickerAndFromNewPlaylist() {
        var dismissed = 0
        compose.setContent {
            YandexMusicTheme {
                TrackContextMenu(
                    accountTag = null,
                    track = track.toTrack(), inPlaylist = null,
                    playlists = listOf(UserPlaylistDto(kind = JsonPrimitive(1003), title = "В дорогу", trackCount = 4, revision = 1)).mapNotNull { it.toPlaylist() },
                    isLiked = false, startWithPlaylists = false, canLike = true,
                    onDismiss = { dismissed++ }, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                    onCreatePlaylist = {}, onRemoveFromPlaylist = {}
                )
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.track_menu_add_to_playlist)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("В дорогу").assertExists()

        // "New playlist" → Cancel: back to the picker
        compose.onNodeWithText(compose.activity.getString(R.string.playlist_new)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(compose.activity.getString(R.string.action_cancel)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("В дорогу").assertExists()
        assertEquals(0, dismissed)

        // Back from the picker: the track's actions again, the menu stays
        Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText("В дорогу").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.track_menu_add_to_playlist)).assertExists()
        assertEquals(0, dismissed)

        // Back from the actions closes the menu
        Espresso.pressBack()
        compose.waitUntil(3_000) { dismissed == 1 }
    }
}
