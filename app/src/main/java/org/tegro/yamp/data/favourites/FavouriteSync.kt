package org.tegro.yamp.data.favourites

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a provider gives a [FavouriteSync]: the raw read and write of favourites on its service, in the terms of [Outcome]. The
 * sync adds everything else (the heart's state, the queue, the revert). [read] lists the refs of [kind] newest first; a failure that
 * [waitsForLink] means "no connection", any other is an answer of the service.
 */
interface FavouriteSource {
    suspend fun read(kind: FavKind): Outcome<List<MediaRef>>

    suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit>
}

/**
 * Favourites of one account that has no likes cache of its own (docs/favourites.md §2, §3): the mirror of its favourite ids per kind,
 * the optimistic state, the shared offline queue ([FavouriteStore]) and the revert of a refused change, written once for every provider.
 * A Yandex track keeps `LibraryRepository`'s likes and only shares the queue.
 *
 * What a heart shows ([favouriteIds]) is the mirror with every change made since applied at once. A change: the heart flips; the
 * service is asked; a link that is down keeps the change in the queue (the heart stays); an answer of the service other than Ok puts
 * that one item back and says why to [onRefusal]. The last change about an item wins, in the queue and on the screen.
 *
 * Everything that touches storage or the service runs on [io] (the app passes its serial IO dispatcher), never on the caller's thread.
 */
class FavouriteSync(
    val account: AccountId,
    private val source: FavouriteSource,
    private val store: FavouriteStore,
    private val io: CoroutineDispatcher,
    /** The kinds this sync holds: [source] is asked and written for these only. */
    val kinds: Set<FavKind>,
    /** A change the service refused (the heart went back): the screens say why. */
    private val onRefusal: (ProviderError) -> Unit = {},
    /** Ticks after a favourite write or a flush that went through: the account's `MusicProvider.changes`. */
    private val onChange: () -> Unit = {}
) {
    private val key = account.value
    private val shown = MutableStateFlow<Map<FavKind, Set<MediaRef>>>(emptyMap())
    private val hydrated = ConcurrentHashMap.newKeySet<FavKind>()
    private val hydrateLock = Mutex()

    /** Changes go out one at a time in the order they were made; a flush waits its turn too. */
    private val sendLock = Mutex()

    /** What [set] came to. */
    private sealed interface Sent {
        data object Done : Sent
        data object Queued : Sent
        data class Refused(val error: ProviderError) : Sent
    }

    /** The favourites of [kind], live: what the heart of any row shows. The mirror in storage comes first, without a request. */
    fun favouriteIds(kind: FavKind): Flow<Set<MediaRef>> =
        shown.onStart { withContext(io) { hydrate(kind) } }.map { it[kind].orEmpty() }.distinctUntilChanged()

    /** Whether the mirror of [kind] was ever read from the service: an empty set that was not is "not loaded", not "nothing". */
    suspend fun isLoaded(kind: FavKind): Boolean = withContext(io) { store.isLoaded(key, kind) }

    /** Puts the mirror of [kind] from storage on screen, once; a storage error is logged and tried again next time. */
    private suspend fun hydrate(kind: FavKind) {
        hydrateLock.withLock {
            if (kind in hydrated) return
            try {
                val rows = store.mirrored(key, kind).toSet()
                shown.update { it + (kind to (it[kind].orEmpty() + rows)) }
                hydrated += kind
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.e(TAG, "Favourites of $key not read from the cache", e)
            }
        }
    }

    /**
     * Favourites or un-favourites [item]. Ok when the change stands (sent, or kept to be sent later); the error when the service
     * refused it, after the heart went back. A kind this sync does not hold answers [ProviderError.Unsupported].
     */
    suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
        if (kind !in kinds) return Outcome.Err(ProviderError.Unsupported(kind))
        withContext(io) { hydrate(kind) }
        var was = false
        shown.update { all ->
            val set = all[kind].orEmpty()
            was = item in set
            all + (kind to if (on) set + item else set - item)
        }
        val sent = withContext(io) {
            sendLock.withLock {
                try {
                    store.mirrorItem(key, kind, item, on)
                    when (val answered = source.write(item, kind, on)) {
                        is Outcome.Ok -> {
                            // Whatever was waiting for this item is older than this change
                            store.dropPending(key, kind, item)
                            Sent.Done
                        }
                        is Outcome.Err -> if (answered.error.waitsForLink) {
                            store.queue(key, kind, item, if (on) Wanted.LIKE else Wanted.UNLIKE)
                            Sent.Queued
                        } else {
                            revert(item, kind, was)
                            Sent.Refused(answered.error)
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    Log.e(TAG, "Favourite change failed for $item", e)
                    revert(item, kind, was)
                    Sent.Refused(ProviderError.Unknown(e.message))
                }
            }
        }
        return when (sent) {
            Sent.Done -> {
                onChange()
                Outcome.Ok(Unit)
            }
            Sent.Queued -> Outcome.Ok(Unit)
            is Sent.Refused -> {
                onRefusal(sent.error)
                Outcome.Err(sent.error)
            }
        }
    }

    private suspend fun revert(item: MediaRef, kind: FavKind, was: Boolean) {
        shown.update { all -> all + (kind to all[kind].orEmpty().let { if (was) it + item else it - item }) }
        runCatching { store.mirrorItem(key, kind, item, was) }
    }

    /**
     * Sends what was changed without a connection, oldest first, for [kinds]: a link still down stops it and keeps the rest; a
     * refusal puts that one item back, drops it from the queue and is said to [onRefusal]. True when something went through.
     */
    suspend fun flush(): Boolean = withContext(io) {
        val sent = sendLock.withLock {
            store.flush(
                key, kinds,
                onRefused = { change, error ->
                    Log.w(TAG, "Saved favourite refused for ${change.item}: $error")
                    revert(change.item, change.kind, was = change.wanted != Wanted.LIKE)
                    onRefusal(error)
                }
            ) { change -> source.write(change.item, change.kind, change.wanted == Wanted.LIKE) }
        }
        if (sent > 0) onChange()
        sent > 0
    }

    /**
     * Reads the favourites of [kind] from the service into the mirror (after the queue went out, or the read would take it back).
     * The changes still waiting stay on top of what the service said. True when the set changed.
     */
    suspend fun refresh(kind: FavKind): Outcome<Boolean> {
        if (kind !in kinds) return Outcome.Err(ProviderError.Unsupported(kind))
        return withContext(io) {
            flush()
            when (val read = source.read(kind)) {
                is Outcome.Err -> read
                is Outcome.Ok -> Outcome.Ok(take(kind, read.value).changed)
            }
        }
    }

    /** What [adopt] settled on: the favourites now, newest first, and whether the set changed. */
    class Adopted(val items: List<MediaRef>, val changed: Boolean)

    /**
     * Takes a list of [kind] the provider read from the service by another way than [source] (a page that needed the whole items
     * anyway) as the new mirror, as [refresh] does with its own read. The queue should have gone out first ([flush]). The changes
     * still waiting stay on top of what the service said; the answer is what the heart shows now.
     */
    suspend fun adopt(kind: FavKind, read: List<MediaRef>): Adopted {
        require(kind in kinds) { "$kind is not held by this sync" }
        return withContext(io) { take(kind, read) }
    }

    private suspend fun take(kind: FavKind, read: List<MediaRef>): Adopted = sendLock.withLock {
        hydrate(kind)
        val waiting = store.pending(key).filter { it.kind == kind }
        val liked = waiting.filter { it.wanted == Wanted.LIKE }.map { it.item }
        val dropped = waiting.filter { it.wanted != Wanted.LIKE }.map { it.item }.toSet()
        val ordered = liked.reversed() + read.filter { it !in liked && it !in dropped }
        val before = shown.value[kind].orEmpty()
        store.replaceMirrorFromService(key, kind, ordered)
        shown.update { it + (kind to ordered.toSet()) }
        Adopted(ordered, before != ordered.toSet())
    }

    private companion object {
        const val TAG = "FavouriteSync"
    }
}

/**
 * The [FavouriteSync] of every account that has one (a provider registers its own when it is made), and what they share: the channel
 * of refusals the screens already listen to (`TrackReactions.refusals`) and the flush for every account.
 */
@Singleton
class FavouriteSyncs @Inject constructor() {
    private val syncs = ConcurrentHashMap<AccountId, FavouriteSync>()

    /** The one serial dispatcher of favourite storage and requests (a sync's [FavouriteSync.set] and flush wait for each other anyway). */
    val io: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)

    private val _refusals = MutableSharedFlow<ProviderError>(extraBufferCapacity = 4)

    /** A change the service refused, from any account's sync. */
    val refusals: SharedFlow<ProviderError> = _refusals.asSharedFlow()

    fun register(sync: FavouriteSync) {
        syncs[sync.account] = sync
    }

    fun unregister(account: AccountId) {
        syncs.remove(account)
    }

    fun of(account: AccountId): FavouriteSync? = syncs[account]

    /** What a sync of any account says about a refusal: pass it as [FavouriteSync]'s `onRefusal`. */
    fun refused(error: ProviderError) {
        _refusals.tryEmit(error)
    }

    /** Flushes every account's queue (the first good link); one account's trouble does not stop the others. */
    suspend fun flushAll() {
        for (sync in syncs.values) {
            try {
                sync.flush()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w("FavouriteSyncs", "Saved favourites of ${sync.account} stay for the next time", e)
            }
        }
    }

    /**
     * Reads every account's favourites again, after its queue went out (app start, a pull). With [onlyUnloaded] only the kinds whose
     * mirror was never read from the service (the link came back after an offline start). A link that is down stops that account's
     * kinds; one account's trouble does not stop the others.
     */
    suspend fun refreshAll(onlyUnloaded: Boolean = false) {
        for (sync in syncs.values) {
            try {
                refreshKinds(sync, onlyUnloaded)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w("FavouriteSyncs", "Favourites of ${sync.account} not read", e)
            }
        }
    }

    private suspend fun refreshKinds(sync: FavouriteSync, onlyUnloaded: Boolean) {
        for (kind in FavKind.entries.filter { it in sync.kinds }) {
            if (onlyUnloaded && sync.isLoaded(kind)) continue
            val read = sync.refresh(kind)
            if (read is Outcome.Err && read.error.waitsForLink) return
        }
    }
}
