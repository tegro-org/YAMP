package org.tegro.yamp.data.account

import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.account.toProviderAccount
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.fitsQueueOf
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the app needs to know about accounts when no section and no queue names one (D115, D116; Phase 11 §3.3). Two named
 * rules, both derived from the queues and the account list; nothing is stored, there is no "current account":
 *  - [firstYandex]: the first signed-in Yandex account in the user's order (D90) — Search's account, stable;
 *  - [lastUsedYandex]: the active Yandex queue's account, else the account of the most recently updated Yandex queue, else the
 *    first in the user's order that the Plus gate allows — the wave's account while the active queue is not Yandex.
 * The rest are lookups ([accountOf], [nameOf], [signedInAnyProvider], [otherAccounts], [standInFor]).
 */
@Singleton
class AccountContext @Inject constructor(
    private val authRepository: AuthRepository,
    /** Null where only the account order matters (tests of the network layer). */
    private val queues: QueueManager? = null,
    /** The other providers' accounts (Jellyfin, D78); null in tests that only know Yandex. */
    private val jellyfin: org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore? = null,
    /** "This device" (D92): present while it has a source; null in tests without local files. */
    private val local: org.tegro.yamp.data.provider.local.LocalAccountStore? = null,
    /** The user's account order (D90), for "the first Yandex account"; null: the order they signed in. */
    private val signedInAccounts: SignedInAccounts? = null,
    /** Which Yandex accounts may play (D101); the last fallback skips the refused ones. */
    private val plusGate: PlusGate = PlusGate.None,
    /** Which accounts must sign in again (D126): none of them is picked for the user. */
    private val signInGate: SignInGate = SignInGate.None
) {
    /**
     * The first signed-in Yandex account in the user's order (D90, settled 2026-12-07): the one Search, its charts and the
     * downloads' first try use. Stable — it does not follow the queue. Null: no Yandex account.
     */
    fun firstYandex(): AccountId? = yandexInOrder().firstOrNull { !signInGate.locks(it) }

    /**
     * The Yandex account a start of Yandex music with no queue of its own goes to (§3.3 "My Wave" while the active queue is
     * not Yandex): [lastUsedYandexOf] over the manager's queues.
     */
    fun lastUsedYandex(): AccountId? = lastUsedYandexIn(queues?.queues?.value?.map { it.queue }.orEmpty())

    /**
     * [lastUsedYandex] over [stored] queues instead of the manager's list (which may not have arrived at a start), leaving
     * [without] out: the account that is just signing out.
     */
    fun lastUsedYandexIn(stored: List<PlayQueue>, without: AccountId? = null): AccountId? {
        val activeQueueAccount = queues?.active?.value?.queue?.account
        // The usual case, with nothing to order: the playing queue's own account
        signedIn(activeQueueAccount)?.takeIf { it != without && !signInGate.locks(it) }?.let { return it }
        val usable = yandexInOrder().filter { it != without && !signInGate.locks(it) }
        return lastUsedYandexOf(activeQueueAccount, usable, stored, plusGate.blocked.value)
    }

    /**
     * [lastUsedYandex] as a live value, for History's stand-in rows ([standInFor]) only: the Library has a section per account
     * and reads none of this. It follows the active queue and, with no Yandex queue active, the queue list and the account order.
     */
    val lastUsedYandexAccount: Flow<AccountId?> = combine(
        queues?.active ?: flowOf(null),
        authRepository.allAccounts,
        queues?.queues ?: flowOf(emptyList()),
        signedInAccounts?.accounts ?: flowOf(emptyList()),
        combine(plusGate.blocked, signInGate.locked) { blocked, locked -> blocked to locked }
    ) { active, accounts, summaries, ordered, (blocked, locked) ->
        val order = inUserOrder(accounts.map { it.accountId() }, ordered.map { it.id }).filter { it.value !in locked }
        lastUsedYandexOf(active?.queue?.account, order, summaries.map { it.queue }, blocked)
    }.distinctUntilChanged()

    /** The signed-in Yandex accounts in the user's order (D90); the order they signed in until it is set. */
    fun yandexInOrder(): List<AccountId> {
        val all = authRepository.getAllAccounts().map { it.accountId() }
        return inUserOrder(all, signedInAccounts?.current()?.map { it.id }.orEmpty())
    }

    /**
     * [account] (`AccountId.value`) is signed in with any provider — what decides whether a queue is hidden as a
     * removed account's (D62). [signedIn] stays Yandex-only: it picks the context for Yandex's Home, likes and wave.
     */
    fun signedInAnyProvider(account: String?): Boolean =
        signedIn(account) != null || (account != null && jellyfin?.accounts?.value?.any { it.id.value == account } == true) ||
            (account == LOCAL_KEY && local?.present?.value == true)

    /**
     * The signed-in account a track belongs to (D84): for a Jellyfin track the first signed-in account on its server
     * (refs name the server, D78), for a local file "This device" while it exists (D92), for a Yandex one null — the
     * queue's account plays it (D56).
     */
    fun accountOf(track: org.tegro.yamp.domain.queue.TrackRef): AccountId? =
        org.tegro.yamp.domain.queue.MediaRef.parse(track.value)?.let(::accountOf)

    /** The same rule for a plain ref (an album's artist ref, a search result): local → This device, Jellyfin → its server's account, Yandex → null. */
    fun accountOf(ref: org.tegro.yamp.domain.queue.MediaRef): AccountId? {
        if (ref.providerType == org.tegro.yamp.domain.account.Provider.LOCAL.key) return AccountId.local().takeIf { local?.present?.value == true }
        if (ref.providerType != org.tegro.yamp.domain.account.Provider.JELLYFIN.key) return null
        return jellyfin?.accounts?.value?.firstOrNull { it.serverId == ref.instance }?.id
    }

    /**
     * The account a History row stands for (Phase 11 step 0, D84): the one it [recorded] while that is signed in and
     * can hold [track], else the track's own provider account, else — a Yandex track — the last used one. Null: no
     * signed-in account can take the track. The row's heart and menu and a tap on it use the same answer.
     */
    fun standInFor(track: org.tegro.yamp.domain.queue.TrackRef, recorded: AccountId?): AccountId? =
        recorded?.takeIf { signedInAnyProvider(it.value) && track.fitsQueueOf(it) }
            ?: accountOf(track)
            ?: lastUsedYandex()?.takeIf { track.fitsQueueOf(it) }

    /**
     * The signed-in accounts of the other services — Jellyfin's in sign-in order, then "This device" — with the name
     * their default queue gets (D83): what playback falls back to when no Yandex account stays (D62).
     */
    fun otherAccounts(): List<Pair<AccountId, String>> =
        jellyfin?.accounts?.value.orEmpty().map { it.id to it.serverName.ifBlank { "Jellyfin" } } +
            listOfNotNull(local?.account()?.let { it.id to it.displayName })

    /** What the pages and the queue list call [account]: a Yandex account's name, a Jellyfin account's "user · server"; null when it is not signed in. */
    fun nameOf(account: AccountId): String? =
        authRepository.getAllAccounts().firstOrNull { it.accountId() == account }?.toProviderAccount()?.displayName
            ?: jellyfin?.accounts?.value?.firstOrNull { it.id == account }?.toProviderAccount()?.displayName
            ?: local?.account()?.takeIf { it.id == account }?.displayName

    /** [account] when it is a signed-in account; a queue of a signed-out one gives no context (D62). */
    fun signedIn(account: String?): AccountId? =
        account?.let { key -> authRepository.getAllAccounts().firstOrNull { it.accountId().value == key }?.accountId() }
}

private val LOCAL_KEY = AccountId.local().value

/**
 * The last used Yandex account on plain values (Phase 11 §3.3). [signedInYandex] is every signed-in Yandex account in the user's order:
 *  1. the active queue's account while it is one of them;
 *  2. else the account of the most recently updated queue of one of them (`updatedAt`: playing and editing bump it; a
 *     tie goes to the account earlier in the order);
 *  3. else the first of them that is not in [blocked] (no Plus, D101);
 *  4. else none.
 */
internal fun lastUsedYandexOf(
    activeQueueAccount: String?,
    signedInYandex: List<AccountId>,
    queues: List<PlayQueue>,
    blocked: Set<String>
): AccountId? {
    signedInYandex.firstOrNull { it.value == activeQueueAccount }?.let { return it }
    val rank = signedInYandex.withIndex().associate { (index, account) -> account.value to index }
    val rankOf = { queue: PlayQueue -> queue.account?.let(rank::get) }
    return queues.filter { rankOf(it) != null }
        .maxWithOrNull(compareBy<PlayQueue> { it.updatedAt }.thenByDescending { rankOf(it) })
        ?.let { queue -> signedInYandex[rankOf(queue)!!] }
        ?: signedInYandex.firstOrNull { it.value !in blocked }
}

/** [all] signed-in accounts as [ordered] (the user's order, D90) lists them; any it does not know follow, in the order given. */
internal fun inUserOrder(all: List<AccountId>, ordered: List<AccountId>): List<AccountId> =
    ordered.filter { it in all } + all.filter { it !in ordered }
