package org.tegro.yamp.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.account.AccountDebugActions
import org.tegro.yamp.presentation.account.AccountManagementUi
import org.tegro.yamp.presentation.account.AccountQualityUi
import org.tegro.yamp.presentation.account.JellyfinAccountRow
import org.tegro.yamp.presentation.account.LocalAccountRow
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.main.components.LocalAppVersion
import org.tegro.yamp.presentation.main.components.SettingsActions
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.presentation.main.components.SettingsSheet
import org.tegro.yamp.presentation.main.components.SettingsUiState

internal val settingsUser = UserAccount("1", login = "me", displayName = "Тестовый Аккаунт", token = "t", hasPlus = true, plusCheckedAt = 1L)

internal fun testSettingsActions(
    accounts: List<UserAccount> = listOf(settingsUser),
    jellyfinAccounts: List<JellyfinAccountRow> = emptyList(),
    local: LocalAccountRow? = null,
    order: List<String> = listOfNotNull(local?.let { AccountId.local().value }) +
        jellyfinAccounts.map { it.tag.key } + accounts.map { AccountId.yandex(it.uid).value },
    quality: AccountQualityUi = AccountQualityUi(emptyMap(), false, false, { _, _, _ -> }, {}),
    debugActions: AccountDebugActions? = null,
    onMove: (String, Int) -> Unit = { _, _ -> },
    onRemoveAccount: (AccountId) -> Unit = {},
    onLogoutAllYandex: (Set<String>) -> Unit = {},
    onOpenLocal: () -> Unit = {},
    onAddAccount: () -> Unit = {},
    onGroupQueuesChange: (Boolean) -> Unit = {}
) = SettingsActions(
    accounts = AccountManagementUi(
        entries = accountEntries(accounts.filter { it.hasRealUid }, jellyfinAccounts, order, local),
        pending = accounts.filterNot { it.hasRealUid },
        quality = quality,
        onMove = onMove,
        onRemoveAccount = onRemoveAccount,
        onLogoutAllYandex = onLogoutAllYandex,
        onOpenLocal = onOpenLocal,
        onAddAccount = onAddAccount,
        onGroupQueuesChange = onGroupQueuesChange,
        debug = debugActions
    ),
    onRetryDownload = { _, _ -> }
)

/** Account screenshots use the actual Settings destination, including the two-pane layout. */
@Composable
internal fun AccountSettingsPage(
    accounts: List<UserAccount>,
    jellyfinAccounts: List<JellyfinAccountRow> = emptyList(),
    local: LocalAccountRow? = null,
    order: List<String> = listOfNotNull(local?.let { AccountId.local().value }) +
        jellyfinAccounts.map { it.tag.key } + accounts.map { AccountId.yandex(it.uid).value },
    quality: AccountQualityUi = AccountQualityUi(emptyMap(), false, false, { _, _, _ -> }, {}),
    debugActions: AccountDebugActions? = null,
    wheelLeft: Boolean = true,
    allowWithoutPlus: Boolean = false
) {
    CompositionLocalProvider(LocalAppVersion provides "1.12.2") {
        SettingsSheet(
            state = SettingsUiState(steeringWheelOnLeft = wheelLeft, allowYandexWithoutPlus = allowWithoutPlus, hasYandex = accounts.isNotEmpty()),
            actions = testSettingsActions(accounts, jellyfinAccounts, local, order, quality, debugActions),
            initialPage = SettingsPage.ACCOUNT,
            onDismiss = {}
        )
    }
}
