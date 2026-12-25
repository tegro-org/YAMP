package org.tegro.yamp.data.provider.jellyfin

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.tegro.yamp.data.account.AccountSchemas
import org.tegro.yamp.data.account.AccountVault
import org.tegro.yamp.data.security.KeystoreSecureStorage
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import javax.inject.Inject
import javax.inject.Singleton

/** Where [JellyfinAccountStore] keeps its list: the app's is an [AccountVault]. */
interface JellyfinAccountBackend {
    val accounts: StateFlow<List<JellyfinAccount>>

    /** The accounts that have no usable token. */
    val locks: StateFlow<Map<AccountId, AccountLock>> get() = NoLocks

    /** False while the stored list cannot be read. */
    val listReadable: Boolean get() = true

    /** Runs [block] with no other change of the list in between: [save] takes what a list no longer holds as removed. */
    fun <R> atomic(block: () -> R): R = synchronized(this, block)

    /** False, with nothing changed, when a new token could not be stored. */
    fun save(accounts: List<JellyfinAccount>): Boolean
}

private val NoLocks: StateFlow<Map<AccountId, AccountLock>> = MutableStateFlow(emptyMap())

/** What became of a sign-in. */
enum class JellyfinStored { ADDED, SIGNED_IN_AGAIN, DUPLICATE, NOT_SAVED }

/**
 * The signed-in Jellyfin accounts (docs/credential-storage.md §2: like the Yandex ones). One server + user is one account:
 * a second sign-in of the same pair is refused (D78), unless the stored one has no usable token — then it is the way back in.
 */
open class JellyfinAccountStore internal constructor(private val backend: JellyfinAccountBackend) {

    /** In the order they were added. */
    val accounts: StateFlow<List<JellyfinAccount>> get() = backend.accounts

    val locks: StateFlow<Map<AccountId, AccountLock>> get() = backend.locks

    val listReadable: Boolean get() = backend.listReadable

    fun account(id: AccountId): JellyfinAccount? = accounts.value.firstOrNull { it.id == id }

    /** Null when the account is not signed in or is locked. */
    fun token(id: AccountId): String? = account(id)?.token?.takeIf { it.isNotEmpty() }

    fun add(account: JellyfinAccount): JellyfinStored = backend.atomic { put(account) }

    private fun put(account: JellyfinAccount): JellyfinStored {
        val old = account(account.id)
        if (old != null && old.token.isNotEmpty() && !old.rejected) return JellyfinStored.DUPLICATE
        val list = if (old == null) {
            accounts.value + account
        } else {
            // The same place in the list; the server's address may have changed
            val again = account.copy(addedAt = old.addedAt.takeIf { it > 0L } ?: account.addedAt)
            accounts.value.map { if (it.id == account.id) again else it }
        }
        return when {
            !backend.save(list) -> JellyfinStored.NOT_SAVED
            old == null -> JellyfinStored.ADDED
            else -> JellyfinStored.SIGNED_IN_AGAIN
        }
    }

    /** Stores the server's [version] read at [at]; false when the account is gone (signed out meanwhile). */
    fun updateServerVersion(id: AccountId, version: String, at: Long): Boolean =
        change(id) { it.copy(serverVersion = version, serverVersionAt = at) }

    /** The server does (not) accept the account's token; stored with the record. */
    fun markRejected(id: AccountId, rejected: Boolean): Boolean = change(id) { it.copy(rejected = rejected) }

    /** Removes [id] with its token; the removed record, or null when it was not there. */
    fun remove(id: AccountId): JellyfinAccount? = backend.atomic {
        account(id)?.also { backend.save(accounts.value.filterNot { it.id == id }) }
    }

    private fun change(id: AccountId, to: (JellyfinAccount) -> JellyfinAccount): Boolean = backend.atomic {
        val present = account(id) != null
        if (present) backend.save(accounts.value.map { if (it.id == id) to(it) else it })
        present
    }
}

/** The app's store: the accounts' plain records and their sealed tokens. */
@Singleton
class KeystoreJellyfinAccountStore @Inject constructor(@ApplicationContext context: Context) :
    JellyfinAccountStore(VaultBackend(context))

private class VaultBackend(context: Context) : JellyfinAccountBackend {
    private val secure = KeystoreSecureStorage(context)
    private val vault = AccountVault(context, AccountSchemas.jellyfin(context, secure), secure)

    override val accounts = vault.section()
    override val locks get() = vault.locks
    override val listReadable get() = vault.listReadable
    override fun <R> atomic(block: () -> R): R = vault.atomic(block)
    override fun save(accounts: List<JellyfinAccount>) = vault.save(accounts)
}
