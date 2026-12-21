package org.tegro.yamp.presentation.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tegro.yamp.R
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import javax.inject.Inject

/** A row of an account's Library section (canvas `hj-lib`), in order. */
enum class LibraryRow { LIKED, PLAYLISTS, ALBUMS, ARTISTS, GENRES, DOWNLOADED, FOLDERS }

/**
 * The rows an account of [provider] has: Liked / Favourites · Playlists · Albums · Artists · Genres · Downloaded
 * (· Folders). Genres (S4) come after Artists and only where the provider has any — Jellyfin and This device; Yandex
 * has no library genres. "This device" (canvas `lo-lib`): Favourites (once there are some) · Playlists (once there are
 * some — no M3U in Stage 1) · Albums · Artists · Genres (once there are some) · Folders, no Downloaded (everything is
 * on the device). Pure.
 *
 * Playlists (5a-4): shown while the account has playlists **or can create one** ([canCreatePlaylist]: its
 * `PlaylistEdit.supports` has CREATE), so an empty account reaches its page and the «+»; it hides only for an account
 * with none that cannot create (a read-only Jellyfin server). A count not known yet shows the row, as before.
 */
fun libraryRows(
    provider: Provider,
    counts: Map<LibraryRow, Int> = emptyMap(),
    canCreatePlaylist: Boolean = false
): List<LibraryRow> = when (provider) {
    Provider.JELLYFIN -> LibraryRow.entries.filter { row ->
        when (row) {
            LibraryRow.GENRES -> (counts[row] ?: 0) > 0
            LibraryRow.PLAYLISTS -> canCreatePlaylist || (counts[row] ?: 1) > 0
            else -> true
        }
    }
    Provider.LOCAL -> LibraryRow.entries.filter { row ->
        when (row) {
            LibraryRow.PLAYLISTS -> canCreatePlaylist || (counts[row] ?: 0) > 0
            LibraryRow.LIKED, LibraryRow.GENRES -> (counts[row] ?: 0) > 0
            LibraryRow.DOWNLOADED -> false
            else -> true
        }
    }
    Provider.YANDEX -> LibraryRow.entries - LibraryRow.FOLDERS - LibraryRow.GENRES
}

/** The account headers show only with more than one section: one account's rows need no name over them (user, gap (e)). */
fun showsAccountHeaders(sections: List<AccountLibrary>): Boolean = sections.size > 1

/**
 * One signed-in account's section of the Library (gap (e), revises D33 — see kb/decisions.md D89): its rows with its
 * own counts (null: not known yet), nothing summed across accounts. [name] / [service] head the section.
 */
data class AccountLibrary(
    val account: AccountId,
    val name: String,
    val service: String,
    val counts: Map<LibraryRow, Int> = emptyMap(),
    /** Jellyfin with one account: "Recently added" under the rows. */
    val recent: List<Album> = emptyList(),
    /** The single-account Yandex recent grid plays from the same snapshot it displays. */
    val liked: List<Track> = emptyList(),
    val loading: Boolean = false,
    val loadFailed: Boolean = false,
    val countsFailed: Boolean = false,
    /** "This device": the scan in progress and the volumes not connected (canvas `lo-lib`, the status line). */
    val local: org.tegro.yamp.data.provider.local.LocalOverview? = null,
    /** The account's playlist capability has CREATE (5a-4): its Playlists row stays at 0. */
    val canCreatePlaylist: Boolean = false
) {
    val rows: List<LibraryRow> get() = account.provider?.let { libraryRows(it, counts, canCreatePlaylist) }.orEmpty()
}

/**
 * What an account has downloaded, as its Downloaded page counts it: its liked songs that have a file ([saved] are the files on the
 * device) and the songs its items hold ([itemTracks]: songs, albums, artists, playlists, folders), each once
 * (docs/downloads.md, "An account's downloads").
 */
internal fun downloadedCountOf(likedIds: Collection<String>, saved: Set<String>, itemTracks: Set<String>): Int =
    (likedIds.filter { it in saved } + itemTracks).toSet().size

/** One independent section per signed-in account, in directory order. */
@HiltViewModel
class JellyfinLibraryViewModel internal constructor(
    private val registry: ProviderRegistry,
    private val downloads: TrackDownloadManager,
    private val playRequests: PlayRequests,
    private val signedIn: org.tegro.yamp.data.account.SignedInAccounts,
    /** "This device" at a glance ([org.tegro.yamp.data.provider.local.LocalOverviewModel.overview]). */
    private val localOverview: StateFlow<org.tegro.yamp.data.provider.local.LocalOverview>,
    /** Starts a queue of [tracks] in [account] (the player's `playInAccount`). */
    private val playInAccount: (AccountId, List<org.tegro.yamp.domain.media.Track>) -> Unit
) : ViewModel() {

    // Narrow seams instead of the player and the local model themselves, so a test can build this view model (the
    // initialisation order mattered once: a property declared after `init` crashed the first open of the Music tab).
    @Inject
    constructor(
        registry: ProviderRegistry,
        downloads: TrackDownloadManager,
        playbackController: PlaybackController,
        playRequests: PlayRequests,
        signedIn: org.tegro.yamp.data.account.SignedInAccounts,
        localOverview: org.tegro.yamp.data.provider.local.LocalOverviewModel
    ) : this(
        registry, downloads, playRequests, signedIn,
        localOverview.overview, { account, tracks -> playbackController.playInAccount(account, tracks, null, PlaylistSource.LIBRARY) }
    )

    private val _sections = MutableStateFlow<List<AccountLibrary>>(emptyList())
    val sections: StateFlow<List<AccountLibrary>> = _sections.asStateFlow()
    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val messages = _messages.asSharedFlow()

    private val _refreshing = MutableStateFlow(false)
    /** True while a refresh is in flight (the pull-to-refresh indicator). */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()
    private var lastRefreshAt = 0L
    private var refreshInFlight = 0

    /**
     * A write to an account's library (a playlist made or deleted, 5a-4) counts again: the rows show the new numbers
     * without waiting for the next refresh. One watcher per signed-in account. Declared before `init`: its first collect runs at once.
     */
    private val changeWatchers = mutableMapOf<AccountId, kotlinx.coroutines.Job>()

    /** The liked ids each account was last counted with: its "Downloaded" follows the files without asking again. */
    private val countedLikes = mutableMapOf<AccountId, List<String>>()

    init {
        viewModelScope.launch {
            // The files or the items changed: every account's "Downloaded" is counted again, as the Downloaded page counts it
            combine(downloads.downloadedTrackIds, downloads.itemsChanged) { saved, _ -> saved }.collect { saved ->
                countedLikes.forEach { (account, ids) -> put(account, mapOf(LibraryRow.DOWNLOADED to downloadedCount(account, ids, saved))) }
            }
        }
        viewModelScope.launch {
            signedIn.accounts.collect { ordered ->
                val known = _sections.value.associateBy { it.account }
                val sections = ordered.map { owner ->
                    known[owner.id]?.copy(name = owner.displayName) ?: AccountLibrary(
                        owner.id, owner.displayName, owner.provider.name, loading = true,
                        local = localOverview.value.takeIf { owner.provider == Provider.LOCAL }
                    )
                }
                _sections.value = sections
                watchChanges(sections.map { it.account })
                if (sections.any { it.account !in known }) refresh()
            }
        }
        // "This device": its status line follows the scan and the volumes; a scan's result changes its counts
        viewModelScope.launch {
            var tracks = -1
            localOverview.collect { overview ->
                val local = AccountId.local()
                _sections.update { list -> list.map { if (it.account == local) it.copy(local = overview) else it } }
                if (overview.tracks != tracks) {
                    tracks = overview.tracks
                    if (_sections.value.any { it.account == local }) load(local)
                }
            }
        }
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun watchChanges(current: List<AccountId>) {
        changeWatchers.keys.filter { it !in current }.forEach { changeWatchers.remove(it)?.cancel() }
        countedLikes.keys.retainAll(current.toSet())
        current.filter { it !in changeWatchers }.forEach { account ->
            val provider = registry.provider(account) ?: return@forEach
            changeWatchers[account] = viewModelScope.launch {
                // a scan ticks the signal in bursts: one count after it settles
                // A likes sync or a heart changes the account's likes: those rows count again (5a-5)
                provider.favorites?.let { favorites ->
                    launch { favorites.likedIds.drop(1).debounce(WATCH_SETTLE_MS).collect { loadLiked(account, provider) } }
                }
                provider.changes.drop(1).debounce(WATCH_SETTLE_MS).collect { load(account) }
            }
        }
    }

    /** The Library tab's automatic check: asks again only when the last answer is older than [REFRESH_TTL_MS]. */
    fun refreshIfStale() {
        if (refreshDue(lastRefreshAt, System.currentTimeMillis())) refresh()
    }

    /** Asks every account for its counts again (the Library tab opened, or a pull to refresh). */
    fun refresh() {
        val accounts = _sections.value.map { it.account }
        if (accounts.isEmpty()) return
        lastRefreshAt = System.currentTimeMillis()
        refreshInFlight++
        _refreshing.value = true
        viewModelScope.launch {
            try {
                kotlinx.coroutines.coroutineScope {
                    accounts.forEach { account -> launch { load(account) } }
                }
            } finally {
                refreshInFlight--
                if (refreshInFlight == 0) _refreshing.value = false
            }
        }
    }

    private suspend fun load(account: AccountId) {
        val provider = registry.provider(account) ?: return updateSection(account) { it.copy(loading = false, loadFailed = true) }
        val canCreate = provider.playlistEdit?.supports?.contains(PlaylistOp.CREATE) == true
        updateSection(account) { it.copy(canCreatePlaylist = canCreate) }
        // Cached favourites must not wait behind a slow server's album and artist requests.
        loadLiked(account, provider)
        if (registry.provider(account) !== provider) return
        val counts = provider.browse?.counts()?.getOrNull()
        if (registry.provider(account) !== provider) return
        updateSection(account) { it.copy(countsFailed = counts == null) }
        counts?.let { c ->
            put(account, mapOf(LibraryRow.ALBUMS to c.albums, LibraryRow.ARTISTS to c.artists, LibraryRow.PLAYLISTS to c.playlists, LibraryRow.GENRES to c.genres))
        }
        if (account.provider == Provider.YANDEX) return
        provider.folders?.root()?.getOrNull()?.let {
            if (registry.provider(account) !== provider) return
            put(account, mapOf(LibraryRow.FOLDERS to it.folders.size))
        }
        provider.browse?.recentAlbums(RECENT)?.getOrNull()?.let { recent ->
            if (registry.provider(account) === provider) updateSection(account) { it.copy(recent = recent) }
        }
    }

    private suspend fun loadLiked(account: AccountId, provider: MusicProvider) {
        val liked = provider.library?.likedTracks()?.getOrNull()
        if (registry.provider(account) !== provider) return
        updateSection(account) { section ->
            section.copy(
                liked = if (account.provider == Provider.YANDEX && liked != null) liked else section.liked,
                loading = false, loadFailed = liked == null
            )
        }
        if (liked == null) return
        countedLikes[account] = liked.map { it.ref.id }
        put(account, mapOf(LibraryRow.LIKED to liked.size, LibraryRow.DOWNLOADED to downloadedCount(account, countedLikes.getValue(account), downloads.downloadedTrackIds.value)))
    }

    private fun downloadedCount(account: AccountId, likedIds: List<String>, saved: Set<String>): Int =
        downloadedCountOf(likedIds, saved, downloads.itemTracksOf(account.value))

    private fun put(account: AccountId, counts: Map<LibraryRow, Int>) =
        updateSection(account) { it.copy(counts = it.counts + counts) }

    private fun updateSection(account: AccountId, change: (AccountLibrary) -> AccountLibrary) =
        _sections.update { list -> list.map { if (it.account == account) change(it) else it } }

    private var pendingPlay: kotlinx.coroutines.Job? = null

    /** The local all-files fallback applies only to a successfully read, empty favourites list. */
    fun playFavourites(account: AccountId, shuffle: Boolean) {
        pendingPlay?.cancel()
        val provider = registry.provider(account)
        pendingPlay = viewModelScope.launch {
            val favourites = provider?.library?.likedTracks()?.getOrNull()
            val tracks = if (provider != null && account.provider == Provider.LOCAL && favourites?.isEmpty() == true) {
                allLocal(provider)
            } else favourites
            val liked = tracks.orEmpty().filter { it.available }
            if (tracks == null || registry.provider(account) !== provider || liked.isEmpty()) {
                _messages.emit(if (tracks?.isEmpty() == true) R.string.library_section_empty else R.string.library_section_unavailable)
                return@launch
            }
            playRequests.userStarted()
            playInAccount(account, if (shuffle) liked.shuffled() else liked)
        }
    }

    /** Every track of "This device": each root folder's, in folder order. */
    private suspend fun allLocal(provider: MusicProvider): List<Track>? {
        val folders = provider.folders ?: return null
        val root = folders.root().getOrNull() ?: return null
        return root.folders.flatMap { folders.tracks(it.ref).getOrNull() ?: return null } + root.tracks
    }

    private companion object {
        const val RECENT = 6
        const val WATCH_SETTLE_MS = 750L
    }
}

/** The Library tab's automatic refresh: the data is fresh while younger than this; a pull always refreshes. */
internal const val REFRESH_TTL_MS = 5 * 60 * 1000L

internal fun refreshDue(lastAt: Long, now: Long, ttlMs: Long = REFRESH_TTL_MS): Boolean =
    lastAt <= 0L || now - lastAt >= ttlMs
