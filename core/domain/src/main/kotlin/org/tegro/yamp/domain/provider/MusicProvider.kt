package org.tegro.yamp.domain.provider

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.FolderLevel
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asStateFlow
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/**
 * One signed-in account of a music service (C3, docs/phase-3-providers.md §2). What it can do is grouped into
 * small capabilities; a capability the service lacks is null and the UI hides what needs it. Every call names no
 * account: the provider is the account. Nothing here assumes a server or a network (local files, D25).
 *
 * Capabilities are added as screens move onto the models (steps 12–16), not speculatively: favourites, playlist
 * editing, radio, home and folders come with the screens that use them.
 */
interface MusicProvider {
    val account: AccountId

    /** Always present: a provider that cannot play is not a provider. */
    val streams: StreamResolver

    val library: Library? get() = null
    val search: Search? get() = null
    val catalog: Catalog? get() = null

    /** Liking this account's tracks; null where the service has no likes to write yet: its lists show no heart. */
    val favorites: Favorites? get() = null

    /** Creating, filling, reordering, renaming and deleting playlists; null where the service has no playlists to edit. */
    val playlistEdit: PlaylistEdit? get() = null

    /** Paged lists of a library too big to load at once (Jellyfin, docs/phase-3-providers.md step 22). */
    val browse: Browse? get() = null

    /** The library's file tree (Jellyfin, Phase 4b); null where the service has no folders (Yandex). */
    val folders: Folders? get() = null

    /**
     * Whether the service answered the last call (null: always reachable, as far as the UI goes — Yandex). A
     * provider that serves the last visit from its cache while away (Jellyfin) says so here, and its pages show
     * the "not reachable" banner.
     */
    val reachable: StateFlow<Boolean>? get() = null

    /**
     * A version of this account's library that ticks after every successful write (a playlist edit): pages and
     * pickers collect it to reload. Providers that do not report writes keep the constant.
     */
    val changes: StateFlow<Int> get() = NoChanges
}

private val NoChanges: StateFlow<Int> = MutableStateFlow(0).asStateFlow()

/** The account's own collection. */
interface Library {
    /** Liked tracks, newest first, as the service orders them. */
    suspend fun likedTracks(): Outcome<List<Track>>

    /** The account's playlists (without their tracks). */
    suspend fun playlists(): Outcome<List<Playlist>>

    /** [playlist]'s tracks in playlist order. */
    suspend fun playlistTracks(playlist: MediaRef): Outcome<List<Track>>

    /**
     * [playlistTracks] for what must not shrink silently (a download's refresh): from the service only, every track of it,
     * never a copy saved earlier, an empty list for a failed answer or a track whose details did not load. [ProviderError.NotFound]
     * only when the service answered and the playlist is gone. A provider with no such gap leaves it as it is.
     */
    suspend fun playlistTracksFresh(playlist: MediaRef): Outcome<List<Track>> = playlistTracks(playlist)
}

/** What can be a favourite: the kinds of items a [Favorites] may hold; [Favorites.supports] says which, per account. */
enum class FavKind : Capability { TRACK, ALBUM, ARTIST, PLAYLIST }

/** Why a [Favorites] cannot write some kind: the UI picks its one-line hint by it (docs/favourites.md §1; as [PlaylistUnavailableReason]). */
enum class FavUnavailableReason { SERVER_VERSION, NO_SUBSCRIPTION }

/**
 * The account's favourites (docs/one-page-per-section.md, 5a-5; docs/favourites.md, 5b). One instance per account.
 * The members for tracks are the ones of 5a; the kind-keyed ones ([favouriteIds], [favourites], [set] by item) are
 * the same for all four [FavKind]s. A kind outside [supports] answers [ProviderError.Unsupported] without calling
 * the service. Failures are the kinds of [ProviderError].
 */
interface Favorites {
    /** The kinds this account can favourite; per account / server version. Today's implementers hold tracks only. */
    val supports: Set<FavKind> get() = setOf(FavKind.TRACK)

    /** Why [supports] lacks kinds, when there is a particular reason; null when it is complete or there is none. */
    val unavailableReason: FavUnavailableReason? get() = null

    /** The liked tracks, live: what a heart shows. The held copy comes first, without a request. */
    val likedIds: Flow<Set<TrackRef>>

    /** The same list as tracks, newest first, live: what the account's Liked and Downloaded pages show. */
    val likedTracks: Flow<List<Track>>

    /** Whether the list was ever read from the service: an empty list that was not is "not loaded", not "nothing liked". */
    suspend fun isLoaded(): Boolean

    /** Reads the list from the service unless that was done within [maxAgeMs]; true when it changed. */
    suspend fun refresh(maxAgeMs: Long = 0L): Outcome<Boolean>

    /**
     * Likes or unlikes [track] (the whole track: the held list shows it at once). Without a connection the change
     * stands and is sent later ([Outcome.Ok]); a refusal of the service takes it back and answers the error.
     */
    suspend fun set(track: Track, liked: Boolean): Outcome<Unit>

    /** The favourites of [kind], live: what the heart of any row of that kind shows (an empty set for a kind outside [supports]). */
    fun favouriteIds(kind: FavKind): Flow<Set<MediaRef>> =
        if (kind == FavKind.TRACK) likedIds.map { ids -> ids.mapTo(HashSet()) { it.ref } } else flowOf(emptySet())

    /**
     * The favourites of [kind] as references, newest first, as the service lists them: what a mirror reads. Pages show the
     * cards through [Browse] / [Catalog]. [ProviderError.Unsupported] for a kind outside [supports].
     */
    suspend fun favourites(kind: FavKind): Outcome<List<MediaRef>> =
        if (kind == FavKind.TRACK) Outcome.Ok(likedTracks.first().map { it.ref.ref }) else Outcome.Err(ProviderError.Unsupported(kind))

    /**
     * Favourites or un-favourites [item] of [kind]: the same promise as [set] for a track (the heart changes at once;
     * without a connection the change stands and is sent later; a refusal takes it back and answers the error).
     * [ProviderError.Unsupported] for a kind outside [supports], without calling the service. An implementer that lists a
     * kind in [supports] overrides this for it.
     */
    suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = Outcome.Err(ProviderError.Unsupported(kind))

    /**
     * Whether this particular [item] of [kind] can be a favourite: a heart or a menu row is drawn only when it can. By default every
     * item of a supported kind can; a service that refuses some items (Yandex: a playlist you own) says so here, so the heart is
     * hidden, never shown disabled. In memory only: asked while a page draws.
     */
    fun canFavourite(item: MediaRef, kind: FavKind): Boolean = kind in supports
}

fun Favorites.can(kind: FavKind): Boolean = kind in supports

/** Runs [call] when [kind] is supported, else answers [ProviderError.Unsupported] — the one gate every provider uses. */
inline fun <T> Favorites.gated(kind: FavKind, call: () -> Outcome<T>): Outcome<T> =
    if (kind in supports) call() else Outcome.Err(ProviderError.Unsupported(kind))

/** What a [PlaylistEdit] may be able to do; [PlaylistEdit.supports] says which, per account. */
enum class PlaylistOp : Capability { CREATE, ADD, REMOVE, MOVE, RENAME, SET_PUBLIC, DELETE }

/** Why a read-only [PlaylistEdit] cannot edit: the UI picks its one-line hint by it (docs/playlist-editing.md). */
enum class PlaylistUnavailableReason { SERVER_VERSION, NO_SUBSCRIPTION }

/** "The track I saw at this position" of a playlist: positions are not unique keys, duplicates are allowed. */
data class PlaylistSlot(val index: Int, val track: MediaRef)

/**
 * Editing the account's playlists (D84: only the tracks of this account; docs/playlist-editing.md). One instance
 * per account. An operation outside [supports] answers [ProviderError.Unsupported] without calling the service.
 * A slot that no longer matches the playlist answers [ProviderError.Conflict]: the caller reloads.
 */
interface PlaylistEdit {
    /** What this account can do; empty means read-only. Computed per account (a server version, a device list). */
    val supports: Set<PlaylistOp>

    /** Why [supports] is empty, when there is a particular reason; null when it is not empty or there is none. */
    val unavailableReason: PlaylistUnavailableReason? get() = null

    /**
     * Whether [playlist] is the account's to edit. [supports] says what the account can do; a playlist of another user that the
     * account only favourited (Yandex) is open to none of it: no rename, delete, reorder, public / private, add or remove.
     */
    fun canEdit(playlist: MediaRef): Boolean = true

    /** A new, private playlist holding [tracks]. */
    suspend fun create(title: String, tracks: List<Track>): Outcome<Playlist>

    /** Adds [tracks] to [playlist], skipping those already in it; how many were added. */
    suspend fun add(playlist: MediaRef, tracks: List<Track>): Outcome<Int>

    /** Removes the entries at [at] (each verified against the current list). */
    suspend fun remove(playlist: MediaRef, at: List<PlaylistSlot>): Outcome<Unit>

    /** Moves the entry [from] so that it ends at index [to] of the list. */
    suspend fun move(playlist: MediaRef, from: PlaylistSlot, to: Int): Outcome<Unit>

    suspend fun rename(playlist: MediaRef, title: String): Outcome<Unit>

    suspend fun setPublic(playlist: MediaRef, public: Boolean): Outcome<Unit>

    suspend fun delete(playlist: MediaRef): Outcome<Unit>
}

fun PlaylistEdit.can(op: PlaylistOp): Boolean = op in supports

/** The account cannot edit playlists at all (an old server): pages show a hint instead of the editing controls. */
val PlaylistEdit.readOnly: Boolean get() = supports.isEmpty()

/** Runs [call] when [op] is supported, else answers [ProviderError.Unsupported] — the one gate every provider uses. */
inline fun <T> PlaylistEdit.gated(op: PlaylistOp, call: () -> Outcome<T>): Outcome<T> =
    if (op in supports) call() else Outcome.Err(ProviderError.Unsupported(op))

/** What a query finds, per type, in the service's order; rows are short (the service's top hits). */
data class SearchResult(
    val tracks: List<Track> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val albums: List<Album> = emptyList()
)

interface Search {
    suspend fun search(text: String): Outcome<SearchResult>
}

/**
 * An artist's page: who, their popular tracks and their albums. [alsoAlbums]: other artists' releases they appear
 * on, not listed on the page (a provider without them leaves it empty). Taking "all of the artist" goes through
 * [artistTracks], which takes from every release only the tracks crediting the artist; the rest of these fields are
 * for it.
 */
data class ArtistPage(
    val artist: Artist,
    val popularTracks: List<Track>,
    val albums: List<Album>,
    val alsoAlbums: List<Album> = emptyList(),
    /** Releases listed in [albums] that are not the artist's own (a compilation on the device). */
    val guestAlbums: Set<MediaRef> = emptySet(),
    /** The provider's artist ids come from tags: a credit also counts when it names the artist among several. */
    val matchNames: Boolean = false,
    /** What the provider puts on a track that names no artist; null where such a track has no credits at all. */
    val unknownArtist: MediaRef? = null,
    /**
     * Every release list of the page was read to its end. False when a list was cut short (the service listed fewer than it counts,
     * an empty page): taking "all of the artist" from it may miss releases, so a refresh of a download only adds (docs/downloads.md).
     */
    val releasesComplete: Boolean = true
)

/** Pages of the service's catalog, readable by any account. */
interface Catalog {
    /** The album with its tracks. */
    suspend fun album(album: MediaRef): Outcome<Album>

    suspend fun artist(artist: MediaRef): Outcome<ArtistPage>

    /** The playlist with its tracks; a provider without playlist pages says not found. */
    suspend fun playlist(playlist: MediaRef): Outcome<Playlist> = Outcome.Err(ProviderError.NotFound)

    /** [album] never from a copy kept for the session: what a refresh of a download asks. */
    suspend fun albumFresh(album: MediaRef): Outcome<Album> = album(album)

    /** [artist] never from a copy kept for the session: what a refresh of a download asks. */
    suspend fun artistFresh(artist: MediaRef): Outcome<ArtistPage> = artist(artist)
}

/** How many of each a [Browse] library holds. */
data class BrowseCounts(val albums: Int, val artists: Int, val genres: Int, val playlists: Int)

/**
 * A library browsed by kind (Jellyfin, step 22): every list is paged — pass the [Page.next] of one page to get
 * the next. Order is the service's sort by name.
 */
interface Browse {
    suspend fun counts(): Outcome<BrowseCounts>
    suspend fun albums(cursor: Page.Cursor? = null): Outcome<Page<Album>>
    suspend fun artists(cursor: Page.Cursor? = null): Outcome<Page<Artist>>
    suspend fun genres(cursor: Page.Cursor? = null): Outcome<Page<Genre>>
    suspend fun playlists(cursor: Page.Cursor? = null): Outcome<Page<Playlist>>
    suspend fun genreAlbums(genre: MediaRef, cursor: Page.Cursor? = null): Outcome<Page<Album>>

    /** The albums added to the library last, newest first (Home's "Recently added"). */
    suspend fun recentAlbums(limit: Int): Outcome<List<Album>> = Outcome.Ok(emptyList())

    /**
     * The playlists the account favourited, the Playlists page's «Favourites» group. Yandex: the playlists of OTHER people the account
     * liked, newest first, apart from its own [playlists]. Jellyfin: the server's favourite playlists, by name, whole — they are also
     * in the paged [playlists], the page skips them in «All» (as albums). Empty where the page has the whole list in hand (This
     * device). A failure is an error, never "no favourites".
     */
    suspend fun favouritePlaylists(): Outcome<List<Playlist>> = Outcome.Ok(emptyList())

    /**
     * The albums the account favourited, by name, whole (a short list), as cards: the Albums page's «Favourites» group when the list
     * itself is paged and a favourite may lie on a page not read yet (Jellyfin). Empty where the page has the whole list in hand
     * (This device) or lists liked albums only (Yandex). A failure is an error, never "no favourites".
     */
    suspend fun favouriteAlbums(): Outcome<List<Album>> = Outcome.Ok(emptyList())

    /** The same for artists: the Artists page's «Favourites» group. */
    suspend fun favouriteArtists(): Outcome<List<Artist>> = Outcome.Ok(emptyList())
}

/**
 * A library browsed by its file tree (Phase 4b). Levels come whole — subfolders in [org.tegro.yamp.domain.media.NaturalOrder],
 * then the loose tracks — since they are filtered and pinned on the device.
 */
interface Folders {
    /** The top level: the music library's root (the library level itself is skipped when there is only one). */
    suspend fun root(): Outcome<FolderLevel>

    suspend fun level(folder: MediaRef): Outcome<FolderLevel>

    /** Every track under [folder], subfolders included, in folder order and each album's disc / track order. */
    suspend fun tracks(folder: MediaRef): Outcome<List<Track>>

    /** [tracks] from the service of this call only, never a copy kept for an unreachable one (a download's refresh). */
    suspend fun tracksFresh(folder: MediaRef): Outcome<List<Track>> = tracks(folder)
}
