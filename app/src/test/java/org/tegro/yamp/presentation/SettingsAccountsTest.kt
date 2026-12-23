package org.tegro.yamp.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.local.LocalOverview
import org.tegro.yamp.data.provider.local.LocalVolume
import org.tegro.yamp.data.provider.local.SourceState
import org.tegro.yamp.data.provider.local.SourceStatus
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.account.AccountQualityUi
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.account.JellyfinAccountRow
import org.tegro.yamp.presentation.account.LocalAccountRow
import org.tegro.yamp.presentation.main.LibraryScreen as LibraryRoot
import org.tegro.yamp.presentation.main.components.SettingsActions
import org.tegro.yamp.presentation.sources.SourcesActions
import org.tegro.yamp.presentation.sources.SourcesDialog
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** Exercise the real Library → Settings route, not an independently presented account list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class SettingsAccountsTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val device = LocalAccountRow("This device", "3 sources · 15 tracks", null)
    private val alex = JellyfinAccountRow(
        AccountTag(AccountId.jellyfin("home", "alex").value, "Alex", "A", Color.Blue), "Jellyfin · Home"
    )
    private val anna = UserAccount("11", login = "anna", displayName = "Anna", token = "t")
    private val rock = UserAccount("12", login = "rock", displayName = "Rock", token = "t")

    private fun openSettings(actions: () -> SettingsActions) {
        compose.setContent {
            YandexMusicTheme {
                LibraryRoot(
                    sections = emptyList(), accountTags = emptyList(), onOpenPage = {},
                    onPlayFavourites = { _, _ -> }, onRecentTrackClick = { _, _, _ -> },
                    onDownloadAllClick = {}, onCancelDownload = {}, settingsActions = actions()
                )
            }
        }
        compose.onNodeWithContentDescription(app.getString(R.string.library_settings)).performClick()
    }

    private fun text(id: Int) = compose.onNodeWithText(app.getString(id))

    @Test
    fun mixedDirectoryOpensInOneTapAndActionsUseTheSavedOrder() {
        val moves = mutableListOf<Pair<String, Int>>()
        val grouping = mutableListOf<Boolean>()
        openSettings {
            testSettingsActions(
                accounts = emptyList(), jellyfinAccounts = listOf(alex), local = device,
                order = listOf(alex.tag.key, AccountId.local().value),
                onMove = { key, index -> moves += key to index },
                onGroupQueuesChange = { grouping += it }
            )
        }
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.settings_accounts_count, 2, 2)).assertExists()
        compose.onNodeWithText(alex.tag.name).assertDoesNotExist()
        text(R.string.settings_accounts).performClick()
        text(R.string.add_account_title).assertExists()
        text(R.string.settings_logout_all_yandex).assertDoesNotExist()
        text(R.string.settings_group_queues_by_account).performClick()
        compose.onAllNodes(hasContentDescription(app.getString(R.string.cd_account_menu)))[0].performClick()
        text(R.string.account_move_down).performClick()
        compose.runOnIdle {
            assertEquals(listOf(false), grouping)
            assertEquals(listOf(alex.tag.key to 1), moves)
        }
    }

    @Test
    fun editorBindsAutoDownloadToTheTappedUserOnTheSameServer() {
        val sam = JellyfinAccountRow(
            AccountTag(AccountId.jellyfin("home", "sam").value, "Sam", "S", Color.Red), alex.sub
        )
        val changes = mutableListOf<Pair<String, Boolean>>()
        val quality = AccountQualityUi(
            emptyMap(), false, false, { _, _, _ -> }, {},
            onSetAuto = { key, enabled -> changes += key to enabled }
        )
        openSettings { testSettingsActions(accounts = emptyList(), jellyfinAccounts = listOf(alex, sam), quality = quality) }
        text(R.string.settings_accounts).performClick()
        compose.onNodeWithText(sam.tag.name).performClick()
        text(R.string.account_auto_download_favourites).performClick()
        compose.runOnIdle { assertEquals(listOf(sam.tag.key to true), changes) }
    }

    @Test
    fun oneJellyfinUserCanRemoveOnlyTheNamedAccountAndIsWarned() {
        val removed = mutableListOf<AccountId>()
        openSettings {
            testSettingsActions(accounts = emptyList(), jellyfinAccounts = listOf(alex), onRemoveAccount = { removed += it })
        }
        compose.onNodeWithText(alex.sub).assertExists()
        compose.onNodeWithText(alex.tag.name).performClick()
        text(R.string.settings_group_queues_by_account).assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.cd_account_drag)).assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.cd_account_menu)).performClick()
        text(R.string.settings_remove_account).performClick()
        text(R.string.settings_last_source).assertExists()
        text(R.string.account_remove).performClick()
        compose.runOnIdle { assertEquals(listOf(AccountId(alex.tag.key)), removed) }
    }

    @Test
    fun oneYandexLoginAmongOtherSourcesIsRemovedByUidWithoutALastSourceWarning() {
        val removed = mutableListOf<AccountId>()
        openSettings { testSettingsActions(accounts = listOf(anna), local = device, onRemoveAccount = { removed += it }) }
        text(R.string.settings_accounts).performClick()
        text(R.string.settings_logout_all_yandex).assertDoesNotExist()
        compose.onAllNodes(hasContentDescription(app.getString(R.string.cd_account_menu)))[1].performClick()
        text(R.string.settings_remove_account).performClick()
        text(R.string.settings_last_source).assertDoesNotExist()
        text(R.string.account_remove).performClick()
        compose.runOnIdle { assertEquals(listOf(AccountId.yandex(anna.uid)), removed) }
    }

    @Test
    fun removingAFolderWarnsOnlyWhenNeitherAnotherFolderNorARemoteLoginRemains() {
        val folder = SourceStatus(1, LocalVolume.PRIMARY, "Phone", "Music", SourceState.AVAILABLE, 12)
        var overview by mutableStateOf(LocalOverview(listOf(folder, folder.copy(id = 2, folder = "Songs"))))
        var hasOtherAccounts by mutableStateOf(false)
        val removed = mutableListOf<Long>()
        val actions = SourcesActions({}, {}, {}, { _, _ -> }, { _, _ -> }, {}, { removed += it })
        compose.setContent {
            YandexMusicTheme {
                SourcesDialog(overview, big = false, wheelLeft = true, hasOtherAccounts = hasOtherAccounts, actions = actions)
            }
        }
        compose.onAllNodes(hasContentDescription(app.getString(R.string.cd_account_menu)))[0].performClick()
        text(R.string.local_remove_source).performClick()
        text(R.string.local_remove_title).assertExists()
        text(R.string.settings_last_source).assertDoesNotExist()
        compose.runOnIdle { overview = LocalOverview(listOf(folder)) }
        text(R.string.settings_last_source).assertExists()
        compose.runOnIdle { hasOtherAccounts = true }
        text(R.string.settings_last_source).assertDoesNotExist()
        text(R.string.account_management_udalit).performClick()
        compose.runOnIdle { assertEquals(listOf(folder.id), removed) }
    }

    @Test
    fun anIncompleteLoginCanBeRemovedAndIsNamedInBulkSignOut() {
        val pending = anna.copy(uid = "temp_test")
        val removed = mutableListOf<AccountId>()
        val signedOut = mutableListOf<Set<String>>()
        openSettings {
            testSettingsActions(accounts = listOf(anna, pending), local = device,
                onRemoveAccount = { removed += it }, onLogoutAllYandex = { signedOut += it })
        }
        text(R.string.settings_accounts).performClick()
        compose.onNodeWithText(app.getString(R.string.settings_pending_sign_in), substring = true).performClick()
        text(R.string.account_remove).performClick()
        compose.runOnIdle { assertEquals(listOf(AccountId.yandex(pending.uid)), removed) }
        text(R.string.settings_logout_all_yandex).performClick()
        text(R.string.settings_sign_out).performClick()
        compose.runOnIdle { assertEquals(listOf(setOf(anna.uid, pending.uid)), signedOut) }
    }

    @Test
    fun bulkConfirmationCannotIncludeAnotherLoginAfterMembershipChanges() {
        var users by mutableStateOf(listOf(anna, rock))
        val signedOut = mutableListOf<Set<String>>()
        openSettings { testSettingsActions(accounts = users, local = device, onLogoutAllYandex = { signedOut += it }) }
        text(R.string.settings_accounts).performClick()
        text(R.string.settings_logout_all_yandex).performClick()
        text(R.string.settings_last_source).assertDoesNotExist()
        text(R.string.settings_sign_out).assertExists()
        compose.runOnIdle { users = listOf(anna, settingsUser) }
        text(R.string.settings_sign_out).assertDoesNotExist()
        text(R.string.settings_logout_all_yandex).performClick()
        text(R.string.settings_sign_out).performClick()
        compose.runOnIdle { assertEquals(listOf(setOf(anna.uid, settingsUser.uid)), signedOut) }
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun headUnitShortcutTracksMembershipAndOpensSourcesFromTheRightPane() {
        var users by mutableStateOf(listOf(anna))
        var opened = 0
        openSettings { testSettingsActions(accounts = users, local = device, onOpenLocal = { opened++ }) }
        text(R.string.settings_accounts).assertExists()
        compose.runOnIdle { users = emptyList() }
        compose.onNodeWithText(device.sub).assertExists()
        compose.onNodeWithText(device.name).performClick()
        text(R.string.settings_manage_accounts).assertExists()
        compose.onAllNodes(androidx.compose.ui.test.hasText(device.name))[1].performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test
    fun anUnfinishedSignInAloneStillHasARemovalRoute() {
        val removed = mutableListOf<AccountId>()
        openSettings { testSettingsActions(accounts = listOf(anna.copy(uid = "me")), onRemoveAccount = { removed += it }) }
        text(R.string.settings_accounts).performClick()
        compose.onNodeWithText(app.getString(R.string.settings_pending_sign_in), substring = true).performClick()
        text(R.string.account_remove).performClick()
        compose.runOnIdle { assertEquals(listOf(AccountId.yandex("me")), removed) }
    }

}
