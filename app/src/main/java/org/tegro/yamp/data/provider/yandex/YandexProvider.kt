package org.tegro.yamp.data.provider.yandex

import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.SearchRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.data.provider.yandex.repository.YandexFavouriteItems
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.Browse
import org.tegro.yamp.domain.provider.BrowseCounts
import org.tegro.yamp.domain.provider.Catalog
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Page
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.Search
import org.tegro.yamp.domain.provider.SearchResult
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.MediaRef
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * One Yandex account as a [MusicProvider] (docs/phase-3-providers.md §2, step 10). It wraps the repositories as
 * they are — they keep their caches and the upstream-hot code (A1, A3) — and asks them for its own [account];
 * the DTOs become the neutral models here, and exceptions become [ProviderError] once (D73).
 */
class YandexProvider(
    override val account: AccountId,
    override val streams: StreamResolver,
    private val libraryRepository: LibraryRepository,
    private val playlistsRepository: UserPlaylistsRepository,
    private val searchRepository: SearchRepository,
    private val catalogRepository: CatalogRepository,
    /** Albums, artists and playlists (5b step 5): the service calls, the mirror and queue, where the sync registers; none: tracks only. */
    favouriteItems: YandexFavouriteItems? = null,
    favouriteStore: FavouriteStore? = null,
    favouriteSyncs: FavouriteSyncs? = null,
    /** The Plus gate's own predicate for this account (D101), asked at each call so a later "Plus found" takes effect. */
    private val blockedByPlus: (AccountId) -> Boolean = { false }
) : MusicProvider {

    override val library: Library = object : Library {
        override suspend fun likedTracks(): Outcome<List<Track>> =
            outcome { libraryRepository.likedTracksOf(account).map { it.toTrack() } }

        override suspend fun playlists(): Outcome<List<Playlist>> =
            outcome { playlistsRepository.playlistsForRead(account).mapNotNull { it.toPlaylist() } }

        override suspend fun playlistTracks(playlist: MediaRef): Outcome<List<Track>> = outcome {
            // Another user's playlist the account liked (5b step 6b) is not in its own list: asked by owner:kind, cached under it
            if (account.isForeignPlaylist(playlist)) {
                return@outcome playlistsRepository.foreignTracks(account, playlist.playlistOwner().orEmpty(), playlist.playlistKind()).map { it.toTrack() }
            }
            val dto = playlistsRepository.playlistsForRead(account).firstOrNull { it.toPlaylist()?.ref == playlist }
                ?: return Outcome.Err(ProviderError.NotFound)
            playlistsRepository.tracks(dto, account).map { it.toTrack() }
        }

        override suspend fun playlistTracksFresh(playlist: MediaRef): Outcome<List<Track>> = outcome {
            // The kind is in the ref ("owner:kind"): the saved list is not asked, so a list not loaded yet is not a missing playlist
            val owner = playlist.playlistOwner()?.takeIf { account.isForeignPlaylist(playlist) }
            playlistsRepository.tracksFresh(playlist.playlistKind(), account, owner)?.map { it.toTrack() } ?: return Outcome.Err(ProviderError.NotFound)
        }
    }

    /**
     * Likes of this account, whichever account the screens show (5a-5), and its liked albums, artists and playlists (5b step 5).
     * A 451 (no Plus) is [ProviderError.Unavailable].
     */
    private val yandexFavorites = YandexFavorites(
        account, libraryRepository, favouriteItems, favouriteStore, favouriteSyncs, blockedByPlus = blockedByPlus
    )

    override val favorites: Favorites = yandexFavorites

    override val playlistEdit: PlaylistEdit = YandexPlaylistEditor(account, playlistsRepository) { blockedByPlus(account) }

    /** Ticks after every playlist write of this account (the repository's `publish`), whichever account is shown. */
    override val changes: StateFlow<Int> get() = playlistsRepository.changesOf(account)

    override val search: Search = object : Search {
        override suspend fun search(text: String): Outcome<SearchResult> = outcome {
            val found = searchRepository.search(text, account)
            SearchResult(
                tracks = found.tracks.map { it.toTrack() },
                artists = found.artists.mapNotNull { it.toArtist() },
                albums = found.albums.mapNotNull { it.toAlbum() }
            )
        }
    }

    /**
     * The account's liked albums and artists as browse lists (gap (e): Library per account, the car's Albums tab) —
     * one page each, Yandex answers them whole. Genres: none (Yandex has no library genres).
     */
    override val browse: Browse = object : Browse {
        override suspend fun counts(): Outcome<BrowseCounts> = outcome {
            val albums = libraryRepository.likedAlbumsOf(account).size
            val artists = libraryRepository.likedArtistsOf(account).size
            val playlists = playlistsRepository.playlistsForRead(account).size
            BrowseCounts(albums = albums, artists = artists, genres = 0, playlists = playlists)
        }

        // The liked lists are read whole, as before; the favourites mirror takes the same answer, so a heart and the page agree
        override suspend fun albums(cursor: Page.Cursor?): Outcome<Page<Album>> = outcome { Page(yandexFavorites.likedAlbums()) }

        override suspend fun artists(cursor: Page.Cursor?): Outcome<Page<Artist>> = outcome { Page(yandexFavorites.likedArtists()) }

        /** Other users' playlists the account liked, apart from its own [playlists] (the Playlists page's «Favourites» group). */
        override suspend fun favouritePlaylists(): Outcome<List<Playlist>> = outcome { yandexFavorites.likedPlaylists() }

        override suspend fun genres(cursor: Page.Cursor?): Outcome<Page<Genre>> = Outcome.Ok(Page(emptyList()))

        override suspend fun playlists(cursor: Page.Cursor?): Outcome<Page<Playlist>> =
            outcome { Page(playlistsRepository.playlistsForRead(account).mapNotNull { it.toPlaylist() }) }

        override suspend fun genreAlbums(genre: MediaRef, cursor: Page.Cursor?): Outcome<Page<Album>> = Outcome.Ok(Page(emptyList()))
    }

    override val catalog: Catalog = object : Catalog {
        override suspend fun album(album: MediaRef): Outcome<Album> = outcome {
            catalogRepository.album(album.id, account).toAlbum() ?: return Outcome.Err(ProviderError.NotFound)
        }

        override suspend fun albumFresh(album: MediaRef): Outcome<Album> = outcome {
            catalogRepository.album(album.id, account, fresh = true).toAlbum() ?: return Outcome.Err(ProviderError.NotFound)
        }

        override suspend fun artist(artist: MediaRef): Outcome<ArtistPage> = artistPage(artist, fresh = false)

        override suspend fun artistFresh(artist: MediaRef): Outcome<ArtistPage> = artistPage(artist, fresh = true)

        private suspend fun artistPage(artist: MediaRef, fresh: Boolean): Outcome<ArtistPage> = outcome {
            val (brief, whole) = if (fresh) catalogRepository.artistFresh(artist.id, account) else catalogRepository.artist(artist.id, account) to true
            val who = brief.artist?.toArtist() ?: return Outcome.Err(ProviderError.NotFound)
            ArtistPage(
                who,
                brief.popularTracks.map { it.toTrack() },
                brief.albums.mapNotNull { it.toAlbum() },
                // Other artists' releases the artist appears on: "add the artist" takes only their tracks of these
                brief.alsoAlbums.mapNotNull { it.toAlbum() },
                // A release that did not map (no id) is a release that is missing from the page
                releasesComplete = whole && brief.albums.all { it.toAlbum() != null } && brief.alsoAlbums.all { it.toAlbum() != null }
            )
        }

        /** One of the account's own playlists with its tracks (the Library of an account out of context). */
        override suspend fun playlist(playlist: MediaRef): Outcome<Playlist> = outcome {
            val dto = playlistsRepository.playlistsForRead(account).firstOrNull { it.toPlaylist()?.ref == playlist }
                ?: return Outcome.Err(ProviderError.NotFound)
            val shown = dto.toPlaylist() ?: return Outcome.Err(ProviderError.NotFound)
            shown.copy(tracks = playlistsRepository.tracks(dto, account).map { it.toTrack() })
        }
    }
}

/** Runs a repository call and turns what it throws into a [ProviderError]; cancellation passes through. */
// The provider boundary (D73): whatever a repository throws stops here and becomes an error value
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> outcome(block: () -> T): Outcome<T> = try {
    Outcome.Ok(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Outcome.Err(providerErrorOf(e))
}

internal fun providerErrorOf(e: Throwable): ProviderError = when (e) {
    is InterruptedIOException -> ProviderError.Timeout
    is IOException -> ProviderError.Network
    is retrofit2.HttpException -> when (e.code()) {
        HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> ProviderError.Unauthorized
        HTTP_NOT_FOUND -> ProviderError.NotFound
        HTTP_TOO_MANY -> ProviderError.RateLimited
        // The service refuses the account itself (no Plus subscription): every request answers 451
        HTTP_UNAVAILABLE_FOR_LEGAL_REASONS -> ProviderError.Unavailable(REASON_REFUSED)
        else -> ProviderError.Server(e.code())
    }
    else -> ProviderError.Unknown(e.message)
}

/** [providerErrorOf] for a playlist write: a 403 is "not yours" (Forbidden), not a sign-out. */
internal fun editErrorOf(e: Throwable): ProviderError =
    if (e is retrofit2.HttpException && e.code() == HTTP_FORBIDDEN) ProviderError.Forbidden else providerErrorOf(e)

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY = 429
private const val HTTP_UNAVAILABLE_FOR_LEGAL_REASONS = 451

/** [ProviderError.Unavailable.reason] of an HTTP 451: Yandex refuses the account (no subscription). */
internal const val REASON_REFUSED = "refused by the service"
