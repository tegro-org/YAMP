package org.tegro.yamp.data.provider.yandex.repository

import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a Yandex account has liked besides tracks — albums, artists and other users' playlists — and the writes that like and unlike
 * them (docs/favourites.md §5). Endpoints, from the reference client's source (`kb/changes/favourites-5b.md`, Step 5):
 * `GET users/{uid}/likes/{albums|artists|playlists}`, `POST users/{uid}/likes/{kind}s/add-multiple` and `/remove` with the form field
 * `{kind}-ids`. Every call is made for the account it is about, whichever account the screens show. Each throws what the request threw
 * (the provider maps it once, D73); an unreadable answer is never an empty list. Tracks stay in [LibraryRepository].
 */
@Singleton
class YandexFavouriteItems @Inject constructor(
    private val clients: YandexClients,
    private val library: LibraryRepository
) {
    private fun apiOf(account: AccountId): YandexMusicApi = clients.api(account)

    /**
     * The ids of the liked albums, newest first, from the short answer (`rich=false`: an id and a time each). A short answer that
     * names no album for some entry is not trusted: the whole one is read instead, so the mirror never loses an album to a shape
     * it could not read.
     */
    suspend fun likedAlbumIds(account: AccountId): List<String> {
        val api = apiOf(account)
        val uid = library.resolveUid(account.value)
        val short = api.getLikedAlbums(uid, rich = false).result.orEmpty()
        val ids = short.mapNotNull { it.idString }
        if (ids.size == short.size) return ids.distinct()
        return api.getLikedAlbums(uid, rich = true).result.orEmpty().mapNotNull { it.idString }.distinct()
    }

    /** The liked artists, newest first. */
    suspend fun likedArtists(account: AccountId): List<ArtistDto> = library.likedArtistsOf(account)

    /** The other users' playlists the account liked, newest first (without tracks); an entry that names no playlist is left out. */
    suspend fun likedPlaylists(account: AccountId): List<UserPlaylistDto> =
        apiOf(account).getLikedPlaylists(library.resolveUid(account.value)).result.orEmpty().mapNotNull { it.playlist }

    /**
     * Likes or unlikes one item of [kind] for [account]; [id] is the album's or artist's id, a playlist's `owner:kind`. Throws what
     * the request threw (a refused account is an HTTP error). [FavKind.TRACK] is not here: tracks go through [LibraryRepository].
     */
    suspend fun set(account: AccountId, kind: FavKind, id: String, on: Boolean) {
        val api = apiOf(account)
        val uid = library.resolveUid(account.value)
        when (kind) {
            FavKind.ALBUM -> if (on) api.likeAlbum(uid, id) else api.unlikeAlbum(uid, id)
            FavKind.ARTIST -> if (on) api.likeArtist(uid, id) else api.unlikeArtist(uid, id)
            FavKind.PLAYLIST -> if (on) api.likePlaylist(uid, id) else api.unlikePlaylist(uid, id)
            FavKind.TRACK -> error("a track like goes through LibraryRepository")
        }
    }
}
