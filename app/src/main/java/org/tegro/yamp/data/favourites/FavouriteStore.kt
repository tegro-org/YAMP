package org.tegro.yamp.data.favourites

import android.content.Context
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.cache.FavouriteDao
import org.tegro.yamp.data.cache.FavouriteItemEntity
import org.tegro.yamp.data.cache.ValueEntity
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What a queued change asks of the service. [DISLIKE] only for a Yandex track (it is "unlike, then dislike"). */
enum class Wanted { LIKE, UNLIKE, DISLIKE }

/** One row of the shared offline queue (docs/favourites.md §3): [item] of [kind] in [account], last change wins. */
data class PendingFavourite(val account: String, val kind: FavKind, val item: MediaRef, val wanted: Wanted, val queuedAt: Long)

/** A failure that means "no link": the change waits in the queue. Every other failure is the service's answer. */
val ProviderError.waitsForLink: Boolean get() = this is ProviderError.Network || this is ProviderError.Timeout

/**
 * The persistent part of favourites, shared by every provider (docs/favourites.md §2, §3): the mirror of an account's favourite
 * ids per kind (`favourite_items`) and the one offline queue (`pending_favourites`), both in the cache database. Pure storage and
 * the flush loop; what to send and how is the caller's.
 *
 * The queue of an account is guarded by one lock per account, held by [queue] and by [flush] (a flush holds it while it sends), so a
 * change made while a flush runs waits for it, as the Yandex queue always did; another account is not held up.
 */
@Singleton
class FavouriteStore(private val dao: FavouriteDao, private val clock: () -> Long = System::currentTimeMillis) {
    /** The app's own: the cache database's tables. */
    @Inject
    constructor(@dagger.hilt.android.qualifiers.ApplicationContext context: Context) : this(CacheDatabase.get(context).favourites())

    // The Hilt-built store and the one inside PlaylistCacheManager share the database, so they share the locks
    private fun lockOf(account: String): Mutex = locks.getOrPut(account) { Mutex() }

    // region The queue

    /** Queues [wanted] for [item]: the item's earlier word is replaced and the new one goes last. */
    suspend fun queue(account: String, kind: FavKind, item: MediaRef, wanted: Wanted) {
        require(wanted != Wanted.DISLIKE || kind == FavKind.TRACK) { "only a track can be disliked" }
        lockOf(account).withLock { dao.queue(account, kind.name, item.value, wanted.name, clock()) }
    }

    /** [account]'s queue, oldest first. Rows that cannot be read as a change (an unknown kind or ref) are left out. */
    suspend fun pending(account: String): List<PendingFavourite> = dao.pending(account).mapNotNull { row ->
        PendingFavourite(
            account = row.account,
            kind = FavKind.entries.firstOrNull { it.name == row.kind } ?: return@mapNotNull null,
            item = MediaRef.parse(row.itemRef) ?: return@mapNotNull null,
            wanted = Wanted.entries.firstOrNull { it.name == row.wanted } ?: return@mapNotNull null,
            queuedAt = row.queuedAt
        )
    }

    /** Every account that has something waiting. */
    suspend fun accountsWithPending(): List<String> = dao.pendingAccounts()

    /** Forgets what is waiting for [item] (a newer change that went through makes it stale). Not held up by a flush. */
    suspend fun dropPending(account: String, kind: FavKind, item: MediaRef) = dao.deletePending(account, kind.name, item.value)

    /**
     * Sends [account]'s queue of the given [kinds], oldest first, with [send], one at a time, and returns how many went through. The
     * answer decides: Ok removes the row; a failure that [waitsForLink] stops the flush and keeps this row and the rest; any other
     * failure is the service's refusal, the row is removed (sending it again will not help) and [onRefused] hears it.
     */
    suspend fun flush(
        account: String,
        kinds: Set<FavKind>,
        onRefused: suspend (PendingFavourite, ProviderError) -> Unit = { _, _ -> },
        send: suspend (PendingFavourite) -> Outcome<Unit>
    ): Int = lockOf(account).withLock {
        var sent = 0
        for (change in pending(account).filter { it.kind in kinds }) {
            when (val answer = send(change)) {
                is Outcome.Ok -> {
                    remove(change)
                    sent++
                }
                is Outcome.Err -> {
                    if (answer.error.waitsForLink) break
                    remove(change)
                    onRefused(change, answer.error)
                }
            }
        }
        sent
    }

    private suspend fun remove(change: PendingFavourite) =
        dao.deletePendingIf(change.account, change.kind.name, change.item.value, change.queuedAt)

    // endregion

    // region The mirror

    /** The mirrored favourites of [kind], newest first; empty for a kind never read (ask [isLoaded]). */
    suspend fun mirrored(account: String, kind: FavKind): List<MediaRef> =
        dao.items(account, kind.name).mapNotNull { MediaRef.parse(it.itemRef) }

    /** Replaces the mirror of [kind] with [items] (newest first, as the service lists them). */
    suspend fun replaceMirror(account: String, kind: FavKind, items: List<MediaRef>) {
        val base = clock()
        dao.replaceItems(account, kind.name, items.mapIndexed { i, ref -> FavouriteItemEntity(account, kind.name, ref.value, base - i) })
    }

    /** Whether the mirror of [kind] was ever read from the service: an empty mirror that was not is "not loaded", not "nothing". */
    suspend fun isLoaded(account: String, kind: FavKind): Boolean = dao.marker(account, loadedKey(kind)) != null

    /** [replaceMirror] and the mark that the service was read, in one go. */
    suspend fun replaceMirrorFromService(account: String, kind: FavKind, items: List<MediaRef>) {
        replaceMirror(account, kind, items)
        dao.putMarker(ValueEntity(account, loadedKey(kind), "1"))
    }

    /** One item came or went, at once (the heart that was just tapped, or taken back). */
    suspend fun mirrorItem(account: String, kind: FavKind, item: MediaRef, favourite: Boolean) {
        if (favourite) dao.putItem(FavouriteItemEntity(account, kind.name, item.value, clock())) else dao.deleteItem(account, kind.name, item.value)
    }

    // endregion

    /** Sign-out: the account's queue, mirror and "was read" marks go (a later sign-in starts from the server, not from what was left). */
    suspend fun forget(account: String) = lockOf(account).withLock { dao.forget(account) }

    private fun loadedKey(kind: FavKind) = "favourites_loaded:${kind.name}"

    private companion object {
        val locks = ConcurrentHashMap<String, Mutex>()
    }
}
