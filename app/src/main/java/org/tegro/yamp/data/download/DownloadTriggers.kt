package org.tegro.yamp.data.download

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What starts downloading work (docs/downloads.md, "What runs when"; user, 2026-12-09). There is no timer:
 *
 * | Trigger | Likes | Stopped / failed songs queued again | Items refreshed |
 * |---|---|---|---|
 * | [onStart], [onPull] | every account's | yes | yes |
 * | [likesChanged] | that account's only | no | no |
 * | [switchTurnedOn] | that account's, made | its likes' | no |
 * | a YAMP playlist edit ([followEdits]) | — | no | that account's playlists |
 *
 * A heart tap is [liked] of its account. The popup is for the user's taps only: none of these asks for one.
 */
@Singleton
class DownloadTriggers internal constructor(
    private val likes: LikedDownloads,
    private val items: ItemDownloads,
    private val index: DownloadIndex,
    private val editsOf: () -> Flow<AccountId>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    @Inject
    constructor(
        likes: LikedDownloads,
        items: ItemDownloads,
        index: DownloadIndex,
        registry: ProviderRegistry,
        auth: AuthRepository,
        jellyfin: JellyfinAccountStore
    ) : this(likes, items, index, {
        // Every signed-in account's `changes` tick: a playlist write of that account (5a-4)
        combine(auth.allAccounts, jellyfin.accounts) { yandex, others -> yandex.map { it.accountId() } + others.map { it.id } }
            .flatMapLatest { ids ->
                val providers = ids.mapNotNull(registry::provider)
                if (providers.isEmpty()) emptyFlow() else providers.map { provider -> provider.changes.drop(1).map { provider.account } }.merge()
            }
    })

    /** One sweep at a time: a pull while the start's sweep is still reading releases adds nothing. */
    private val sweeping = Mutex()

    /** App start (once per process): the missing songs of every item, the new likes of the accounts with the switch on. */
    fun onStart() {
        scope.launch { sweep() }
    }

    /** Pull-to-refresh: the same, also when nothing changed. */
    fun onPull() {
        scope.launch { sweep() }
    }

    private suspend fun sweep() {
        if (!sweeping.tryLock()) return
        try {
            index.awaitLoaded()
            items.requeue()
            likes.syncAll(LikesTrigger.START)
            items.refresh(requeue = true)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.w(TAG, "The sweep of the downloads failed", e)
        } finally {
            sweeping.unlock()
        }
    }

    /** [account]'s likes changed (a sync of its own, a heart): its fresh list reconciles its likes download; nothing else runs. */
    fun likesChanged(account: AccountId) {
        scope.launch {
            try {
                likes.likesChanged(account)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w(TAG, "Likes of $account not reconciled with its downloads", e)
            }
        }
    }

    /** [account] liked a song: it joins that account's likes download when the switch is on. Adds only: a heart's list may be partial. */
    fun liked(account: AccountId) {
        scope.launch {
            try {
                likes.syncLikes(account, LikesTrigger.CHANGED)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w(TAG, "A like of $account not queued", e)
            }
        }
    }

    /** [account]'s auto-download was switched on: its likes download is made and its songs queued. */
    fun switchTurnedOn(account: AccountId) {
        scope.launch {
            try {
                likes.syncLikes(account, LikesTrigger.TURNED_ON)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w(TAG, "Likes of $account not queued", e)
            }
        }
    }

    /**
     * A downloaded playlist follows YAMP's edits at once (user, 2026-12-07): the tick that follows a write names no playlist, so
     * every downloaded playlist of that account is read again (all-or-nothing). Nothing that was stopped is queued again.
     */
    @OptIn(FlowPreview::class)
    fun followEdits() {
        val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<AccountId>()
        editsOf()
            .onEach { pending += it }
            .debounce(EDIT_SETTLE_MS)
            .onEach {
                val batch = pending.toList().also { pending.clear() }
                batch.forEach { account ->
                    try {
                        items.refresh(account, Downloads.PLAYLIST, requeue = false)
                    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        Log.w(TAG, "The downloaded playlists of $account did not follow an edit", e)
                    }
                }
            }
            .launchIn(scope)
    }

    private companion object {
        const val TAG = "DownloadTriggers"
        const val EDIT_SETTLE_MS = 800L
    }
}
