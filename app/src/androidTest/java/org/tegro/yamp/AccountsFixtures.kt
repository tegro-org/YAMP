package org.tegro.yamp

import org.tegro.yamp.presentation.account.AccountEntry
import org.tegro.yamp.presentation.account.AccountQualityUi
import org.tegro.yamp.presentation.account.AccountsUi

/** Settings' accounts for a screen driven on its own: [entries], with actions that do nothing. */
internal fun accountsUi(entries: List<AccountEntry> = emptyList()) = AccountsUi(
    entries = entries,
    quality = AccountQualityUi(choices = emptyMap(), global = false, nowMetered = false, onSet = { _, _, _ -> }, onOpenWifi = {}),
    onMove = { _, _ -> }, onRemoveYandex = {}, onRemoveJellyfin = {}, onAddAccount = {}, onOpenLocal = {}, debugActions = null
)
