package org.tegro.yamp.presentation

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.presentation.account.AccountEntry
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.presentation.main.components.rememberSettingsWindow

/**
 * Settings → Accounts, one level (D117, docs/phase-11-equall-accounts-v2.md §4), through the screen the app shows:
 * the Music tab's gear, the entry, the page, a row's Remove.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h1100dp", application = Application::class)
class AccountsSettingsTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private fun text(id: Int) = context.getString(id)

    private lateinit var window: SettingsWindow
    private var added = 0
    private val removed = mutableListOf<String>()

    private val content: @androidx.compose.runtime.Composable (List<AccountEntry>) -> Unit = { entries ->
        window = rememberSettingsWindow()
        LibraryScreen(
            tracks = emptyList(), isLoading = false, downloadedTrackIds = emptySet(), onTrackClick = {},
            onPlayAllClick = {}, onShuffleClick = {}, onDownloadAllClick = {}, onCancelDownload = {},
            settingsWindow = window,
            accounts = accountsUi(entries, onAddAccount = { added++ }, onRemoveYandex = removed::add, onRemoveJellyfin = removed::add)
        )
    }

    private fun show(entries: List<AccountEntry>) = compose.setContent { content(entries) }

    private val anna = testYandex()
    private val alex = testJellyfinRow()
    private val both = accountEntries(listOf(anna), listOf(alex), emptyList())

    private fun openAccounts(entryTitle: String) {
        compose.onNodeWithContentDescription(text(R.string.library_settings)).performClick()
        compose.onNodeWithText(entryTitle).performClick()
        compose.waitForIdle()
    }

    private fun openRemove(row: Int) {
        compose.onAllNodes(hasContentDescription(text(R.string.cd_account_menu)))[row].performClick()
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.account_remove)).performClick()
        compose.waitForIdle()
    }

    @Test
    fun severalAccountsAreOneTapFromTheEntryAndNothingIsDefaultOrCurrent() {
        show(both)

        openAccounts(text(R.string.accounts_title))

        assertEquals(SettingsPage.ACCOUNT, window.page)
        compose.onNodeWithText(anna.displayName).assertIsDisplayed()
        compose.onNodeWithText(alex.tag.name).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.settings_group_queues)).assertIsDisplayed()
    }

    @Test
    fun addAccountLeavesSettingsOpenOnTheAccountsPage() {
        show(both)
        openAccounts(text(R.string.accounts_title))

        compose.onNodeWithText(text(R.string.add_account_title)).performClick()

        assertEquals(1, added)
        assertTrue(window.isOpen)
        assertEquals(SettingsPage.ACCOUNT, window.page)
    }

    /** What the Yandex sign-in route does to the screen: it is left and built again from its saved state. */
    @Test
    fun theAccountsPageOutlastsTheScreenBeingBuiltAgain() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { content(both) }
        openAccounts(text(R.string.accounts_title))

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals(SettingsPage.ACCOUNT, window.page)
        compose.onNodeWithText(text(R.string.add_account_title)).assertIsDisplayed()
    }

    @Test
    fun theOnlyJellyfinAccountIsRemovedFromItsRowWithTheOnlySourceWarning() {
        show(accountEntries(emptyList(), listOf(alex), emptyList()))
        openAccounts(alex.tag.name)

        openRemove(row = 0)

        compose.onNodeWithText(text(R.string.account_leaves_no_source)).assertIsDisplayed()
        compose.onNode(hasText(text(R.string.account_management_udalit))).performClick()
        assertEquals(listOf(alex.tag.key), removed)
    }

    @Test
    fun theOnlyYandexAccountIsToldAboutItsQueuesAndThatItIsTheOnlySource() {
        show(accountEntries(listOf(anna), emptyList(), emptyList()))
        openAccounts(anna.displayName)
        compose.onNodeWithText(text(R.string.settings_group_queues)).assertDoesNotExist()

        openRemove(row = 0)

        compose.onNodeWithText(text(R.string.settings_logout_note)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.account_leaves_no_source)).assertIsDisplayed()
        compose.onNode(hasText(text(R.string.account_management_udalit))).performClick()
        assertEquals(listOf(anna.uid), removed)
    }

    @Test
    fun removingOneOfSeveralIsNotTheOnlySource() {
        show(both)
        openAccounts(text(R.string.accounts_title))

        openRemove(row = both.indexOfFirst { it.yandex != null })

        compose.onNodeWithText(text(R.string.settings_logout_note)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.account_leaves_no_source)).assertDoesNotExist()
    }
}
