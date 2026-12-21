package org.tegro.yamp.presentation.account

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind
import org.tegro.yamp.presentation.hifi.PanelSide
import org.tegro.yamp.presentation.main.components.SettingsGroup
import org.tegro.yamp.presentation.main.components.SettingsRow
import org.tegro.yamp.presentation.main.components.SwitchRow

/**
 * The accounts as Settings shows them (D117): every signed-in account of every provider in the user's order — the
 * root entry and the Accounts page read this list and never the queue — and what the page does with them.
 */
@Immutable
data class AccountsUi(
    val entries: List<AccountEntry>,
    /** Quality and auto-download per account (canvas `qa-*`): a tap on an account opens its sheet. */
    val quality: AccountQualityUi,
    /** A drop after a drag, or Move up / down: the account's key and its new place in the list. */
    val onMove: (key: String, index: Int) -> Unit,
    /** A confirmed Remove of a Yandex account (its uid) / of a Jellyfin account (its key). */
    val onRemoveYandex: (uid: String) -> Unit,
    val onRemoveJellyfin: (key: String) -> Unit,
    val onAddAccount: () -> Unit,
    /** A tap on "This device": its Sources. */
    val onOpenLocal: () -> Unit,
    /** Debug builds only. */
    val debugActions: AccountDebugActions?
)

/**
 * Settings → Accounts (D117, canvas `ac-order*`): one flat list in the user's order (D90) with a service badge on every
 * row, ≡ to drag and ⋮ / hold for Move up / down and Remove; "Add account"; "Group queues" with two accounts or more.
 * A part of the Settings page, which scrolls it; the row menu, the confirmation and the quality sheet are windows over it.
 */
@Composable
internal fun ColumnScope.AccountsPage(
    accounts: AccountsUi,
    /** The head unit's hand side: the ≡ handle and the row menu sit on the wheel side (the phone: ≡ leading). */
    wheelLeft: Boolean,
    /** Developer option on (D101): an account without Plus carries a tag instead of the warning. */
    allowWithoutPlus: Boolean,
    groupQueues: Boolean,
    onGroupQueuesChange: (Boolean) -> Unit
) {
    val entries = accounts.entries
    val big = isHeadUnitWidth()
    // The account whose quality sheet, row menu or Remove confirmation is open, by key
    var qualityFor by remember { mutableStateOf<String?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }

    Spacer(Modifier.height(8.dp))
    AccountOrderList(
        entries = entries,
        big = big,
        handleOnLeft = !big || wheelLeft,
        quality = accounts.quality,
        onOpen = { entry -> if (entry.local != null) accounts.onOpenLocal() else qualityFor = entry.key },
        onMenu = { menuFor = it.key },
        onMove = accounts.onMove,
        allowWithoutPlus = allowWithoutPlus
    )
    if (entries.size > 1) PageHint(stringResource(R.string.account_order_hint), big)
    val tap = stringResource(R.string.quality_tap_account)
    PageHint(if (entries.any { it.local != null }) tap + " " + stringResource(R.string.local_open_sources) else tap, big)

    accounts.debugActions?.let { AccountDebugRows(entries.mapNotNull { it.yandex }, it) }

    SettingsGroup(null) {
        SettingsRow(icon = Icons.AutoMirrored.Rounded.Login, title = stringResource(R.string.add_account_title), onClick = accounts.onAddAccount)
    }
    // With one account nothing is grouped, so the switch only shows with two or more, of any provider (D58, D64)
    if (entries.size > 1) {
        SettingsGroup(stringResource(R.string.settings_g_queues)) {
            SwitchRow(Icons.Rounded.AccountTree, stringResource(R.string.settings_group_queues), stringResource(R.string.settings_group_queues_hint), groupQueues, onGroupQueuesChange)
        }
    }

    entries.firstOrNull { it.key == qualityFor }?.let { entry ->
        AccountQualitySheet(entry.name, entry.key, entry.provider == Provider.JELLYFIN, accounts.quality, big, onDismiss = { qualityFor = null })
    }
    val at = entries.indexOfFirst { it.key == menuFor }
    if (at >= 0) {
        val entry = entries[at]
        AccountRowMenu(
            entry = entry,
            index = at,
            count = entries.size,
            big = big,
            side = if (wheelLeft) PanelSide.LEFT else PanelSide.RIGHT,
            onMove = { to -> accounts.onMove(entry.key, to) },
            // "This device" goes with its last source, in Sources
            onRemove = if (entry.local != null) null else ({ removing = entry.key }),
            onDismiss = { menuFor = null }
        )
    }
    entries.firstOrNull { it.key == removing }?.let { entry ->
        RemoveAccountDialog(
            entry = entry,
            onlySource = entries.size == 1,
            onConfirm = {
                removing = null
                entry.yandex?.let { accounts.onRemoveYandex(it.uid) }
                entry.jellyfin?.let { accounts.onRemoveJellyfin(entry.key) }
            },
            onDismiss = { removing = null }
        )
    }
}

@Composable
private fun PageHint(text: String, big: Boolean) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.45f),
        fontSize = if (big) 15.sp else 11.sp,
        lineHeight = if (big) 20.sp else 15.sp,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp)
    )
}

/**
 * The one confirmation of a Remove, the same for every provider: what happens to the account's queues (and a Yandex
 * account's downloads), and — when it is the [onlySource] left — that the app will then show the first start, which
 * does not offer Yandex (D100; canvas `wl-signout-last-source`).
 */
@Composable
private fun RemoveAccountDialog(entry: AccountEntry, onlySource: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.account_management_udalit_profil),
        content = {
            Column {
                val question = if (entry.jellyfin != null) R.string.jellyfin_remove_confirm else R.string.account_remove_confirm
                Text(stringResource(question, entry.name), color = HiFi.TextSecondary, fontSize = 15.sp)
                if (entry.yandex != null) ConfirmNote(stringResource(R.string.settings_logout_note))
                if (onlySource) ConfirmNote(stringResource(R.string.account_leaves_no_source))
            }
        },
        confirm = { HiFiDialogAction(stringResource(R.string.account_management_udalit), onConfirm, HiFiDialogActionKind.Danger) },
        dismiss = { HiFiDialogAction(stringResource(R.string.account_management_otmena), onDismiss, HiFiDialogActionKind.Quiet) }
    )
}

@Composable
private fun ConfirmNote(text: String) {
    Text(text, color = HiFi.TextSecondary, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp))
}

/** At least this wide (dp): the head unit's layout — bigger quality switches (the user asked). */
internal const val HEAD_UNIT_MIN_WIDTH_DP = 900

/** The window is wide enough for the head unit's layout ([HEAD_UNIT_MIN_WIDTH_DP]). */
@Composable
internal fun isHeadUnitWidth(): Boolean = with(androidx.compose.ui.platform.LocalDensity.current) {
    org.tegro.yamp.utils.currentWindowSizePx().width.toDp().value >= HEAD_UNIT_MIN_WIDTH_DP
}

// Debug: test sign-out without losing credentials
/** Debug builds only: hide an account the way a sign-out does, keeping its token, and bring it back. */
class AccountDebugActions(
    val hidden: List<UserAccount>,
    val onHide: (String) -> Unit,
    val onUnhide: (String) -> Unit
)

@Composable
private fun AccountDebugRows(accounts: List<UserAccount>, actions: AccountDebugActions) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        accounts.forEach { account ->
            TextButton(onClick = { actions.onHide(account.uid) }) {
                Text(
                    text = stringResource(R.string.debug_account_hide, account.displayName.ifBlank { account.login }),
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 12.sp
                )
            }
        }
        actions.hidden.forEach { account ->
            TextButton(onClick = { actions.onUnhide(account.uid) }) {
                Text(
                    text = stringResource(R.string.debug_account_unhide, account.displayName.ifBlank { account.login }),
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 12.sp
                )
            }
        }
    }
}
