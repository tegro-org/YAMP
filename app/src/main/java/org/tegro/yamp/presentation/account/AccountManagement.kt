package org.tegro.yamp.presentation.account

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind
import org.tegro.yamp.presentation.hifi.PanelSide
import org.tegro.yamp.presentation.main.components.SettingsGroup
import org.tegro.yamp.presentation.main.components.SwitchRow
import org.tegro.yamp.utils.currentWindowSizePx

/** The root shortcut and both layouts use this same snapshot of the directory. */
class AccountManagementUi(
    val entries: List<AccountEntry>,
    val quality: AccountQualityUi,
    val onMove: (key: String, index: Int) -> Unit,
    val onRemoveAccount: (AccountId) -> Unit,
    val onLogoutAllYandex: (expectedUids: Set<String>) -> Unit,
    val onOpenLocal: () -> Unit,
    val onAddAccount: () -> Unit,
    val onGroupQueuesChange: (Boolean) -> Unit,
    val debug: AccountDebugActions?,
    val pending: List<UserAccount> = emptyList()
)

/** The parent Settings page owns the scroll, including while an editor or confirmation is open. */
@Composable
internal fun ColumnScope.AccountManagement(
    ui: AccountManagementUi,
    wheelLeft: Boolean,
    groupQueues: Boolean,
    allowWithoutPlus: Boolean,
    landscape: Boolean
) {
    val big = isHeadUnitWidth()
    val entries = ui.entries
    val pending = ui.pending.mapIndexed { index, user ->
        val label = stringResource(R.string.settings_pending_sign_in)
        AccountEntry(AccountId.yandex(user.uid).value, Provider.YANDEX, if (ui.pending.size > 1) "$label ${index + 1}" else label, null, yandex = user)
    }
    val yandex = entries.filter { it.yandex != null } + pending
    val keys = (entries + pending).map { it.key }.toSet()
    var qualityFor by rememberSaveable(keys) { mutableStateOf<String?>(null) }
    var menuFor by remember(keys) { mutableStateOf<String?>(null) }
    // A membership change invalidates the named set and the last-source warning. Require a fresh tap.
    var leaving by remember(keys) { mutableStateOf<List<AccountEntry>>(emptyList()) }

    if (landscape) {
        Text(
            stringResource(R.string.settings_manage_accounts), color = Color.White,
            fontWeight = FontWeight.Bold, fontSize = if (big) 22.sp else 18.sp,
            modifier = Modifier.padding(vertical = 10.dp)
        )
    } else Spacer(Modifier.height(10.dp))
    AccountOrderList(
        entries = entries,
        big = big,
        handleOnLeft = !big || wheelLeft,
        quality = ui.quality,
        onOpen = { if (it.local != null) ui.onOpenLocal() else qualityFor = it.key },
        onMenu = { menuFor = it.key },
        onMove = ui.onMove,
        allowWithoutPlus = allowWithoutPlus
    )
    pending.forEach { entry ->
        TextButton(onClick = { leaving = listOf(entry) }, modifier = Modifier.fillMaxWidth()) {
            Text(entry.name + " · " + stringResource(R.string.settings_remove_account), color = HiFi.TextSecondary)
        }
    }
    val hints = listOfNotNull(
        if (entries.size > 1) stringResource(R.string.settings_reorder_accounts) else null,
        if (entries.any { it.local == null }) stringResource(R.string.quality_tap_account) else null,
        if (entries.any { it.local != null }) stringResource(R.string.local_open_sources) else null
    )
    Text(
        hints.joinToString(" "), color = HiFi.TextSecondary, fontSize = if (big) 15.sp else 13.sp,
        lineHeight = if (big) 20.sp else 18.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)
    )
    Button(
        onClick = ui.onAddAccount,
        modifier = Modifier.fillMaxWidth().heightIn(min = if (big) 56.dp else 48.dp),
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.08f)),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
    ) {
        Icon(Icons.Default.Add, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.add_account_title), color = Color.White, fontSize = if (big) 18.sp else 15.sp, fontWeight = FontWeight.SemiBold)
    }
    if (entries.size > 1) {
        SettingsGroup(null) {
            SwitchRow(
                Icons.Rounded.AccountTree, stringResource(R.string.settings_group_queues_by_account),
                stringResource(R.string.settings_group_queues_hint), groupQueues, ui.onGroupQueuesChange
            )
        }
    }
    if (yandex.size > 1) {
        TextButton(onClick = { leaving = yandex }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.settings_logout_all_yandex), color = HiFi.TextSecondary, fontSize = if (big) 16.sp else 14.sp)
        }
    }
    ui.debug?.let { AccountDebugRows(entries.mapNotNull { it.yandex }, it) }

    entries.firstOrNull { it.key == qualityFor }?.let { entry ->
        AccountQualitySheet(entry.name, entry.key, entry.provider == Provider.JELLYFIN, ui.quality, big, onDismiss = { qualityFor = null })
    }
    entries.firstOrNull { it.key == menuFor }?.let { entry ->
        AccountRowMenu(
            entry = entry,
            index = entries.indexOf(entry),
            count = entries.size,
            big = big,
            side = if (wheelLeft) PanelSide.LEFT else PanelSide.RIGHT,
            onMove = { ui.onMove(entry.key, it) },
            onRemove = if (entry.local == null) ({ leaving = listOf(entry) }) else null,
            onDismiss = { menuFor = null }
        )
    }
    if (leaving.isNotEmpty()) {
        val targets = leaving
        RemoveAccounts(
            targets, leavesNoSource(keys, targets.map { it.key }.toSet()),
            onConfirm = {
                leaving = emptyList()
                if (targets.size == 1) ui.onRemoveAccount(AccountId(targets.single().key))
                else ui.onLogoutAllYandex(targets.mapNotNull { it.yandex?.uid }.toSet())
            },
            onDismiss = { leaving = emptyList() }
        )
    }
}

internal fun leavesNoSource(directory: Set<String>, leaving: Set<String>): Boolean =
    directory.isNotEmpty() && leaving.containsAll(directory)

@Composable
private fun RemoveAccounts(targets: List<AccountEntry>, leavesNone: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val bulk = targets.size > 1
    val names = targets.joinToString("\n") { entry ->
        listOfNotNull(entry.name, entry.sub?.takeIf(String::isNotBlank)).joinToString(" · ")
    }
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(if (bulk) R.string.settings_logout_all_yandex_title else R.string.settings_remove_account_title),
        content = {
            Column {
                Text(names, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    stringResource(if (bulk) R.string.settings_logout_all_yandex_details else R.string.settings_remove_account_details),
                    color = HiFi.TextSecondary, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp)
                )
                if (leavesNone) Text(
                    stringResource(R.string.settings_last_source), color = HiFi.Warning,
                    fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp)
                )
            }
        },
        confirm = {
            HiFiDialogAction(
                stringResource(if (bulk) R.string.settings_sign_out else R.string.account_remove),
                onConfirm, HiFiDialogActionKind.Danger
            )
        },
        dismiss = { HiFiDialogAction(stringResource(R.string.settings_cancel), onDismiss, HiFiDialogActionKind.Quiet) }
    )
}

internal const val HEAD_UNIT_MIN_WIDTH_DP = 900

@Composable
internal fun isHeadUnitWidth(): Boolean = with(LocalDensity.current) {
    currentWindowSizePx().width.toDp().value >= HEAD_UNIT_MIN_WIDTH_DP
}

/** Debug builds only: test sign-out and recovery without losing credentials. */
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
