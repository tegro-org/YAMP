package org.tegro.yamp.presentation.catalog

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.tegro.yamp.data.favourites.heartsTracks
import org.tegro.yamp.data.provider.yandex.ArtistParts
import org.tegro.yamp.data.provider.yandex.toArtistParts
import org.tegro.yamp.data.provider.yandex.toAlbum
import org.tegro.yamp.data.provider.yandex.isForeignPlaylist
import org.tegro.yamp.data.provider.yandex.providerErrorOf
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.fitsQueueOf
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.MusicProvider
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.presentation.main.components.MainTab
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.Page
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * A page of the catalog stack; [title] is shown while the page loads. [account] is whose page it is: it loads, plays,
 * likes and adds there (5a-5). A Yandex artist or album page opened without one gets the account in context when it
 * opens ([CatalogViewModel.open]).
 */
sealed interface CatalogPage {
    val id: String
    val title: String
    val account: AccountId? get() = null

    data class Artist(override val id: String, override val title: String, override val account: AccountId? = null) : CatalogPage
    data class Album(override val id: String, override val title: String, override val account: AccountId? = null) : CatalogPage

    /** A Jellyfin playlist with its tracks (Yandex playlists keep their own screen in the Library). */
    data class Playlist(override val id: String, override val title: String, override val account: AccountId) : CatalogPage

    /** A Jellyfin library list: albums, artists, playlists, genres, or one genre's albums ([genreId]). */
    data class Browse(
        val kind: BrowseKind,
        override val title: String,
        override val account: AccountId,
        val genreId: String? = null
    ) : CatalogPage {
        override val id: String get() = kind.name + (genreId?.let { ":$it" } ?: "")
    }
}

/** A level of an account's folder tree (Phase 4b); [folderId] null = the root ("Folders"). */
data class FolderPage(
    val folderId: String?,
    override val title: String,
    override val account: AccountId,
    /** The levels above this one, root first: the breadcrumbs. */
    val path: List<Crumb> = emptyList(),
    /** The folder's image (its cache key) as the level above showed it: the head's art. */
    val cover: String? = null
) : CatalogPage {
    override val id: String get() = folderId ?: ROOT

    /** One breadcrumb: a level to jump back to. */
    data class Crumb(val folderId: String?, val title: String)

    /** The subfolder [folder] opened from this level. */
    fun child(folderId: String, title: String, cover: String? = null) =
        FolderPage(folderId, title, account, path + Crumb(this.folderId, this.title), cover)

    /** A folder of this page's tree (`jellyfin@<server>:folder:<id>`, `local:folder:<volume>/<path>`). */
    fun refOf(folderId: String) = org.tegro.yamp.data.folders.folderRefOf(account, folderId)

    /** The level of [crumb] (one of [path]). */
    fun up(crumb: Crumb): FolderPage {
        val at = path.indexOf(crumb)
        return FolderPage(crumb.folderId, crumb.title, account, if (at < 0) emptyList() else path.take(at))
    }

    companion object {
        const val ROOT = "folders:root"
    }
}

enum class BrowseKind {
    ALBUMS, ARTISTS, PLAYLISTS, GENRES, GENRE_ALBUMS, FAVOURITES,

    /** The Downloaded page: sections (5a-6). */
    DOWNLOADED,

    /** «Все» of the Downloaded page's Likes section: the account's liked songs that have a file, as one list. */
    DOWNLOADED_LIKES
}

/** The Downloaded page or its «Все» list: both read the liked songs that have a file. */
internal val BrowseKind.isDownloaded: Boolean get() = this == BrowseKind.DOWNLOADED || this == BrowseKind.DOWNLOADED_LIKES

/** One row or tile of a [CatalogPage.Browse] list. */
sealed interface BrowseItem {
    val key: String

    data class OfAlbum(val album: Album) : BrowseItem { override val key get() = album.ref.value }
    data class OfArtist(val artist: org.tegro.yamp.domain.media.Artist) : BrowseItem { override val key get() = artist.ref.value }
    data class OfPlaylist(val playlist: Playlist) : BrowseItem { override val key get() = playlist.ref.value }
    data class OfGenre(val genre: Genre) : BrowseItem { override val key get() = genre.ref.value }
}

/**
 * A browse list loaded so far; [next] asks for more. [groups] (5b step 6a): the first [BrowseGroups.favourites] of [items] are the
 * page's favourites, the rest is «All»; null = one plain list.
 */
data class BrowseList(
    val items: List<BrowseItem>,
    val next: Page.Cursor?,
    val loadingMore: Boolean = false,
    val groups: BrowseGroups? = null
)

/** An artist's page: who, the popular tracks, the albums (only those that can be opened). */
data class ArtistPage(
    val artist: org.tegro.yamp.domain.media.Artist?,
    val popularTracks: List<Track>,
    val albums: List<Album>
)

/** The provider's artist parts as the screen shows them. */
fun ArtistParts.toArtistPage(): ArtistPage = ArtistPage(artist, popularTracks, albums)

data class CatalogPageState(
    val page: CatalogPage,
    val artist: ArtistPage? = null,
    val album: Album? = null,
    val playlist: Playlist? = null,
    val browse: BrowseList? = null,
    /** A folder level (Phase 4b). */
    val folder: org.tegro.yamp.domain.media.FolderLevel? = null,
    /** The tracks of a Favourites / Downloaded list (gap (e)). */
    val tracks: List<Track>? = null,
    /** Every liked track of a Favourites / Downloaded page's account (5a-5): a tap on Downloaded queues them all. */
    val liked: List<Track>? = null,
    /** The Downloaded page's other sections (5a-6): the account's single songs and its items; null until the index answers. */
    val downloaded: org.tegro.yamp.data.download.AccountDownloads? = null,
    /** The page's account can favourite tracks (its provider's `Favorites` supports TRACK, 5b): its rows have hearts. */
    val hearts: Boolean = false,
    /** A Liked page of a Yandex account without Plus: a hint and no download button. */
    val noPlus: Boolean = false,
    /** The download of the account's likes on its Liked / Favourites page; null where there is nothing to download. */
    val download: PageDownload? = null,
    /** "user · server" for the header, only when two accounts are signed in on one server. */
    val accountLabel: String? = null,
    val isLoading: Boolean = true,
    val failed: Boolean = false,
    /** [failed] because the service refuses the account (HTTP 451, no Plus): the page says that. */
    val refused: Boolean = false,
    /** A Jellyfin page shown from the last visit: the server did not answer (canvas `jf-unreachable`). */
    val offline: Boolean = false,
    /** The server's name for the banner and the header ("Home Media"). */
    val serverName: String? = null,
    /**
     * Opened from the player's ⋮ (2026-11-30): the page knows where it came from, so Back closes it onto the player
     * instead of the screen the player was opened from. Only the page opened from the player carries it; the pages
     * opened from it (an artist from an album) do not.
     */
    val fromPlayer: Boolean = false
)

/** The library lists the Music tab keeps while another tab is shown (5a-5). */
private val KEPT_KINDS = setOf(BrowseKind.FAVOURITES, BrowseKind.DOWNLOADED, BrowseKind.PLAYLISTS)  // «Все» is a level above the kept Downloaded page

/**
 * What of the Music tab's [stack] outlives a tab switch (5a-5, row 5): its Liked / Downloaded / Playlists page and the
 * playlist opened from Playlists. Other pages close, as before. Pure.
 */
internal fun keptPages(stack: List<CatalogPageState>): List<CatalogPageState> {
    val root = stack.firstOrNull() ?: return emptyList()
    val page = root.page as? CatalogPage.Browse ?: return emptyList()
    if (page.kind !in KEPT_KINDS) return emptyList()
    val playlist = stack.getOrNull(1)?.takeIf { page.kind == BrowseKind.PLAYLISTS && it.page is CatalogPage.Playlist }
    return listOfNotNull(root, playlist)
}

/**
 * The catalog pages [tab] (a `MainTab.route`) draws: the [stack] while it is that tab's ([stackTab]); else the Music
 * tab draws what it [parked] and any other tab its own root. So a tab never shows another's page, also while the two
 * cross-fade. Pure.
 */
internal fun catalogPagesFor(
    tab: String,
    stackTab: String?,
    stack: List<CatalogPageState>,
    parked: List<CatalogPageState>
): List<CatalogPageState> = when {
    tab == stackTab || stackTab == null && stack.isNotEmpty() -> stack
    tab == MainTab.LIBRARY.route -> parked
    else -> emptyList()
}

/**
 * Artist and album pages, opened from search and the track menu, and the Jellyfin library's lists and pages
 * (step 22). They stack: artist → album → artist…, and Back returns through them.
 */
@HiltViewModel
class CatalogViewModel internal constructor(
    private val repository: CatalogRepository,
    private val player: CatalogPlayer,
    private val playRequests: org.tegro.yamp.data.player.PlayRequests,
    private val registry: ProviderRegistry,
    private val jellyfinAccounts: JellyfinAccountStore,
    private val folderPins: org.tegro.yamp.data.folders.FolderPins,
    private val downloads: CatalogDownloads,
    private val accountContext: org.tegro.yamp.data.account.AccountContext,
    /** Whether there is a network: a likes page that failed asks again when it returns. */
    online: Flow<Boolean>,
    /** The Yandex accounts the service says have no Plus (`AccountId.value`). */
    private val plusMissing: Flow<Set<String>>,
    /** Keeps the Music tab's list page over a process restore. */
    private val saved: SavedStateHandle
) : ViewModel() {

    // Narrow seams instead of the player and the download manager, so a test can build it
    @Inject
    constructor(
        repository: CatalogRepository,
        playbackController: PlaybackController,
        playRequests: org.tegro.yamp.data.player.PlayRequests,
        registry: ProviderRegistry,
        jellyfinAccounts: JellyfinAccountStore,
        folderPins: org.tegro.yamp.data.folders.FolderPins,
        downloadManager: org.tegro.yamp.data.network.TrackDownloadManager,
        itemDownloads: org.tegro.yamp.data.download.ItemDownloads,
        downloadedLibrary: org.tegro.yamp.data.download.DownloadedLibrary,
        accountContext: org.tegro.yamp.data.account.AccountContext,
        networkMonitor: org.tegro.yamp.data.network.NetworkMonitor,
        authRepository: org.tegro.yamp.domain.repository.AuthRepository,
        savedState: SavedStateHandle
    ) : this(
        repository,
        object : CatalogPlayer {
            override fun playInAccount(account: AccountId, tracks: List<Track>, startId: String?, source: PlaylistSource) =
                playbackController.playInAccount(account, tracks, startId, source)
            override fun playTrack(trackId: String, tracks: List<Track>, source: PlaylistSource) =
                playbackController.playTrack(trackId, tracks, source)
            override fun playAllLiked(shuffle: Boolean) = playbackController.playAllLikedTracks(shuffle)
        },
        playRequests, registry, jellyfinAccounts, folderPins, AppCatalogDownloads(downloadManager, itemDownloads, downloadedLibrary),
        accountContext, networkMonitor.isConnectedFlow,
        authRepository.allAccounts.map { list -> list.filter { it.plusMissing }.map { it.accountId().value }.toSet() },
        savedState
    )

    private val _stack = MutableStateFlow<List<CatalogPageState>>(emptyList())
    val stack: StateFlow<List<CatalogPageState>> = _stack.asStateFlow()

    /** The tab [stack] belongs to (a `MainTab.route`); null until the first [showTab]. */
    private val _stackTab = MutableStateFlow<String?>(null)
    val stackTab: StateFlow<String?> = _stackTab.asStateFlow()

    /** The Music tab's kept pages while another tab is shown ([keptPages]). */
    private val _parked = MutableStateFlow<List<CatalogPageState>>(emptyList())
    val parked: StateFlow<List<CatalogPageState>> = _parked.asStateFlow()

    /** The files on the device, for the downloaded badges. */
    val downloadedIds: StateFlow<Set<String>> get() = downloads.savedIds

    /** The complete downloaded items (folders, albums, artists, playlists) of every account: the badge of their rows and cards (5c-1). */
    val downloadedItems: StateFlow<Set<String>> = downloads.completeItems
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Pinned folders per account key (Phase 4b): the folder pages put them on top and mark them. */
    val pins: StateFlow<Map<String, List<org.tegro.yamp.data.folders.PinnedFolder>>> = folderPins.pins

    /**
     * A breadcrumb (Phase 4b): back to that level — through the stack when it is there, else (a folder opened from
     * Home's pins) the folder levels on top give way to it.
     */
    fun jumpTo(page: FolderPage) {
        val stack = _stack.value
        val at = stack.indexOfLast { it.page == page }
        if (at >= 0) {
            _stack.value = stack.take(at + 1)
            return
        }
        val keep = stack.dropLastWhile { it.page is FolderPage }
        _stack.value = keep
        open(page)
    }

    /**
     * Another tab is on screen: its pages are not this one's, so the stack closes — except what the Music tab keeps
     * ([keptPages]), which comes back with it, read again. The same tab again (the screen rebuilt) changes nothing.
     */
    fun showTab(tab: String) {
        val previous = _stackTab.value
        if (previous == tab) return
        val library = MainTab.LIBRARY.route
        if (previous == library) _parked.value = keptPages(_stack.value)
        if (previous != null) _stack.value = emptyList()
        _stackTab.value = tab
        pruneWatchers()
        if (tab == library && _stack.value.isEmpty()) {
            // An account signed out meanwhile has no pages any more
            val kept = _parked.value.takeWhile { state -> state.page.account?.let(registry::provider) != null }
            _parked.value = emptyList()
            _stack.value = kept
            kept.forEach { load(it.page) }
        }
        persist()
    }

    /** Play / Shuffle on a folder: all its tracks (subfolders too) as one queue of its account (Phase 4b). */
    fun playFolder(account: AccountId, folderId: String, shuffle: Boolean) {
        val provider = registry.provider(account)?.folders ?: return
        viewModelScope.launch {
            val tracks = (provider.tracks(org.tegro.yamp.data.folders.folderRefOf(account, folderId)) as? Outcome.Ok)?.value
            if (tracks.isNullOrEmpty()) return@launch
            val queue = if (shuffle) tracks.shuffled() else tracks
            playRequests.userStarted()
            player.playInAccount(account, queue, null, PlaylistSource.SEARCH)
        }
    }

    private var retryJob: Job? = null

    fun openArtist(id: String, name: String) = open(CatalogPage.Artist(id, name))

    fun openAlbum(id: String, title: String) = open(CatalogPage.Album(id, title))

    /**
     * The album of [track] in its own provider. [from]: the account of the page, row or queue it was opened from, kept
     * when the track fits it (5a-5); else the one the track's ref names.
     */
    fun openTrackAlbum(track: Track, from: AccountId? = null) {
        val album = track.album ?: return
        val ref = album.ref ?: return
        val account = from?.takeIf { track.ref.fitsQueueOf(it) } ?: accountContext.accountOf(track.ref)
        open(CatalogPage.Album(ref.id, album.title.orEmpty(), account), fromPlayer = true)
    }

    /** The first listed artist of [track] that has a ref and a name — the one the track's row names; [from] as above. */
    fun openTrackArtist(track: Track, from: AccountId? = null) {
        val artist = track.artists.firstOrNull { it.ref != null && it.name.isNotBlank() } ?: return
        val ref = artist.ref ?: return
        val account = from?.takeIf { track.ref.fitsQueueOf(it) } ?: accountContext.accountOf(track.ref)
        open(CatalogPage.Artist(ref.id, artist.name, account), fromPlayer = true)
    }

    /** An album's artist (the album menu's "Open artist"): [from] (the album's list) when the ref fits it. */
    fun openArtist(ref: MediaRef, name: String, from: AccountId? = null) =
        open(CatalogPage.Artist(ref.id, name, from?.takeIf { ref.fitsQueueOf(it) } ?: accountContext.accountOf(ref)))

    /**
     * A Yandex artist or album page always has an account: its header names it and everything on it acts there. A row
     * tapped before the accounts were known (the placeholder section) is the account in context's.
     */
    private fun withAccount(page: CatalogPage): CatalogPage = when {
        page is CatalogPage.Browse && page.account == AccountId.yandex("") ->
            accountContext.current()?.let { page.copy(account = it) } ?: page
        page.account != null -> page
        page is CatalogPage.Artist -> page.copy(account = accountContext.current())
        page is CatalogPage.Album -> page.copy(account = accountContext.current())
        else -> page
    }

    /** Pushes [page]; [fromPlayer] marks a page the player's ⋮ opened, which Back closes onto the player. */
    fun open(page: CatalogPage, fromPlayer: Boolean = false) = push(withAccount(page), fromPlayer)

    private fun push(page: CatalogPage, fromPlayer: Boolean) {
        if (_stack.value.lastOrNull()?.page == page) return
        _stack.update { it + newState(page, fromPlayer) }
        persist()
        load(page)
    }

    private fun newState(page: CatalogPage, fromPlayer: Boolean = false) = CatalogPageState(
        page,
        serverName = page.account?.let(::serverName),
        accountLabel = page.account?.let(::sharedServerLabel),
        hearts = isLikes(page) && page.account?.let(registry::provider)?.favorites.heartsTracks(),
        fromPlayer = fromPlayer
    )

    fun retry() {
        val top = _stack.value.lastOrNull() ?: return
        replace(top.page) { it.copy(isLoading = it.browse == null && it.album == null && it.artist == null && it.playlist == null && it.folder == null && it.tracks == null, failed = false, refused = false) }
        load(top.page)
    }

    fun back() {
        _stack.update { it.dropLast(1) }
        pruneWatchers()
        persist()
    }

    fun closeAll() {
        _stack.value = emptyList()
        pruneWatchers()
        persist()
    }

    /** Saves which list page the Music tab holds (its kind, account and title), for a process restore. */
    private fun persist() {
        val kept = when (_stackTab.value) {
            null -> return
            MainTab.LIBRARY.route -> keptPages(_stack.value)
            else -> _parked.value
        }
        val page = kept.firstOrNull()?.page as? CatalogPage.Browse
        saved[KEY_KIND] = page?.kind?.name
        saved[KEY_ACCOUNT] = page?.account?.value
        saved[KEY_TITLE] = page?.title
    }

    private fun restored(): List<CatalogPageState> {
        val name = saved.get<String>(KEY_KIND)
        val kind = BrowseKind.entries.firstOrNull { it.name == name && it in KEPT_KINDS } ?: return emptyList()
        val account = saved.get<String>(KEY_ACCOUNT)?.let(::AccountId) ?: return emptyList()
        if (registry.provider(account) == null) return emptyList()
        return listOf(newState(CatalogPage.Browse(kind, saved.get<String>(KEY_TITLE).orEmpty(), account)))
    }

    /**
     * What a page on the stack follows, one watcher per page. A Playlists page follows its account's `changes` (5a-4):
     * an edit made anywhere — this page's «+», a row menu, the opened playlist, Save as playlist, a refresh that found
     * another list — reloads it in place. A Liked / Downloaded page follows the likes and the files ([watchLikes]).
     */
    private val watchers = mutableMapOf<CatalogPage, Job>()

    /** The Albums / Artists pages that show «Favourites» above «All» (5b step 6a): what each keeps to derive its list, and its heart watcher. */
    private val groupSources = mutableMapOf<CatalogPage, GroupSource>()
    private val groupWatchers = mutableMapOf<CatalogPage, Job>()

    init {
        _parked.value = restored()
        // A likes list that could not be read asks again by itself when the network returns (5a-5)
        viewModelScope.launch {
            online.collect { connected ->
                if (!connected) return@collect
                _stack.value.filter { it.failed && !it.refused && isLikes(it.page) }.forEach { state ->
                    replace(state.page) { it.copy(isLoading = true, failed = false) }
                    load(state.page)
                }
            }
        }
    }

    private fun isLikes(page: CatalogPage): Boolean =
        page is CatalogPage.Browse && (page.kind == BrowseKind.FAVOURITES || page.kind.isDownloaded)

    /**
     * A Liked / Downloaded page is live (5a-5): a sync, a like or an unlike anywhere and a file saved or removed show
     * at once; a Liked page also follows its account's download and its Plus. Lists are built off the main thread.
     */
    private fun watchLikes(page: CatalogPage.Browse, favorites: Favorites?) {
        if (watchers.containsKey(page)) return
        val account = page.account
        watchers[page] = viewModelScope.launch {
            if (favorites != null) launch {
                val saved = if (page.kind.isDownloaded) downloads.savedIds else flowOf(emptySet())
                combine(favorites.likedTracks, saved) { liked, ids -> liked to likesShown(page, liked, ids) }
                    .flowOn(Dispatchers.Default)
                    // A list not read yet is empty too: that is not "nothing here"
                    .collect { (liked, shown) -> replace(page) { if (it.tracks == null && liked.isEmpty()) it else it.withLikes(liked, shown) } }
            } else if (page.kind.isDownloaded) launch {
                downloads.savedIds.collect { ids ->
                    replace(page) { state -> state.liked?.let { state.copy(tracks = likesShown(page, it, ids)) } ?: state }
                }
            }
            if (page.kind == BrowseKind.DOWNLOADED) {
                launch { downloads.downloaded(account).collect { all -> replace(page) { it.copy(downloaded = all) } } }
            }
            if (page.kind == BrowseKind.FAVOURITES && account.provider != Provider.LOCAL) {
                launch { plusMissing.collect { missing -> replace(page) { it.copy(noPlus = account.value in missing) } } }
                launch { downloads.of(account).collect { download -> replace(page) { it.copy(download = download) } } }
            }
        }
    }

    private fun CatalogPageState.withLikes(liked: List<Track>, shown: List<Track>) =
        copy(liked = liked, tracks = shown, isLoading = false, failed = false, refused = false)

    private fun watchPlaylists(page: CatalogPage.Browse) {
        if (page.kind != BrowseKind.PLAYLISTS || watchers.containsKey(page)) return
        val provider = registry.provider(page.account) ?: return
        watchers[page] = viewModelScope.launch {
            // The signal's current value is the load that just happened; each later tick is a write
            provider.changes.drop(1).collect {
                // A page with «Favourites» above the rest reads both again (5b step 6b): an edit may rename, add or remove a favourite too
                val loaded = if (groupsFavourites(page, provider)) loadGrouped(page, provider)
                else browse(page, null).mapState { p -> { s: CatalogPageState -> s.copy(browse = BrowseList(p.items, p.next)) } }
                if (loaded is Outcome.Ok) {
                    replace(page) { loaded.value(it).copy(failed = false, isLoading = false) }
                    watchGroups(page)
                }
            }
        }
    }

    private fun pruneWatchers() {
        val open = _stack.value.map { it.page }.toSet()
        watchers.keys.filter { it !in open }.forEach { watchers.remove(it)?.cancel() }
        groupWatchers.keys.filter { it !in open }.forEach { groupWatchers.remove(it)?.cancel() }
        groupSources.keys.retainAll(open)
    }

    /** Liked, Downloaded or a playlist: a list of the account's own library. */
    private fun isLibraryList(page: CatalogPage): Boolean = page is CatalogPage.Playlist || isLikes(page)

    /** Plays [tracks] from [trackId] (or the first one, shuffled if asked). */
    fun play(tracks: List<Track>, trackId: String? = null, shuffle: Boolean = false) {
        val top = _stack.value.lastOrNull()
        val account = top?.page?.account
        if (top != null && account?.provider == Provider.YANDEX && isLibraryList(top.page)) {
            playLibraryList(top, account, tracks, trackId, shuffle)
            return
        }
        val queue = if (shuffle) tracks.shuffled() else tracks
        val start = trackId ?: queue.firstOrNull()?.id ?: return
        // A Jellyfin page plays in its account's own queue (step 23, D84), never in another account's; so does a page
        // of a Yandex account out of context (its Library section)
        val otherYandex = account != null && account.provider == Provider.YANDEX && account != accountContext.current()
        if (account != null && (otherYandex || account.provider != Provider.YANDEX)) {
            playRequests.userStarted()
            player.playInAccount(account, queue, start, PlaylistSource.SEARCH)
            return
        }
        playRequests.userStarted()
        player.playTrack(start, queue, PlaylistSource.SEARCH)
    }

    /**
     * Plays exactly [tracks] (5a-6, the Downloaded page): its Songs section from a tapped song, and Play / Shuffle over every download of
     * the account, in the account of the page. Never swaps the list for the account's likes, as a tap on the Likes section does.
     */
    fun playSection(tracks: List<Track>, trackId: String? = null, shuffle: Boolean = false) {
        val account = _stack.value.lastOrNull()?.page?.account ?: return
        val queue = if (shuffle) tracks.shuffled() else tracks
        val start = trackId ?: queue.firstOrNull()?.id ?: return
        playRequests.userStarted()
        if (account.provider == Provider.YANDEX && account == accountContext.current()) player.playTrack(start, queue, PlaylistSource.LIBRARY)
        else player.playInAccount(account, queue, start, PlaylistSource.LIBRARY)
    }

    /**
     * Liked, Downloaded or a playlist of any Yandex account is "My music" (5a-5, row 4): the account in context is
     * played as its own pages always did — Play / Shuffle on Liked is "play all liked" — any other in its own queue.
     * A tap on Downloaded queues all the likes from that track; Play / Shuffle there play what the page shows.
     */
    private fun playLibraryList(top: CatalogPageState, account: AccountId, tracks: List<Track>, trackId: String?, shuffle: Boolean) {
        val kind = (top.page as? CatalogPage.Browse)?.kind
        val list = if (kind?.isDownloaded == true && trackId != null) top.liked ?: tracks else tracks
        val queue = if (shuffle) list.shuffled() else list
        val start = trackId ?: queue.firstOrNull()?.id ?: return
        playRequests.userStarted()
        when {
            account != accountContext.current() -> player.playInAccount(account, queue, start, PlaylistSource.LIBRARY)
            kind == BrowseKind.FAVOURITES && trackId == null -> player.playAllLiked(shuffle)
            else -> player.playTrack(start, queue, PlaylistSource.LIBRARY)
        }
    }

    /**
     * The next page of the browse list on top, once its end comes into view. A grouped page (5b) skips its favourites in «All», so a
     * page may add nothing the list shows: the next one is read at once, up to the end, instead of waiting for a scroll that cannot happen.
     */
    fun loadMore() {
        val top = _stack.value.lastOrNull() ?: return
        val page = top.page as? CatalogPage.Browse ?: return
        val list = top.browse ?: return
        val next = list.next ?: return
        if (list.loadingMore) return
        replace(page) { it.copy(browse = list.copy(loadingMore = true)) }
        viewModelScope.launch {
            var cursor: Page.Cursor? = next
            while (cursor != null) {
                val source = groupSources[page]
                val more = browse(page, cursor)
                cursor = null
                if (groupSources[page] !== source) break
                when (more) {
                    is Outcome.Ok -> {
                        val items = more.value
                        if (source == null) {
                            replace(page) { state ->
                                val shown = state.browse ?: return@replace state
                                state.copy(browse = BrowseList(shown.items + items.items, items.next), offline = isOffline(page))
                            }
                        } else {
                            val before = source.allSize()
                            source.append(items.items, items.total)
                            val nothingNew = items.next != null && source.allSize() == before
                            val updated = source.list(items.next, loadingMore = nothingNew)
                            replace(page) { state -> if (state.browse == null) state else state.copy(browse = updated, offline = isOffline(page)) }
                            if (nothingNew) cursor = items.next
                        }
                    }
                    is Outcome.Err -> replace(page) { state ->
                        val shown = state.browse ?: return@replace state
                        state.copy(browse = shown.copy(loadingMore = false), offline = isOffline(page))
                    }
                }
            }
        }
    }

    private fun load(page: CatalogPage) {
        retryJob?.cancel()
        viewModelScope.launch {
            // Browse lists, folders and an account's playlists come through the account's provider, Yandex too (its liked
            // albums / artists, its playlists)
            val throughProvider = page is CatalogPage.Browse || page is FolderPage || (page is CatalogPage.Playlist && page.account != null)
            if (page.account?.provider.let { it == Provider.JELLYFIN || it == Provider.LOCAL } || throughProvider) loadFromProvider(page)
            else loadYandex(page)
        }
    }

    private suspend fun loadYandex(page: CatalogPage) {
        try {
            when (page) {
                is CatalogPage.Artist -> {
                    val artist = repository.artist(page.id, page.account).toArtistParts().toArtistPage()
                    replace(page) { it.copy(artist = artist, isLoading = false) }
                }
                is CatalogPage.Album -> {
                    val album = repository.album(page.id, page.account).toAlbum()
                    replace(page) { it.copy(album = album, isLoading = false) }
                }
                is CatalogPage.Playlist, is CatalogPage.Browse, is FolderPage -> replace(page) { it.copy(isLoading = false, failed = true) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("CatalogViewModel", "Loading $page failed", e)
            val refused = providerErrorOf(e) is ProviderError.Unavailable
            val stored = storedPage(page)
            if (stored != null) replace(page) { stored(it).copy(isLoading = false, failed = false) }
            else replace(page) { it.copy(isLoading = false, failed = true, refused = refused) }
        }
    }

    /** A Jellyfin page through its account's provider; a page shown from the cache retries by itself. */
    private suspend fun loadFromProvider(page: CatalogPage) {
        val provider = page.account?.let(registry::provider)
        if (provider == null) {
            replace(page) { it.copy(isLoading = false, failed = true) }
            return
        }
        val ref = { kind: String -> MediaRef(refProvider(page), kind, page.id) }
        val favorites = provider.favorites
        val library = provider.library
        val likes = (page as? CatalogPage.Browse)?.takeIf(::isLikes)
        if (likes != null && library != null) {
            watchLikes(likes, favorites)
            if (favorites != null) {
                loadLikes(likes, library, favorites)
                return
            }
        }
        val loaded: Outcome<(CatalogPageState) -> CatalogPageState> = when (page) {
            is CatalogPage.Album -> provider.catalog?.album(ref(JellyfinRefs.KIND_ALBUM)).orMissing().let { o -> o.mapState { a -> { s -> s.copy(album = a) } } }
            is CatalogPage.Artist -> provider.catalog?.artist(ref(JellyfinRefs.KIND_ARTIST)).orMissing().let { o ->
                o.mapState { a -> { s -> s.copy(artist = ArtistPage(a.artist, a.popularTracks, a.albums)) } }
            }
            is CatalogPage.Playlist -> {
                // A Yandex playlist's tracks are read by the playlist screen itself (revision, offline copy, the
                // failure's reason): the page only needs the entry of the list
                val found = if (page.account.provider == Provider.YANDEX) listedPlaylist(provider, ref(JellyfinRefs.KIND_PLAYLIST), page.title)
                else provider.catalog?.playlist(ref(JellyfinRefs.KIND_PLAYLIST)).orMissing()
                found.mapState { p -> { s -> s.copy(playlist = p) } }
            }
            is CatalogPage.Browse -> when (page.kind) {
                BrowseKind.FAVOURITES, BrowseKind.DOWNLOADED, BrowseKind.DOWNLOADED_LIKES -> library?.likedTracks().orMissing().mapState { liked ->
                    val shown = likesShown(page, liked, downloads.savedIds.value)
                    val change: (CatalogPageState) -> CatalogPageState = { s -> s.copy(liked = liked, tracks = shown) }
                    change
                }
                BrowseKind.ALBUMS, BrowseKind.ARTISTS, BrowseKind.PLAYLISTS ->
                    if (groupsFavourites(page, provider)) loadGrouped(page, provider)
                    else browse(page, null).mapState { p -> { s -> s.copy(browse = BrowseList(p.items, p.next)) } }
                else -> browse(page, null).mapState { p -> { s -> s.copy(browse = BrowseList(p.items, p.next)) } }
            }
            is FolderPage -> {
                val folders = provider.folders
                val level = when {
                    folders == null -> null
                    page.folderId == null -> folders.root()
                    else -> folders.level(ref(JellyfinRefs.KIND_FOLDER))
                }
                level.orMissing().mapState { l -> { s -> s.copy(folder = l) } }
            }
        }
        if (loaded is Outcome.Ok && page is CatalogPage.Browse) watchPlaylists(page)
        val offline = isOffline(page)
        // 5a-6: an item the account downloaded opens offline from its stored members
        val stored = if (loaded is Outcome.Err) storedPage(page) else null
        replace(page) { state ->
            when {
                stored != null -> stored(state).copy(isLoading = false, failed = false, offline = offline)
                loaded is Outcome.Ok -> loaded.value(state).copy(isLoading = false, failed = false, offline = offline)
                loaded is Outcome.Err -> state.copy(
                    isLoading = false, failed = true, offline = offline, refused = loaded.error is ProviderError.Unavailable
                )
                else -> state
            }
        }
        if (loaded is Outcome.Ok && page is CatalogPage.Browse) watchGroups(page)
        if (offline) retryLater(page)
    }

    /**
     * Whether [page] shows «Favourites» above the rest (5b steps 6a and 6b): the Albums and Artists pages of Jellyfin and This device, and the
     * Playlists page of those two and of a Yandex account that can favourite playlists. On the first two the list is the whole library and
     * the favourites are a part of it; on a Yandex Playlists page the favourites are other users' playlists above the account's own. A Yandex
     * Albums / Artists page is its liked items only: nothing to group.
     */
    private fun groupsFavourites(page: CatalogPage.Browse, provider: MusicProvider): Boolean {
        val favorites = provider.favorites ?: return false
        if (provider.browse == null) return false
        val service = page.account.provider
        return when (page.kind) {
            BrowseKind.ALBUMS, BrowseKind.ARTISTS -> service == Provider.JELLYFIN || service == Provider.LOCAL
            BrowseKind.PLAYLISTS -> service == Provider.JELLYFIN || service == Provider.LOCAL ||
                service == Provider.YANDEX && FavKind.PLAYLIST in favorites.supports
            else -> false
        }
    }

    /**
     * A page with «Favourites» and the rest: the first page and the account's favourites are read together. Jellyfin reads the favourites
     * whole from the server (the list is paged, a favourite can be on a page not read yet); Yandex reads the playlists of other users it
     * liked (apart from the own list); This device has the whole list at once and only asks which of them are favourites. A favourites
     * list that cannot be read leaves the plain list (the next load asks again) — it must not break the page.
     */
    private suspend fun loadGrouped(page: CatalogPage.Browse, provider: MusicProvider): Outcome<(CatalogPageState) -> CatalogPageState> {
        val favorites = provider.favorites ?: return Outcome.Err(ProviderError.NotFound)
        val kind = when (page.kind) {
            BrowseKind.ALBUMS -> FavKind.ALBUM
            BrowseKind.ARTISTS -> FavKind.ARTIST
            else -> FavKind.PLAYLIST
        }
        val local = page.account.provider == Provider.LOCAL
        val separate = page.kind == BrowseKind.PLAYLISTS && page.account.provider == Provider.YANDEX
        val (first, read) = coroutineScope {
            val read = async { if (local) null else readFavourites(page, provider) }
            browse(page, null) to read.await()
        }
        val firstPage = when (first) {
            is Outcome.Err -> return first
            is Outcome.Ok -> first.value
        }
        val source = when {
            local -> GroupSource(kind, byName = false, read = emptyList(), FavouriteMembers(favorites.favouriteIds(kind).first().mapTo(HashSet()) { it.value }))
            read is Outcome.Ok -> GroupSource(kind, byName = !separate, read = read.value, FavouriteMembers(read.value.mapTo(HashSet()) { it.key }), separate = separate)
            else -> null
        }
        val list = if (source == null) {
            groupSources.remove(page)
            BrowseList(firstPage.items, firstPage.next)
        } else {
            source.append(firstPage.items, firstPage.total)
            groupSources[page] = source
            source.list(firstPage.next)
        }
        val change: (CatalogPageState) -> CatalogPageState = { s -> s.copy(browse = list) }
        return Outcome.Ok(change)
    }

    private suspend fun readFavourites(page: CatalogPage.Browse, provider: MusicProvider): Outcome<List<BrowseItem>> {
        val browse = provider.browse ?: return Outcome.Err(ProviderError.NotFound)
        return when (page.kind) {
            BrowseKind.ALBUMS -> browse.favouriteAlbums().mapState { albums -> albums.map(BrowseItem::OfAlbum) }
            BrowseKind.PLAYLISTS -> browse.favouritePlaylists().mapState { playlists -> playlists.map(BrowseItem::OfPlaylist) }
            else -> browse.favouriteArtists().mapState { artists -> artists.map(BrowseItem::OfArtist) }
        }
    }

    /**
     * A grouped page follows its account's hearts (5b): an item favourited or un-favourited anywhere — a row's menu, a header heart,
     * another page — changes group at once, no reload, the list keeps its place. One watcher per page, started again by every load
     * (a load is a new point to measure from, [FavouriteMembers]). A Yandex Playlists page whose heart made a favourite it has not
     * read (a playlist of someone else, not among its own) reads the favourites again.
     */
    private fun watchGroups(page: CatalogPage.Browse) {
        groupWatchers.remove(page)?.cancel()
        val source = groupSources[page] ?: return
        val provider = registry.provider(page.account) ?: return
        val favorites = provider.favorites ?: return
        groupWatchers[page] = viewModelScope.launch {
            favorites.favouriteIds(source.kind).collect { ids ->
                if (source.members.update(ids.mapTo(HashSet()) { it.value })) {
                    if (source.needsRead()) (readFavourites(page, provider) as? Outcome.Ok)?.let { source.reread(it.value) }
                    replace(page) { state ->
                        val shown = state.browse ?: return@replace state
                        state.copy(browse = source.list(shown.next, shown.loadingMore))
                    }
                }
            }
        }
    }

    /**
     * The page of an item the account downloaded, built from its stored members when the service cannot be reached (docs/downloads.md,
     * "Downloaded page": offline the item's page shows its full track list, the songs that are not here greyed). A folder is one flat
     * list. Null when the page is no downloaded item of that account.
     */
    private suspend fun storedPage(page: CatalogPage): ((CatalogPageState) -> CatalogPageState)? {
        val account = page.account ?: return null
        val kind = when (page) {
            is CatalogPage.Album -> Downloads.ALBUM to "album"
            is CatalogPage.Artist -> Downloads.ARTIST to "artist"
            is CatalogPage.Playlist -> Downloads.PLAYLIST to "playlist"
            is FolderPage -> if (page.folderId == null) return null else Downloads.FOLDER to "folder"
            is CatalogPage.Browse -> return null
        }
        val ref = MediaRef(refProvider(page), kind.second, page.id)
        val item = downloads.stored(account, kind.first, ref.value) ?: return null
        val tracks = item.tracks
        val cover = tracks.firstNotNullOfOrNull { it.cover }
        return when (page) {
            is CatalogPage.Album -> { s -> s.copy(album = Album(ref, item.origin.title, emptyList(), cover, null, tracks.size, tracks)) }
            is CatalogPage.Artist -> { s -> s.copy(artist = ArtistPage(Artist(ref, item.origin.title, cover), tracks, emptyList())) }
            is CatalogPage.Playlist -> { s -> s.copy(playlist = Playlist(ref, item.origin.title, tracks.size, cover, false, tracks)) }
            is FolderPage -> { s -> s.copy(folder = org.tegro.yamp.domain.media.FolderLevel(emptyList(), tracks)) }
            is CatalogPage.Browse -> null
        }
    }

    /**
     * A Yandex playlist's entry of the list: the account's own, else — one of another user the account liked (5b step 6b) — the entry of
     * its liked list. When that list cannot be read (offline) the page is built from its title alone: the tracks have their own load, and
     * a copy saved earlier still opens. A playlist that is in neither list is gone.
     */
    private suspend fun listedPlaylist(provider: MusicProvider, ref: MediaRef, title: String): Outcome<Playlist> {
        val own = provider.library?.playlists().orMissing()
        if (own is Outcome.Ok) own.value.firstOrNull { it.ref == ref }?.let { return Outcome.Ok(it) }
        if (!provider.account.isForeignPlaylist(ref)) return if (own is Outcome.Err) own else Outcome.Err(ProviderError.NotFound)
        return when (val liked = provider.browse?.favouritePlaylists().orMissing()) {
            is Outcome.Ok -> liked.value.firstOrNull { it.ref == ref }.orMissing()
            is Outcome.Err -> Outcome.Ok(Playlist(ref, title, 0, null, isPublic = false))
        }
    }

    private fun likesShown(page: CatalogPage.Browse, liked: List<Track>, savedIds: Set<String>): List<Track> =
        if (page.kind.isDownloaded) liked.filter { it.ref.id in savedIds } else liked

    /**
     * An account's Liked / Downloaded list with favourites of its own (5a-5): the held copy at once, then the service
     * is asked unless it was within [LIKES_TTL_MS]. A list never read stays loading until then, and says so when that
     * fails: it is not "nothing here".
     */
    private suspend fun loadLikes(page: CatalogPage.Browse, library: Library, favorites: Favorites) {
        suspend fun read() = withContext(Dispatchers.Default) { library.likedTracks() }
        suspend fun show() {
            val liked = (read() as? Outcome.Ok)?.value ?: return
            val shown = likesShown(page, liked, downloads.savedIds.value)
            replace(page) { it.withLikes(liked, shown) }
        }
        val held = (read() as? Outcome.Ok)?.value
        val known = !held.isNullOrEmpty() || favorites.isLoaded()
        if (known) show()
        when (val read = favorites.refresh(if (known) LIKES_TTL_MS else 0L)) {
            is Outcome.Ok -> if (read.value || !known) show()
            is Outcome.Err -> if (!known) {
                replace(page) { it.copy(isLoading = false, failed = true, refused = read.error is ProviderError.Unavailable) }
            }
        }
    }

    /** While the server is away the page asks again by itself, as long as it is on top. */
    private fun retryLater(page: CatalogPage) {
        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            delay(RETRY_MS)
            if (_stack.value.lastOrNull()?.page == page) loadFromProvider(page)
        }
    }

    private suspend fun browse(page: CatalogPage.Browse, cursor: Page.Cursor?): Outcome<Page<BrowseItem>> {
        val browse = registry.provider(page.account)?.browse ?: return Outcome.Err(org.tegro.yamp.domain.provider.ProviderError.NotFound)
        return when (page.kind) {
            BrowseKind.ALBUMS -> browse.albums(cursor).pageOf(BrowseItem::OfAlbum)
            BrowseKind.ARTISTS -> browse.artists(cursor).pageOf(BrowseItem::OfArtist)
            BrowseKind.PLAYLISTS -> browse.playlists(cursor).pageOf(BrowseItem::OfPlaylist)
            BrowseKind.GENRES -> browse.genres(cursor).pageOf(BrowseItem::OfGenre)
            BrowseKind.GENRE_ALBUMS -> browse.genreAlbums(MediaRef(refProvider(page), JellyfinRefs.KIND_GENRE, page.genreId.orEmpty()), cursor)
                .pageOf(BrowseItem::OfAlbum)
            BrowseKind.FAVOURITES, BrowseKind.DOWNLOADED, BrowseKind.DOWNLOADED_LIKES -> Outcome.Ok(Page(emptyList()))
        }
    }

    private fun isOffline(page: CatalogPage): Boolean =
        page.account?.let(registry::provider)?.reachable?.value == false

    /** `jellyfin@<server>` of the page's account; `local` for "This device"; `yandex` for a Yandex account's. */
    private fun refProvider(page: CatalogPage): String = when (page.account?.provider) {
        Provider.JELLYFIN -> page.account?.let(jellyfinAccounts::account)?.let { JellyfinRefs(it.serverId).provider }.orEmpty()
        Provider.LOCAL -> org.tegro.yamp.provider.local.LocalRefs.PROVIDER
        null -> ""
        else -> MediaRef.PROVIDER_YANDEX
    }

    private fun serverName(account: AccountId): String? = jellyfinAccounts.account(account)?.serverName?.ifBlank { null }

    /** "user · server" while another signed-in account is on [account]'s server; else the server's name says enough. */
    private fun sharedServerLabel(account: AccountId): String? {
        val own = jellyfinAccounts.account(account) ?: return null
        if (jellyfinAccounts.accounts.value.count { it.serverId == own.serverId } < 2) return null
        return listOf(own.userName, own.serverName).filter { it.isNotBlank() }.joinToString(" · ")
    }

    private fun replace(page: CatalogPage, change: (CatalogPageState) -> CatalogPageState) =
        _stack.update { list -> list.map { if (it.page == page) change(it) else it } }

    private companion object {
        const val RETRY_MS = 15_000L
        const val KEY_KIND = "library_page_kind"
        const val KEY_ACCOUNT = "library_page_account"
        const val KEY_TITLE = "library_page_title"
        const val LIKES_TTL_MS = 5 * 60_000L

        fun <T> Outcome<T>?.orMissing(): Outcome<T> = this ?: Outcome.Err(org.tegro.yamp.domain.provider.ProviderError.NotFound)

        fun Playlist?.orMissing(): Outcome<Playlist> =
            this?.let { Outcome.Ok(it) } ?: Outcome.Err(org.tegro.yamp.domain.provider.ProviderError.NotFound)

        inline fun <T, R> Outcome<T>.mapState(map: (T) -> R): Outcome<R> = when (this) {
            is Outcome.Ok -> Outcome.Ok(map(value))
            is Outcome.Err -> this
        }

        inline fun <T> Outcome<Page<T>>.pageOf(item: (T) -> BrowseItem): Outcome<Page<BrowseItem>> = when (this) {
            is Outcome.Ok -> Outcome.Ok(Page(value.items.map(item), value.next, value.total))
            is Outcome.Err -> this
        }
    }
}

/** What the catalog pages ask the player to do. */
internal interface CatalogPlayer {
    /** [tracks] from [startId] in [account]'s own queue. */
    fun playInAccount(account: AccountId, tracks: List<Track>, startId: String?, source: PlaylistSource)

    /** [trackId] out of [tracks] in the active queue (the account in context). */
    fun playTrack(trackId: String, tracks: List<Track>, source: PlaylistSource)

    /** The Liked page's Play / Shuffle for the account in context: all its likes. */
    fun playAllLiked(shuffle: Boolean)
}

/** The provider of [page] is an account of another service than Yandex — Jellyfin or "This device": no likes, no radio. */
val CatalogPage.isOtherService: Boolean get() = account?.provider.let { it == Provider.JELLYFIN || it == Provider.LOCAL }
