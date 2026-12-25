package org.tegro.yamp.data.account

import android.content.Context
import android.widget.Toast
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which accounts must sign in again (docs/credential-storage.md §3, §5, D126): the token cannot be read (also while the
 * reading is still being retried) or the service rejects it. Nothing plays for them and no request is made for them. It
 * stands beside [PlusGate]; "This device" is never in it.
 */
interface SignInGate {
    /** The locked accounts' keys (`AccountId.value`). */
    val locked: StateFlow<Set<String>>

    fun locks(account: AccountId?): Boolean = account != null && account.value in locked.value

    /** No account is still being checked: a start waits for that ([awaitReady]). */
    val isReady: Boolean get() = true

    suspend fun awaitReady() = Unit

    /** False: nothing may be removed automatically as belonging to no account (§5, "Cleanup"). */
    val mayRemove: Boolean get() = locked.value.isEmpty()

    /** A use of a locked account was asked for, to be said with a way to sign in. */
    val refusals: SharedFlow<AccountId> get() = NoRefusals

    /** True when [account] is locked: it is then said (the message), and the caller does nothing. */
    fun refuse(account: AccountId?): Boolean = locks(account)

    /** What the message calls [account]. */
    fun nameOf(account: AccountId): String = account.id

    object None : SignInGate {
        override val locked: StateFlow<Set<String>> = MutableStateFlow(emptySet())
    }
}

private val NoRefusals: SharedFlow<AccountId> = MutableSharedFlow<AccountId>().asSharedFlow()

@Singleton
class AccountSignInGate @Inject constructor(
    @ApplicationContext private val context: Context,
    private val auth: AuthRepository,
    private val jellyfin: JellyfinAccountStore
) : SignInGate {
    // Unconfined: a lock is visible to whoever watches as soon as the store says it
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val states = combine(auth.lockedAccounts, jellyfin.locks) { yandex, others -> yandex + others }

    override val locked: StateFlow<Set<String>> = states.map { it.keys() }
        .stateIn(scope, SharingStarted.Eagerly, (auth.lockedAccounts.value + jellyfin.locks.value).keys())

    private fun Map<AccountId, AccountLock>.keys(): Set<String> = keys.mapTo(HashSet()) { it.value }

    // Read from the stores themselves: the answer is never behind them
    override fun locks(account: AccountId?): Boolean =
        account != null && (account in auth.lockedAccounts.value || account in jellyfin.locks.value)

    override val isReady: Boolean
        get() = !auth.lockedAccounts.value.checking() && !jellyfin.locks.value.checking()

    override suspend fun awaitReady() {
        if (isReady) return
        withTimeoutOrNull(READY_TIMEOUT_MS) { states.first { !it.checking() } }
    }

    override val mayRemove: Boolean
        get() = auth.listReadable && jellyfin.listReadable && auth.lockedAccounts.value.isEmpty() && jellyfin.locks.value.isEmpty()

    private val _refusals = MutableSharedFlow<AccountId>(extraBufferCapacity = 2)
    override val refusals: SharedFlow<AccountId> = _refusals.asSharedFlow()

    override fun refuse(account: AccountId?): Boolean {
        if (account == null || !locks(account)) return false
        // No screen to show it on (a widget, a headset button with the app closed): a toast
        if (_refusals.subscriptionCount.value == 0) {
            Toast.makeText(context, context.getString(R.string.sign_in_again_named, nameOf(account)), Toast.LENGTH_LONG).show()
        } else {
            _refusals.tryEmit(account)
        }
        return true
    }

    override fun nameOf(account: AccountId): String =
        jellyfin.account(account)?.label
            ?: auth.getAllAccounts().firstOrNull { it.accountId() == account }?.let { it.displayName.ifBlank { it.login }.ifBlank { it.uid } }
            ?: account.id

    private fun Map<AccountId, AccountLock>.checking() = AccountLock.CHECKING in values

    private companion object {
        /** The store's retries (at once, 1 s, 5 s) and a margin. */
        const val READY_TIMEOUT_MS = 8_000L
    }
}
