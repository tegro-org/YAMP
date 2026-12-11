package org.tegro.yamp.data.provider.yandex

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonPrimitive
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.favourites.FavouriteSource
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.data.favourites.FavouriteSync
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.YandexFavouriteItems
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.gated
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import kotlin.coroutines.cancellation.CancellationException

/**
 * One Yandex account's [Favorites], whichever account the screens show (docs/favourites.md §5):
 *
 * - **Tracks** keep the likes cache and the download hooks of [LibraryRepository] untouched (5a-5); only their offline queue is the
 *   shared one (step 1).
 * - **Albums, artists and playlists** go through a [FavouriteSync] of this account whose source is [YandexFavouriteItems]: the mirror
 *   of the liked ids in the cache database, the instant heart, the shared offline queue, the revert of a refused change with its
 *   message. Pages that read the whole liked list anyway (Albums, Artists, the «Favourites» playlists) hand it to the mirror through
 *   [likedAlbums], [likedArtists] and [likedPlaylists], so what they show and what a heart shows cannot differ.
 *
 * Without [items] / [store] / [syncs] (a test that only reads) the account has tracks only, as before 5b.
 *
 * **A Plus-less account** (the gate refuses it: Yandex answers every request of it with 451): the three kinds are not offered
 * (`supports` = tracks only, reason [FavUnavailableReason.NO_SUBSCRIPTION], as its playlist editing) and make no request; the hearts of
 * its tracks stay, as today.
 *
 * **Playlists you own** cannot be favourites: the service has "liked" playlists of other users (`likes/playlists`) and the official
 * clients show no heart on one's own, so [canFavourite] says no for them and for the «Liked» collection.
 */
class YandexFavorites(
    private val account: AccountId,
    private val libraryRepository: LibraryRepository,
    private val items: YandexFavouriteItems? = null,
    store: FavouriteStore? = null,
    syncs: FavouriteSyncs? = null,
    io: CoroutineDispatcher? = syncs?.io,
    /** The Plus gate's own predicate for this account (D101), asked at each call so a later "Plus found" takes effect. */
    private val blockedByPlus: (AccountId) -> Boolean = { false }
) : Favorites {
    private val source = object : FavouriteSource {
        override suspend fun read(kind: FavKind): Outcome<List<MediaRef>> = refs(kind)

        override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = send(item, kind, on)
    }

    /** The sync of the three kinds; its refusals go to the shared channel the snackbar listens to. Null without the pieces for it. */
    internal val sync: FavouriteSync? = if (items == null || store == null || syncs == null) null else syncOf(store, syncs, io ?: syncs.io)

    private fun syncOf(store: FavouriteStore, syncs: FavouriteSyncs, io: CoroutineDispatcher): FavouriteSync =
        FavouriteSync(account, source, store, io, ITEM_KINDS, onRefusal = syncs::refused).also(syncs::register)

    private fun blocked() = blockedByPlus(account)

    override val supports: Set<FavKind>
        get() = if (sync == null || blocked()) setOf(FavKind.TRACK) else FavKind.entries.toSet()

    override val unavailableReason: FavUnavailableReason? get() =
        if (sync != null && blocked()) FavUnavailableReason.NO_SUBSCRIPTION else null

    override val likedIds: Flow<Set<TrackRef>> =
        libraryRepository.likedIdsFlow(account).map { ids -> ids.mapTo(HashSet()) { TrackRef.yandex(it) } }

    override val likedTracks: Flow<List<Track>> =
        libraryRepository.likedTracksFlow(account).map { list -> list.map { it.toTrack() } }

    override suspend fun isLoaded(): Boolean = libraryRepository.likesLoaded(account)

    override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = outcome { libraryRepository.refreshLikes(account, maxAgeMs) }

    override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = like(track.toYandexTrack(), liked)

    override fun favouriteIds(kind: FavKind): Flow<Set<MediaRef>> = when {
        kind == FavKind.TRACK -> likedIds.map { ids -> ids.mapTo(HashSet()) { it.ref } }
        sync != null -> sync.favouriteIds(kind)
        else -> flowOf(emptySet())
    }

    /** The favourites of [kind] as the service lists them now, newest first (the mirror is not asked: this is the read). */
    override suspend fun favourites(kind: FavKind): Outcome<List<MediaRef>> =
        if (kind == FavKind.TRACK) Outcome.Ok(likedTracks.first().map { it.ref.ref }) else refs(kind)

    override suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
        if (kind == FavKind.TRACK) {
            return gated(kind) {
                // A like of a track the held list knows keeps its details; another is liked by its id and filled in by the next sync
                val details = libraryRepository.likedTracksOf(account).firstOrNull { it.idString == item.id }
                    ?: TrackDetailsDto(id = JsonPrimitive(item.id))
                like(details, on)
            }
        }
        val sync = sync ?: return Outcome.Err(ProviderError.Unsupported(kind))
        if (blocked()) return Outcome.Err(ProviderError.Unavailable(REASON_REFUSED))
        if (!canFavourite(item, kind)) return Outcome.Err(ProviderError.Unsupported(kind))
        return sync.set(item, kind, on)
    }

    override fun canFavourite(item: MediaRef, kind: FavKind): Boolean {
        if (kind !in supports) return false
        return kind != FavKind.PLAYLIST || !isOwnPlaylist(item)
    }

    /**
     * A playlist ref is `yandex:playlist:<ownerUid>:<kind>`; one without the owner is from a list cached before the owner was stored,
     * which only held the account's own. Kind 3 is the «Liked» collection of whoever owns it.
     */
    private fun isOwnPlaylist(item: MediaRef): Boolean {
        val id = item.id
        if (':' !in id) return true
        return id.substringBefore(':') == account.id || id.substringAfter(':') == LIKED_KIND
    }

    private suspend fun like(track: TrackDetailsDto, liked: Boolean): Outcome<Unit> {
        val done = CompletableDeferred<Throwable?>()
        libraryRepository.changeLike(track, liked, account) { done.complete(it) }
        return done.await()?.let { Outcome.Err(editErrorOf(it)) } ?: Outcome.Ok(Unit)
    }

    // region The three kinds: the service's lists and writes

    private suspend fun refs(kind: FavKind): Outcome<List<MediaRef>> {
        val items = items ?: return Outcome.Err(ProviderError.Unsupported(kind))
        if (blocked()) return Outcome.Err(ProviderError.Unavailable(REASON_REFUSED))
        return outcome {
            when (kind) {
                FavKind.ALBUM -> items.likedAlbumIds(account).map { MediaRef(MediaRef.PROVIDER_YANDEX, KIND_ALBUM, it) }
                FavKind.ARTIST -> items.likedArtists(account).mapNotNull { it.toArtist()?.ref }
                FavKind.PLAYLIST -> items.likedPlaylists(account).mapNotNull { it.playlistRef() }
                FavKind.TRACK -> error("tracks are listed by the likes cache")
            }
        }
    }

    private suspend fun send(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
        val items = items ?: return Outcome.Err(ProviderError.Unsupported(kind))
        if (blocked()) return Outcome.Err(ProviderError.Unavailable(REASON_REFUSED))
        return try {
            items.set(account, kind, item.id, on)
            Outcome.Ok(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.w(TAG, "Favourite $kind ${item.id} not written: ${e.javaClass.simpleName}")
            Outcome.Err(editErrorOf(e))
        }
    }

    /** What a page that read the whole list of [kind] tells the mirror, after the queue went out: the answer is the heart's truth. */
    private suspend fun flushQuietly() {
        try {
            sync?.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.w(TAG, "Saved favourites stay for the next time", e)
        }
    }

    /** The liked albums (cards, newest first); the mirror takes the same list. Throws what the request threw (the provider maps it). */
    internal suspend fun likedAlbums(): List<Album> {
        flushQuietly()
        val albums = libraryRepository.likedAlbumsOf(account).mapNotNull { it.toAlbum() }
        return adopted(FavKind.ALBUM, albums) { it.ref }
    }

    /** The liked artists (cards, newest first); the mirror takes the same list. */
    internal suspend fun likedArtists(): List<Artist> {
        flushQuietly()
        val artists = libraryRepository.likedArtistsOf(account).mapNotNull { it.toArtist() }
        return adopted(FavKind.ARTIST, artists) { it.ref }
    }

    /** Other users' playlists the account liked (cards without tracks, newest first), apart from its own; the mirror takes the list. */
    internal suspend fun likedPlaylists(): List<Playlist> {
        val items = items ?: return emptyList()
        flushQuietly()
        val playlists = items.likedPlaylists(account).filter { it.ownerUid != null }.mapNotNull { it.toPlaylist() }
        return adopted(FavKind.PLAYLIST, playlists) { it.ref }
    }

    /** [read] as the page shows it: what is still waiting in the queue is applied (an unliked one is gone). Without a sync, as read. */
    private suspend fun <T> adopted(kind: FavKind, read: List<T>, refOf: (T) -> MediaRef): List<T> {
        val sync = sync ?: return read
        val now = sync.adopt(kind, read.map(refOf)).items.toSet()
        return read.filter { refOf(it) in now }
    }

    // endregion

    private fun org.tegro.yamp.data.dto.UserPlaylistDto.playlistRef(): MediaRef? =
        takeIf { ownerUid != null }?.toPlaylist()?.ref

    private companion object {
        const val TAG = "YandexFavorites"
        const val KIND_ALBUM = "album"
        const val LIKED_KIND = "3"

        /** What the sync holds; tracks are the likes cache's. */
        val ITEM_KINDS = setOf(FavKind.ALBUM, FavKind.ARTIST, FavKind.PLAYLIST)
    }
}
