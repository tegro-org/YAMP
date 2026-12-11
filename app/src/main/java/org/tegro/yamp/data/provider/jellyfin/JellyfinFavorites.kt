package org.tegro.yamp.data.provider.jellyfin

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.favourites.FavouriteSource
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.data.favourites.FavouriteSync
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.map
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.jellyfin.JellyfinFavourites

/**
 * A Jellyfin account's [Favorites] (docs/favourites.md §2–§4): the server's read and write ([JellyfinFavourites], by version) under the
 * app's [FavouriteSync] — the mirror in the cache database, the optimistic heart, the shared offline queue and the revert of a refusal.
 * The sync is registered in [FavouriteSyncs] so that a flush (first good link, start) and the refusals reach every account.
 *
 * The sync holds all four kinds whatever the server's version: reading is allowed everywhere (the keep rule of the downloads needs the
 * favourite tracks even where the app cannot write them) and the write goes through [JellyfinFavourites.write], which refuses a kind
 * outside [supports]. A heart is shown only for a kind in [supports].
 *
 * The favourite tracks as tracks (the Favourites page's rows): [likedTracks] is the tracks this process knows, newest first, shown
 * as far as the mirror says they are favourites, so a heart or an unheart changes the list at once and a refused one comes back.
 */
class JellyfinFavorites(
    account: AccountId,
    private val service: JellyfinFavourites,
    store: FavouriteStore,
    syncs: FavouriteSyncs,
    io: CoroutineDispatcher = syncs.io,
    private val clock: () -> Long = System::currentTimeMillis
) : Favorites {
    /** The tracks of the last read of the server's favourites, until [refresh] takes them (a read of refs only would lose the details). */
    @Volatile
    private var lastRead: List<Track>? = null

    @Volatile
    private var lastReadAt = Long.MIN_VALUE

    private val source = object : FavouriteSource {
        override suspend fun read(kind: FavKind): Outcome<List<MediaRef>> =
            if (kind == FavKind.TRACK) service.tracks(fresh = true).map { tracks -> tracks.also { lastRead = it }.map { it.ref.ref } }
            else service.read(kind)

        override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = service.write(item, kind, on)
    }

    internal val sync = FavouriteSync(
        account, source, store, io, FavKind.entries.toSet(),
        onRefusal = syncs::refused,
        onChange = service::changed
    ).also(syncs::register)

    /** Every track seen as a favourite or hearted in this process, newest first; null until something put them here. */
    private val known = MutableStateFlow<List<Track>?>(null)
    private val knownLock = Mutex()

    override val supports: Set<FavKind> get() = service.supports

    override val unavailableReason: FavUnavailableReason? get() = service.unavailableReason

    override val likedIds: Flow<Set<TrackRef>> =
        sync.favouriteIds(FavKind.TRACK).map { refs -> refs.mapTo(HashSet()) { TrackRef(it.value) } }

    override val likedTracks: Flow<List<Track>> =
        combine(known.filterNotNull(), sync.favouriteIds(FavKind.TRACK)) { tracks, ids -> tracks.filter { it.ref.ref in ids } }

    override suspend fun isLoaded(): Boolean = sync.isLoaded(FavKind.TRACK)

    /**
     * Reads the favourite tracks from the server unless that was done within [maxAgeMs] (and the mirror was ever read); the queue goes
     * out first. True when the set of favourites changed.
     */
    override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> {
        if (maxAgeMs > 0L && sync.isLoaded(FavKind.TRACK) && clock() - lastReadAt < maxAgeMs) return Outcome.Ok(false)
        lastRead = null
        val read = sync.refresh(FavKind.TRACK)
        if (read is Outcome.Ok) {
            lastReadAt = clock()
            lastRead?.let { fresh -> remember(fresh) }
        }
        return read
    }

    /**
     * The gate is [JellyfinFavourites.write]'s: a kind outside [supports] goes through the sync and comes back refused (the heart
     * returns and the refusal is said, once, by the syncs' channel) — never a silent no-op.
     */
    override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> {
        if (FavKind.TRACK in supports) {
            // The list the page shows needs this track's details whichever way the heart goes
            if (known.value == null) (service.tracks(fresh = false) as? Outcome.Ok)?.let { remember(it.value) }
            if (liked) remember(listOf(track))
        }
        return sync.set(track.ref.ref, FavKind.TRACK, liked)
    }

    override fun favouriteIds(kind: FavKind): Flow<Set<MediaRef>> = sync.favouriteIds(kind)

    override suspend fun favourites(kind: FavKind): Outcome<List<MediaRef>> = service.read(kind)

    override suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = sync.set(item, kind, on)

    /** Puts [tracks] in front of what is known: a track already known moves up to its new place, the known ones not named stay behind. */
    private suspend fun remember(tracks: List<Track>) = knownLock.withLock {
        val listed = tracks.mapTo(HashSet()) { it.ref }
        known.value = tracks + known.value.orEmpty().filter { it.ref !in listed }
    }
}
