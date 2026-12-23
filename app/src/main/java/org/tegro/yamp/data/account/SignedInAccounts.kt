package org.tegro.yamp.data.account

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.account.toProviderAccount
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Every signed-in account of every provider, for what lists or marks accounts (the queue switcher's groups and
 * markers, History's chips, the car panel, the Library sections and car columns, Android Auto, Home's groups,
 * Settings → Accounts) and for "is this queue's account signed in" (D62). **In the user's order (D90)**: one flat
 * list set in Settings → Accounts; until it is changed, "This device" (D92) first, then Jellyfin's in sign-in order, then
 * the Yandex accounts in sign-in order. A new account goes to the end after its UID is known.
 */
@Singleton
class SignedInAccounts @Inject constructor(
    private val authRepository: AuthRepository,
    private val jellyfin: JellyfinAccountStore,
    private val order: AccountOrderStore,
    /** "This device" (D92); null in tests without local files. */
    private val local: org.tegro.yamp.data.provider.local.LocalAccountStore? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val readable: Boolean get() = authRepository.accountsReadable && jellyfin.accountsReadable
    val needsYandexSignIn: Boolean get() = !authRepository.accountsReadable
    val needsJellyfinSignIn: Boolean get() = !jellyfin.accountsReadable

    /** An unfinished sign-in can be removed in Settings but never owns a page or a queue. */
    val hasPendingSignIn = authRepository.allAccounts.map { users -> users.any { !it.hasRealUid } }
        .stateIn(scope, SharingStarted.Eagerly, authRepository.getAllAccounts().any { !it.hasRealUid })

    val accounts: StateFlow<List<ProviderAccount>> =
        combine(authRepository.allAccounts, jellyfin.accounts, order.keys, local?.present ?: kotlinx.coroutines.flow.flowOf(false)) { _, _, _, _ -> current() }
            .stateIn(scope, SharingStarted.Eagerly, current())

    /** The signed-in accounts in the user's order; brings the stored order up to date (new ones at the end). */
    fun current(): List<ProviderAccount> {
        return synchronized(order) {
            val all = byService()
            val keys = AccountOrdering.reconcile(order.keys.value, all.map { it.id.value })
            if (readable) order.set(keys)
            val byKey = all.associateBy { it.id.value }
            keys.mapNotNull(byKey::get)
        }
    }

    /** Moves [key] to [index] of the list (Settings → Accounts: a drop after a drag, «Выше» / «Ниже»). */
    fun move(key: String, index: Int) {
        if (readable) synchronized(order) { order.set(AccountOrdering.move(current().map { it.id.value }, key, index)) }
    }

    /** [key] (`AccountId.value`) belongs to a signed-in account of any provider. */
    fun isSignedIn(key: String?): Boolean = key != null && byService().any { it.id.value == key }

    /** Initial order: "This device", then Jellyfin and Yandex in sign-in order. */
    private fun byService(): List<ProviderAccount> =
        listOfNotNull(local?.account()) + jellyfin.accounts.value.map { it.toProviderAccount() } +
            authRepository.getAllAccounts().filter { it.hasRealUid }.map { it.toProviderAccount() }
}
