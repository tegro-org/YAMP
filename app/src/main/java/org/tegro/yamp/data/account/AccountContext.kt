package org.tegro.yamp.data.account

import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.account.toProviderAccount
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Inject
import javax.inject.Singleton

/** Queue ownership and membership. A catalogue ref is not an account, even on a single server. */
@Singleton
class AccountContext @Inject constructor(
    private val authRepository: AuthRepository,
    private val queues: QueueManager? = null,
    /** The other providers' accounts (Jellyfin, D78); null in tests that only know Yandex. */
    private val jellyfin: org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore? = null,
    /** "This device" (D92): present while it has a source; null in tests without local files. */
    private val local: org.tegro.yamp.data.provider.local.LocalAccountStore? = null
) {
    fun queueOwner(): AccountId? = queues?.active?.value?.queue?.account?.takeIf(::signedInAnyProvider)?.let(::AccountId)

    /** Membership decides whether the owner's queue is visible. */
    fun signedInAnyProvider(account: String?): Boolean =
        signedIn(account) != null || (account != null && jellyfin?.accounts?.value?.any { it.id.value == account } == true) ||
            (account == LOCAL_KEY && local?.present?.value == true)

    /** Non-Yandex entry queue names. */
    fun otherAccounts(): List<Pair<AccountId, String>> =
        jellyfin?.accounts?.value.orEmpty().map { it.id to it.serverName.ifBlank { "Jellyfin" } } +
            listOfNotNull(local?.account()?.let { it.id to it.displayName })

    /** What the pages and the queue list call [account]: a Yandex account's name, a Jellyfin account's "user · server"; null when it is not signed in. */
    fun nameOf(account: AccountId): String? =
        authRepository.getAllAccounts().firstOrNull { it.accountId() == account }?.toProviderAccount()?.displayName
            ?: jellyfin?.accounts?.value?.firstOrNull { it.id == account }?.toProviderAccount()?.displayName
            ?: local?.account()?.takeIf { it.id == account }?.displayName

    /** Yandex membership only. */
    fun signedIn(account: String?): AccountId? =
        account?.let { key -> authRepository.getAllAccounts().firstOrNull { it.hasRealUid && it.accountId().value == key }?.accountId() }
}

private val LOCAL_KEY = AccountId.local().value
