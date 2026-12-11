package org.tegro.yamp.data.provider.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.provider.local.db.FavouriteAlbumEntity
import org.tegro.yamp.data.provider.local.db.FavouriteArtistEntity
import org.tegro.yamp.data.provider.local.db.FavouriteEntity
import org.tegro.yamp.data.provider.local.db.LibraryTrackRow
import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.gated
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.local.AlbumGrouping
import org.tegro.yamp.provider.local.LocalRefs
import kotlin.coroutines.cancellation.CancellationException

/**
 * The favourite tracks, albums and artists of the device in `local.db` (docs/favourites.md §6): user data, kept by a rescan.
 * Blocking on purpose — [LocalFavorites] and [LocalLibrary] call it off the main thread. Every write is one transaction and
 * is idempotent (a favourite already there keeps its time; clearing one that is not there does nothing), so a tap twice or a
 * write that did not change anything leaves the tables, and Room's invalidation tracker, alone.
 *
 * What a row names is told by the [IndexSnapshot] of the moment: a track by its ref after the same-volume moves, an album by its
 * key (re-matched when its folder moved, [IndexSnapshot.followAlbum]), an artist by its normalised name. A new favourite
 * stores the CURRENT ref / key, never an alias.
 */
class LocalFavouriteTables(private val db: LocalDatabase, private val now: () -> Long = System::currentTimeMillis) {
    private val dao get() = db.favourites()

    fun tracks(): List<FavouriteEntity> = dao.tracks()

    fun albums(): List<FavouriteAlbumEntity> = dao.albums()

    fun artists(): List<FavouriteArtistEntity> = dao.artists()

    /**
     * What a track heart shows: every favourite row after the move aliases. Read from the two small tables alone, without the
     * index snapshot, so a heart (or the always-on set of the app) never makes a scan's changes rebuild the index.
     */
    fun trackRefs(): Set<MediaRef> = db.runInTransaction<Set<MediaRef>> {
        val moves = db.library().moves().associate { it.oldRef to it.newRef }
        dao.tracks().mapNotNullTo(LinkedHashSet()) { MediaRef.parse(moves[it.ref] ?: it.ref) }
    }

    /** Favourites or clears the local track [ref]; every stored row that names the same file (an old alias) goes with a clear. */
    fun setTrack(ref: MediaRef, on: Boolean, s: IndexSnapshot): Outcome<Unit> {
        if (on && !isLocalTrack(ref)) return Outcome.Err(ProviderError.NotFound)
        val target = s.follow(ref.value)
        return db.runInTransaction<Outcome<Unit>> {
            val same = dao.tracks().filter { s.follow(it.ref) == target }.map { it.ref }
            if (on) {
                if (same.isEmpty()) dao.insert(FavouriteEntity(target, now()))
            } else if (same.isNotEmpty()) {
                same.chunked(SQL_CHUNK).forEach(dao::delete)
            }
            Outcome.Ok(Unit)
        }
    }

    /** Favourites the album [ref] names (it must be in the index) or clears it, a hidden row of that album included. */
    fun setAlbum(ref: MediaRef, on: Boolean, s: IndexSnapshot): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        val rows = dao.albums()
        if (on) {
            val album = s.albumsByRef[ref.value] ?: return@runInTransaction Outcome.Err(ProviderError.NotFound)
            if (rows.none { s.followAlbum(it) == album.key }) {
                dao.insertAlbum(FavouriteAlbumEntity(album.key, album.title, IndexSnapshot.artistsText(album), now()))
            }
        } else {
            val gone = rows.filter { LocalRefs.album(it.albumKey) == ref || s.followAlbum(it)?.let(LocalRefs::album) == ref }.map { it.albumKey }
            if (gone.isNotEmpty()) gone.chunked(SQL_CHUNK).forEach(dao::deleteAlbums)
        }
        Outcome.Ok(Unit)
    }

    /** Favourites the artist [ref] names (it must be in the index) or clears it; stored by the normalised name. */
    fun setArtist(ref: MediaRef, on: Boolean, s: IndexSnapshot): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        if (on) {
            val artist = s.artistsByRef[ref.value] ?: return@runInTransaction Outcome.Err(ProviderError.NotFound)
            dao.insertArtist(FavouriteArtistEntity(AlbumGrouping.normalize(artist.name), artist.name, now()))
        } else {
            val gone = dao.artists().filter { LocalRefs.artist(it.nameKey) == ref }.map { it.nameKey }
            if (gone.isNotEmpty()) gone.chunked(SQL_CHUNK).forEach(dao::deleteArtists)
        }
        Outcome.Ok(Unit)
    }

    /**
     * A favourite album whose `dir|…` key is gone but whose album was found again ([IndexSnapshot.followAlbum]: unique by title and
     * album artist on the volume) gets the new key, keeping its time; when the new key is a favourite already the old row just
     * goes. A row that cannot be matched is left as it is (hidden by every read, never deleted). Returns how many were re-keyed.
     */
    fun rewriteMovedAlbums(s: IndexSnapshot): Int = db.runInTransaction<Int> {
        var rewritten = 0
        for (row in dao.albums()) {
            val key = s.followAlbum(row) ?: continue
            if (key == row.albumKey) continue
            val album = s.albumsByKey.getValue(key)
            dao.deleteAlbums(listOf(row.albumKey))
            dao.insertAlbum(FavouriteAlbumEntity(key, album.title, IndexSnapshot.artistsText(album), row.addedAt))
            rewritten++
        }
        rewritten
    }

    private fun isLocalTrack(ref: MediaRef) = ref.kind == MediaRef.KIND_TRACK && LocalRefs.path(ref) != null

    private companion object {
        /** SQLite's 999-variable limit on old devices. */
        const val SQL_CHUNK = 500
    }
}

/**
 * "This device" favourites (docs/favourites.md §6): all four kinds, written straight into `local.db` — no queue, no mirror,
 * no network, so it never waits and never reverts; its tables are the source of truth ([LocalFavouriteTables], the playlists'
 * flag in [LocalPlaylists]). A write is a value: a database failure is a [ProviderError.Unknown], an item that is not in
 * the index a [ProviderError.NotFound], never an exception. Every write ticks [LocalLibrary.version] (the provider's `changes`)
 * through Room's invalidation tracker, so open pages and every heart reload; a write that changes nothing does not.
 *
 * The sets are live: they are read again at every tick of the version (a heart, a scan, a move) and emit only when they
 * changed. A favourite whose item is gone (a deleted file or album, a moved folder that cannot be told apart) is not shown:
 * hidden, never deleted, as the favourite tracks always were; the heart set of tracks is read from the user tables alone (no
 * index read per tick) and so also names a gone file, which no row shows. [toTracks] makes the domain tracks of index rows (the provider's).
 */
class LocalFavorites(
    private val index: LocalLibrary,
    private val toTracks: (IndexSnapshot, List<LibraryTrackRow>) -> List<Track>
) : Favorites {
    override val supports: Set<FavKind> = FavKind.entries.toSet()

    override val unavailableReason: FavUnavailableReason? = null

    override val likedIds: Flow<Set<TrackRef>> = favouriteIds(FavKind.TRACK).map { refs -> refs.mapTo(HashSet()) { TrackRef(it.value) } }

    override val likedTracks: Flow<List<Track>> = live { toTracks(it, it.likedTracks(index.favourites.tracks())) }

    // The rows are the device's own: there is nothing to read from a service
    override suspend fun isLoaded(): Boolean = true

    override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)

    override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = set(track.ref.ref, FavKind.TRACK, liked)

    override fun favouriteIds(kind: FavKind): Flow<Set<MediaRef>> =
        if (kind == FavKind.TRACK) tick { index.favourites.trackRefs() } else live { s -> idsOf(s, kind) }

    override suspend fun favourites(kind: FavKind): Outcome<List<MediaRef>> = gated(kind) {
        Outcome.Ok(withContext(Dispatchers.IO) { refsOf(index.snapshot(), kind) })
    }

    // The provider boundary: whatever the database throws stops here and becomes an error value (D73)
    @Suppress("TooGenericExceptionCaught")
    override suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = gated(kind) {
        val s = index.snapshot()
        withContext(Dispatchers.IO) {
            try {
                when (kind) {
                    FavKind.TRACK -> index.favourites.setTrack(item, on, s)
                    FavKind.ALBUM -> index.favourites.setAlbum(item, on, s)
                    FavKind.ARTIST -> index.favourites.setArtist(item, on, s)
                    FavKind.PLAYLIST -> LocalRefs.playlistId(item)?.let { index.playlists.setFavourite(it, on) } ?: Outcome.Err(ProviderError.NotFound)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome.Err(ProviderError.Unknown(e.message))
            }
        }
    }

    /** The set of [kind] as a heart reads it: the refs of the items the rows name now (a hidden row is not in it). */
    private fun idsOf(s: IndexSnapshot, kind: FavKind): Set<MediaRef> = refsOf(s, kind).toCollection(LinkedHashSet())

    /** The refs of [kind], the newest favourite first; blocking (the tables are read here). */
    private fun refsOf(s: IndexSnapshot, kind: FavKind): List<MediaRef> = when (kind) {
        FavKind.TRACK -> s.likedTracks(index.favourites.tracks()).mapNotNull { MediaRef.parse(it.ref) }
        FavKind.ALBUM -> s.likedAlbums(index.favourites.albums()).map { it.ref }
        FavKind.ARTIST -> s.likedArtists(index.favourites.artists()).map { it.ref }
        FavKind.PLAYLIST -> index.playlists.favouriteIds().map(LocalRefs::playlist)
    }

    /** [read] with the index snapshot, now and again at every tick of the library's version; see [tick]. */
    private fun <T> live(read: (IndexSnapshot) -> T): Flow<T> = tick { read(index.snapshot()) }

    /** [read] now and again at every tick of the library's version, on the IO dispatcher; equal answers are not repeated. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> tick(read: suspend () -> T): Flow<T> = index.version.mapLatest { read() }.flowOn(Dispatchers.IO).distinctUntilChanged()
}
