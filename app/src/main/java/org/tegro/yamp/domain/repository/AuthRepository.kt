package org.tegro.yamp.domain.repository

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AuthRepository {
    fun getToken(): String?
    fun saveToken(token: String)
    fun isAuthorized(): Flow<Boolean>
    fun clearToken()

    fun getActiveAccount(): UserAccount?
    fun getAllAccounts(): List<UserAccount>
    fun saveOrUpdateAccount(account: UserAccount)

    /**
     * The server has named an account that was stored under a provisional uid: [resolved] replaces that record (the one with
     * the same token). Unlike [saveOrUpdateAccount] it does not make the account the active one — it stays active only if the
     * provisional record was (a fresh sign-in), and no other account's last-used time is touched.
     */
    fun adoptUid(resolved: UserAccount) = Unit

    /**
     * The server's clear answer about Plus for [uid], kept when it is not older than the one known — and nothing else
     * touched: unlike [saveOrUpdateAccount] it does not make the account the active one (D101).
     */
    fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) = Unit

    /**
     * A late profile answer for a stored account: blank fields keep what is known, and the account is neither made
     * active nor touched in its last-used time (an answer that arrives after a switch must not switch back). False
     * when the account is no longer stored — the answer is then dropped (D101).
     */
    fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean = false
    fun switchAccount(uid: String): Boolean
    fun removeAccount(uid: String): UserAccount?
    fun clearAllAccounts()

    val activeAccount: StateFlow<UserAccount?>
    val allAccounts: StateFlow<List<UserAccount>>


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

    /**
     * The token of [account], read at request time (Phase 2a, D60). The active account's comes from [getToken],
     * exactly as before per-account clients existed; another signed-in account's from its stored record.
     */
    fun token(account: AccountId): String? {
        if (getActiveAccount()?.accountId() == account) return getToken()
        return getAllAccounts().firstOrNull { it.accountId() == account }?.token
    }
}

private val NoRemovedAccounts: StateFlow<Map<String, String>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
private val NoHiddenAccounts: StateFlow<List<UserAccount>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
