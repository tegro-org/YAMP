package org.tegro.yamp.presentation.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.presentation.account.AccountViewModel
import org.tegro.yamp.presentation.account.JellyfinSignInHost
import org.tegro.yamp.presentation.account.RemoveAccountDialog
import org.tegro.yamp.presentation.account.SignInAgainDialog
import org.tegro.yamp.presentation.account.SignInAgainUi
import org.tegro.yamp.presentation.account.accountEntries

/**
 * "Sign in again" (D126): what Library, Home and Accounts offer on a locked account, the message of a refused use, and the
 * windows behind their buttons. Returns what those screens read.
 */
@Composable
internal fun rememberSignInAgain(
    viewModel: MainViewModel,
    accountVm: AccountViewModel,
    /** The Yandex sign-in, a screen of its own. */
    onSignInYandex: () -> Unit
): SignInAgainUi {
    val locked by viewModel.signInLocked.collectAsStateWithLifecycle()
    var jellyfin by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var refused by rememberSaveable { mutableStateOf<String?>(null) }

    val signIn: (AccountId) -> Unit = { account -> if (account.provider == Provider.JELLYFIN) jellyfin = true else onSignInYandex() }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.signInRefusals.collect { refused = it.value }
        }
    }
    // Signed in (or removed) meanwhile: the message is past
    refused?.takeIf { it in locked }?.let { key ->
        val account = AccountId(key)
        SignInAgainDialog(
            name = viewModel.accountName(account),
            onSignIn = { refused = null; signIn(account) },
            onDismiss = { refused = null }
        )
    }
    if (jellyfin) JellyfinSignInHost(onDismiss = { jellyfin = false })

    removing?.let { key ->
        val yandex by accountVm.allAccounts.collectAsStateWithLifecycle()
        val others by accountVm.jellyfinRows.collectAsStateWithLifecycle()
        val order by accountVm.accountOrder.collectAsStateWithLifecycle()
        val entries = accountEntries(yandex, others, order)
        entries.firstOrNull { it.key == key }?.let { entry ->
            RemoveAccountDialog(
                entry = entry,
                onlySource = entries.size == 1,
                onConfirm = {
                    removing = null
                    entry.yandex?.let { accountVm.removeAccount(it.uid) }
                    entry.jellyfin?.let { accountVm.removeJellyfin(entry.key) }
                },
                onDismiss = { removing = null }
            )
        }
    }
    return remember(locked, onSignInYandex) { SignInAgainUi(locked, signIn) { removing = it.value } }
}
