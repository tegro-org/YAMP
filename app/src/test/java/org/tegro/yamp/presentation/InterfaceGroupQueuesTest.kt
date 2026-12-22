package org.tegro.yamp.presentation

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.main.components.SettingsActions
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.presentation.main.components.SettingsUiState

/**
 * "Group queues by account" lives on Settings → Interface and shows with two accounts or more, of any provider (D58),
 * through the Settings sheet the app draws: `SettingsPageContent` hands the page the account count from `AccountsUi`.
 * The head unit window (1173 x 480 dp) is checked in `ScreenshotTest.settingsHeadUnitInterfaceSeveralAccounts`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h1100dp", application = Application::class)
class InterfaceGroupQueuesTest {
    @get:Rule
    val compose = createComposeRule()

    private val label = ApplicationProvider.getApplicationContext<Application>().getString(R.string.settings_group_queues)
    private val one = accountsUi(accountEntries(listOf(testYandex()), emptyList(), emptyList()))
    private val two = accountsUi(accountEntries(listOf(testYandex()), listOf(testJellyfinRow()), emptyList()))
    private val changes = mutableListOf<Boolean>()

    private fun show(page: SettingsPage, accounts: org.tegro.yamp.presentation.account.AccountsUi, grouped: Boolean = true) =
        compose.setContent {
            SettingsAt(page, accounts, SettingsUiState(groupQueues = grouped), SettingsActions(onGroupQueuesChange = { changes += it }))
        }

    @Test
    fun theRowShowsOnTheInterfacePageWithTwoAccounts() {
        show(SettingsPage.INTERFACE, two)

        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun theRowIsAbsentWithOneAccount() {
        show(SettingsPage.INTERFACE, one)

        compose.onNodeWithText(label).assertDoesNotExist()
    }

    @Test
    fun theSwitchTurnsTheSettingOffAndOn() {
        show(SettingsPage.INTERFACE, two, grouped = true)
        compose.onNodeWithText(label).performScrollTo().performClick()
        assertEquals(listOf(false), changes)
    }

    @Test
    fun anOffSettingIsTurnedOn() {
        show(SettingsPage.INTERFACE, two, grouped = false)
        compose.onNodeWithText(label).performScrollTo().performClick()
        assertEquals(listOf(true), changes)
    }

    @Test
    fun theAccountsPageNoLongerHasIt() {
        show(SettingsPage.ACCOUNT, two)

        compose.onNodeWithText(label).assertDoesNotExist()
    }
}
