package org.tegro.yamp.data.repository

import android.content.Context
import org.tegro.yamp.data.account.AccountSchemas
import org.tegro.yamp.data.account.AccountVault
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** The Yandex accounts over their [AccountVault] (docs/credential-storage.md §2). */
class AuthRepositoryImpl internal constructor(
    private val context: Context,
    private val vault: AccountVault<UserAccount>
) : AuthRepository {

    @Inject
    constructor(context: Context) : this(context, yandexVault(context))

    private val removedAccounts = org.tegro.yamp.data.account.RemovedAccounts(context)
    override val removedAccountNames: StateFlow<Map<String, String>> get() = removedAccounts.names
    override fun rememberRemovedAccount(key: String, name: String) = removedAccounts.remember(key, name)
    override fun forgetRemovedAccount(key: String) = removedAccounts.forget(key)

    // Debug: test sign-out without losing credentials — the hidden records are stored like the accounts, their tokens sealed
    override val hiddenAccounts: StateFlow<List<UserAccount>> = vault.section(AccountSchemas.HIDDEN)

    override fun stashHiddenAccount(account: UserAccount): Unit = vault.atomic {
        vault.save(hiddenAccounts.value.filterNot { it.uid == account.uid } + account, AccountSchemas.HIDDEN)
    }

    override fun takeHiddenAccount(uid: String): UserAccount? = vault.atomic {
        hiddenAccounts.value.firstOrNull { it.uid == uid }
            ?.also { vault.save(hiddenAccounts.value.filterNot { it.uid == uid }, AccountSchemas.HIDDEN) }
    }

    /** The accounts in the order they were added: the stored order (the user's own order is AccountOrderStore's, D90). */
    override val allAccounts: StateFlow<List<UserAccount>> = vault.section()

    override val lockedAccounts: StateFlow<Map<AccountId, AccountLock>> get() = vault.locks

    override val listReadable: Boolean get() = vault.listReadable

    override fun saveToken(token: String): Boolean = vault.atomic { addProvisional(token) }

    private fun addProvisional(token: String): Boolean {
        if (token.isBlank()) return false
        val accounts = allAccounts.value
        accounts.firstOrNull { it.token == token }?.let { same ->
            // Signing in again with the very token that was rejected: a new sign-in, so the mark goes (D126)
            if (same.rejected) change(same.uid) { it.copy(rejected = false) }
            return true
        }
        // A provisional account until getAccountStatus() resolves the real UID and Name (adoptUid)
        val provisional = UserAccount(
            uid = "temp_${System.currentTimeMillis()}",
            login = "",
            displayName = context.getString(org.tegro.yamp.R.string.settings_account_no_plus),
            token = token
        )
        return vault.save(accounts + provisional)
    }

    override fun getAllAccounts(): List<UserAccount> = allAccounts.value

    override fun saveOrUpdateAccount(account: UserAccount): Unit = vault.atomic {
        if (account.token.isNotBlank()) store(account)
    }

    override fun adoptUid(resolved: UserAccount): Unit = vault.atomic {
        if (resolved.token.isNotBlank()) store(resolved)
    }

    /**
     * Writes [account] into the list and persists it. A provisional record that carried the same token goes: the account takes
     * its place when its uid is new, else the record of that uid (a re-sign-in) is updated where it stands.
     */
    private fun store(account: UserAccount) {
        val accounts = allAccounts.value.toMutableList()

        val provisionalIndex = accounts.indexOfFirst { it.token == account.token && it.uid != account.uid && !it.hasRealUid }
        val provisional = provisionalIndex.takeIf { it >= 0 }?.let { accounts.removeAt(it) }

        val existingIndex = accounts.indexOfFirst { it.uid == account.uid }
        if (existingIndex >= 0) {
            val old = accounts[existingIndex]
            accounts[existingIndex] = old.copy(
                login = account.login.ifBlank { old.login },
                displayName = account.displayName.ifBlank { old.displayName },
                token = account.token.ifBlank { old.token },
                avatarUrl = account.avatarUrl ?: old.avatarUrl,
                // The fresher word about Plus wins: an expired Plus clears, and a save that knows nothing
                // about Plus (a new token) does not take back what the server said
                hasPlus = if (account.plusCheckedAt >= old.plusCheckedAt) account.hasPlus else old.hasPlus,
                plusCheckedAt = maxOf(account.plusCheckedAt, old.plusCheckedAt),
                // A new token is a new sign-in: the mark goes
                rejected = old.rejected && account.token == old.token
            )
        } else {
            accounts.add(if (provisional != null) provisionalIndex else accounts.size, account)
        }

        vault.save(accounts)
    }

    override fun markRejected(uid: String, rejected: Boolean): Unit = vault.atomic {
        change(uid) { it.copy(rejected = rejected) }
    }

    override fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long): Unit = vault.atomic {
        change(uid) { if (checkedAt < it.plusCheckedAt) it else it.copy(hasPlus = hasPlus, plusCheckedAt = checkedAt) }
    }

    override fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean = vault.atomic {
        change(uid) {
            it.copy(
                login = login.ifBlank { it.login },
                displayName = displayName.ifBlank { it.displayName },
                avatarUrl = avatarUrl ?: it.avatarUrl
            )
        }
    }

    /** Rewrites one record; false when the account is not stored. */
    private fun change(uid: String, to: (UserAccount) -> UserAccount): Boolean {
        val accounts = allAccounts.value
        val old = accounts.firstOrNull { it.uid == uid } ?: return false
        val updated = to(old)
        if (updated != old) vault.save(accounts.map { if (it.uid == uid) updated else it })
        return true
    }

    override fun removeAccount(uid: String): UserAccount? = vault.atomic {
        val accounts = allAccounts.value
        accounts.firstOrNull { it.uid == uid }?.also { vault.save(accounts.filterNot { it.uid == uid }) }
    }

    override fun clearAllAccounts(): Unit = vault.atomic {
        vault.save(emptyList())
    }

    private companion object {
        fun yandexVault(context: Context): AccountVault<UserAccount> {
            val secure = org.tegro.yamp.data.security.KeystoreSecureStorage(context)
            return AccountVault(context, AccountSchemas.yandex(context, secure), secure)
        }
    }
}
