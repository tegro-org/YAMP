package org.tegro.yamp.provider.jellyfin

import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef

/**
 * The Jellyfin side of favourites (docs/favourites.md §4): what the server can be asked, and by which route, by its version. The state
 * a heart shows, the offline queue and the revert are the app's (`FavouriteSync`); this class is the read and the write it uses.
 *
 * What the server source says (verified on tags 10.8.13, 10.9, 10.10, 10.11, 12.4 and master; kb/changes/favourites-5b.md): a favourite
 * of any item (track, album, artist, playlist) is `POST` / `DELETE` of `UserFavoriteItems/{id}?userId=` from 10.9, and of
 * `Users/{userId}/FavoriteItems/{id}` on 10.8 (kept, hidden, by every later version). So every kind is written from 10.8; a version
 * older than that, or one nobody could read, writes nothing — never a guess ([supports] is empty, [unavailableReason] says why).
 * Reading (`Filters=IsFavorite`, artists' `IsFavorite`) works on all of them and is not gated: the keep rule of the downloads needs
 * the favourites even where the app cannot write them.
 */
class JellyfinFavourites(
    private val lib: JellyfinLibrary,
    /** The account's stored server version, read at every call so a refreshed value takes effect. */
    private val serverVersion: () -> String?
) {
    /** The kinds this account may favourite or un-favourite, by the server's version. */
    val supports: Set<FavKind> get() = kindsFor(serverVersion())

    /** An old or unreadable server version is the only reason this account can be unable to write favourites. */
    val unavailableReason: FavUnavailableReason? get() = if (supports.isEmpty()) FavUnavailableReason.SERVER_VERSION else null

    /** The favourite tracks as tracks, newest first (the Favourites page's rows); the server's answer of this call when [fresh]. */
    suspend fun tracks(fresh: Boolean): Outcome<List<Track>> = lib.likedTracks(fresh)

    /** The server's favourites of [kind] (see [JellyfinLibrary.favouriteRefs]): always this call's answer. */
    suspend fun read(kind: FavKind): Outcome<List<MediaRef>> = lib.favouriteRefs(kind)

    /** Writes the favourite mark of [item]; a kind outside [supports] answers [ProviderError.Unsupported] without a request. */
    suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> =
        if (kind !in supports) Outcome.Err(ProviderError.Unsupported(kind))
        else lib.setFavourite(item.id, kind, on, legacyForm = usesLegacyRoute(serverVersion()))

    /** A write or a flush went through: the account's `changes` ticks and open pages reload. */
    fun changed() = lib.favouritesChanged()

    companion object {
        /** Every kind from 10.8 on; none before it or for a version that cannot be read. */
        fun kindsFor(version: String?): Set<FavKind> =
            if (JellyfinPlaylistEditor.atLeast(version, 10, 8)) FavKind.entries.toSet() else emptySet()

        /** 10.8 has only `Users/{userId}/FavoriteItems/{id}`; `UserFavoriteItems/{id}` arrived in 10.9. */
        fun usesLegacyRoute(version: String?): Boolean = !JellyfinPlaylistEditor.atLeast(version, 10, 9)
    }
}
