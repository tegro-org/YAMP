package org.tegro.yamp.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.account.AccountDebugActions
import org.tegro.yamp.presentation.account.AccountEntry
import org.tegro.yamp.presentation.account.AccountQualityUi
import org.tegro.yamp.presentation.account.AccountsUi
import org.tegro.yamp.presentation.account.JellyfinAccountRow
import org.tegro.yamp.presentation.account.LocalAccountRow
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.account.providerAccountTags
import org.tegro.yamp.presentation.main.components.SettingsActions
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.presentation.main.components.SettingsSheet
import org.tegro.yamp.presentation.main.components.SettingsUiState
import org.tegro.yamp.presentation.main.components.SettingsWindow

/** A quality state with nothing chosen. */
internal fun noQualityChoices() = AccountQualityUi(
    choices = emptyMap(), global = false, nowMetered = false, onSet = { _, _, _ -> }, onOpenWifi = {}
)

/** Settings' accounts for a test: [entries] as the app builds them ([accountEntries]), actions that do nothing unless given. */
internal fun accountsUi(
    entries: List<AccountEntry> = accountEntries(listOf(testYandex()), emptyList(), emptyList()),
    quality: AccountQualityUi = noQualityChoices(),
    onAddAccount: () -> Unit = {},
    onOpenLocal: () -> Unit = {},
    onRemoveYandex: (String) -> Unit = {},
    onRemoveJellyfin: (String) -> Unit = {},
    debugActions: AccountDebugActions? = null
) = AccountsUi(
    entries = entries, quality = quality, onMove = { _, _ -> }, onRemoveYandex = onRemoveYandex, onRemoveJellyfin = onRemoveJellyfin,
    onAddAccount = onAddAccount, onOpenLocal = onOpenLocal, debugActions = debugActions
)

internal fun testYandex(uid: String = "1", name: String = "Anna", hasPlus: Boolean = true) =
    UserAccount(uid = uid, login = name.lowercase(), displayName = name, token = "t", hasPlus = hasPlus)

/**
 * The Library's only section: a Yandex account whose Liked, Playlists and Downloaded rows count as given, as the app builds it from the
 * account's own lists (no other count known).
 */
internal fun yandexOnly(likes: Int, playlists: Int, downloaded: Int, account: AccountId = AccountId.yandex("1"), name: String = "Anna") =
    org.tegro.yamp.presentation.catalog.AccountLibrary(
        account, name, "Yandex",
        mapOf(
            org.tegro.yamp.presentation.catalog.LibraryRow.LIKED to likes,
            org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS to playlists,
            org.tegro.yamp.presentation.catalog.LibraryRow.DOWNLOADED to downloaded
        )
    )

internal fun testJellyfinRow(name: String = "alex · Home Media", sub: String = "Jellyfin 10.10.3 · music.example.org"): JellyfinAccountRow {
    val account = ProviderAccount(Provider.JELLYFIN, AccountId.jellyfin("srv1", "u1"), name, null, false)
    return JellyfinAccountRow(providerAccountTags(listOf(account)).single(), sub)
}

internal fun testLocalRow() = LocalAccountRow("This device", "2 sources · 640 tracks", null)

/** Settings, open on [page] (null: the root list), as the app draws it over the Music tab. */
@Composable
internal fun SettingsAt(page: SettingsPage?, accounts: AccountsUi, state: SettingsUiState = SettingsUiState(), actions: SettingsActions = SettingsActions()) {
    val window = remember { SettingsWindow(open = true, page = page) }
    if (window.isOpen) SettingsSheet(window = window, state = state, accounts = accounts, actions = actions)
}
