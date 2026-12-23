package org.tegro.yamp.domain.repository

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

interface AuthRepository {
    fun saveToken(token: String)
    /** After explicit confirmation on an unreadable provider directory. */
    fun recoverToken(token: String): Boolean
    fun isAuthorized(): Flow<Boolean> = allAccounts.map { it.any { user -> user.token.isNotBlank() } }.distinctUntilChanged()
    val allAccounts: StateFlow<List<UserAccount>>
    fun getAllAccounts(): List<UserAccount> = allAccounts.value
    /** False when the saved directory could not be read. Never reconcile or overwrite it as an empty list. */
    val accountsReadable: Boolean get() = true
    fun saveOrUpdateAccount(account: UserAccount): Boolean

    /** The server's clear answer about Plus for [uid], kept when it is not older than the one known. */
    fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) = Unit

    /** A late profile answer: blank fields keep what is known. False when the account is no longer stored. */
    fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean = false
    fun removeAccount(uid: String): UserAccount?
    fun clearAllAccounts()

    /** Identity of this login, stable through profile updates but not sign-out and re-login. */
    fun session(account: AccountId): Any? = getAllAccounts().firstOrNull { it.accountId() == account }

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
    fun removeAccounts(uids: Set<String>, keepCredentials: Boolean): Boolean
    fun restoreHiddenAccount(uid: String): Boolean

    fun token(account: AccountId): String? =
        getAllAccounts().firstOrNull { it.accountId() == account }?.token?.takeIf { it.isNotBlank() }
}

private val NoRemovedAccounts: StateFlow<Map<String, String>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
private val NoHiddenAccounts: StateFlow<List<UserAccount>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
