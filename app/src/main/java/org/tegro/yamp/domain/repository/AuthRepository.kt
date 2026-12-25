package org.tegro.yamp.domain.repository

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import kotlinx.coroutines.flow.StateFlow

/**
 * The signed-in Yandex accounts and their tokens (Phase 11, D114): a list, every account equal. There is no active, default
 * or "current" account here; whoever needs a token or a record names the account.
 */
interface AuthRepository {
    /**
     * A sign-in produced [token]: it is stored as a new account with a provisional uid (until the server names it, see
     * [adoptUid]). A token that is already stored changes nothing. False when it could not be stored: nothing changed.
     */
    fun saveToken(token: String): Boolean

    fun getAllAccounts(): List<UserAccount>

    /** Stores [account] as it is: a record of the same uid is replaced in place, a new one goes to the end of the list. */
    fun saveOrUpdateAccount(account: UserAccount)

    /**
     * The server has named an account that was stored under a provisional uid: [resolved] replaces that record (the one with
     * the same token) in place — or, when an account of that uid is stored already (a re-sign-in), updates that record and
     * drops the provisional one. Nothing else is touched.
     */
    fun adoptUid(resolved: UserAccount) = Unit

    /** The server's clear answer about Plus for [uid], kept when it is not older than the one known (D101). */
    fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) = Unit

    /**
     * A late profile answer for a stored account: blank fields keep what is known. False when the account is no longer
     * stored — the answer is then dropped (D101).
     */
    fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean = false
    fun removeAccount(uid: String): UserAccount?
    fun clearAllAccounts()

    val allAccounts: StateFlow<List<UserAccount>>

    /** The accounts that are signed in but have no usable token (docs/credential-storage.md §3). */
    val lockedAccounts: StateFlow<Map<AccountId, AccountLock>> get() = NoLockedAccounts

    /** False while the stored list cannot be read: nothing may be removed as belonging to "no account" then. */
    val listReadable: Boolean get() = true

    /** The service does (not) accept [uid]'s token; stored with the record. */
    fun markRejected(uid: String, rejected: Boolean) = Unit

    /**
     * Signed-out accounts whose queues are kept hidden (D62): account key (`AccountId.value`) → the name it had, so
     * the "Removed accounts" group still shows whose a queue is. Remembered at sign-out, forgotten at a sign-in again.
     */
    val removedAccountNames: StateFlow<Map<String, String>> get() = NoRemovedAccounts
    fun rememberRemovedAccount(key: String, name: String) = Unit
    fun forgetRemovedAccount(key: String) = Unit

    // Debug: test sign-out without losing credentials
    /**
     * Accounts hidden by the debug "Hide (test sign-out)": signed out for queues and UI exactly as a real sign-out
     * (D62), but their record — token included — is kept here, so "Unhide" can sign the same uid in again.
     */
    val hiddenAccounts: StateFlow<List<UserAccount>> get() = NoHiddenAccounts
    fun stashHiddenAccount(account: UserAccount) = Unit
    fun takeHiddenAccount(uid: String): UserAccount? = null

    /** The token of [account], read at request time (Phase 2a, D60) from its stored record; null when it is not signed in. */
    fun token(account: AccountId): String? = getAllAccounts().firstOrNull { it.accountId() == account }?.token?.takeIf { it.isNotEmpty() }
}

private val NoLockedAccounts: StateFlow<Map<AccountId, AccountLock>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
private val NoRemovedAccounts: StateFlow<Map<String, String>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
private val NoHiddenAccounts: StateFlow<List<UserAccount>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
