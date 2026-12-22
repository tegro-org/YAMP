package org.tegro.yamp.presentation.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.repository.AuthRepository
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
 * The Library's sections (and the car's Music columns) in the accounts' [order] (keys, Settings → Accounts, D90);
 * an account [order] does not hold yet follows, Yandex before Jellyfin. What [known] already counted is kept. Every
 * section is equal: none is marked, none is "the current one". Pure.
 */
fun librarySections(
    yandex: List<AccountLibrary>,
    jellyfin: List<AccountLibrary>,
    known: List<AccountLibrary> = emptyList(),
    order: List<String> = emptyList()
): List<AccountLibrary> {
    val counted = known.associateBy { it.account }
    val place = order.withIndex().associate { (i, key) -> key to i }
    return (yandex + jellyfin)
        .withIndex().sortedBy { (i, section) -> place[section.account.value] ?: (order.size + i) }.map { it.value }
        .map { section -> counted[section.account]?.let { section.copy(counts = it.counts, recent = it.recent, local = it.local, canCreatePlaylist = it.canCreatePlaylist) } ?: section }
}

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
    /** "This device": the scan in progress and the volumes not connected (canvas `lo-lib`, the status line). */
    val local: org.tegro.yamp.data.provider.local.LocalOverview? = null,
    /** The account's playlist capability has CREATE (5a-4): its Playlists row stays at 0. */
    val canCreatePlaylist: Boolean = false
) {
    val rows: List<LibraryRow> get() = libraryRows(account.provider ?: Provider.YANDEX, counts, canCreatePlaylist)

    /**
     * The section's Play / Shuffle (Phase 11 §3.6) have something to play: the account's liked / favourite tracks are known to be
     * some; "This device" also plays all its files when it has no favourites. A count not known yet (a list never read) is
     * nothing to play yet. Pure.
     */
    val hasMusicToPlay: Boolean
        get() = (counts[LibraryRow.LIKED] ?: 0) > 0 || (account.provider == Provider.LOCAL && (local?.tracks ?: 0) > 0)
}

/**
 * What an account has downloaded, as its Downloaded page counts it: its liked songs that have a file ([saved] are the files on the
 * device) and the songs its items hold ([itemTracks]: songs, albums, artists, playlists, folders), each once
 * (docs/downloads.md, "An account's downloads").
 */
internal fun downloadedCountOf(likedIds: Collection<String>, saved: Set<String>, itemTracks: Set<String>): Int =
    (likedIds.filter { it in saved } + itemTracks).toSet().size

/**
 * The Library tab's sections, one per signed-in account (gap (e)), in the accounts' order (D90). Every section's counts
 * come from its own account's provider (Jellyfin: the server, or its database while it is away; Yandex: its own lists, read
 * once its likes were read). Each section's Play / Shuffle is [playFavourites] for that account.
 */
@HiltViewModel
class JellyfinLibraryViewModel internal constructor(
    private val accounts: JellyfinAccountStore,
    /** [account]'s provider (the registry's); null when it is not signed in. */
    private val providerOf: (AccountId) -> org.tegro.yamp.domain.provider.MusicProvider?,
    private val authRepository: AuthRepository,
    private val downloads: TrackDownloadManager,
    private val playRequests: PlayRequests,
    private val signedIn: org.tegro.yamp.data.account.SignedInAccounts,
    /** "This device" at a glance ([org.tegro.yamp.data.provider.local.LocalOverviewModel.overview]). */
    private val localOverview: StateFlow<org.tegro.yamp.data.provider.local.LocalOverview>,
    /**
     * Whether [AccountId]'s liked list was ever read, live: a Yandex account's list is empty, not zero, until its first sync (or its
     * saved copy); every other provider answers from its own source. A list not read shows no count.
     */
    private val likesRead: (AccountId) -> kotlinx.coroutines.flow.Flow<Boolean>,
    /** Starts a queue of [tracks] in [account], labelled [source] (the player's `playInAccount`). */
    private val playInAccount: (AccountId, List<org.tegro.yamp.domain.media.Track>, org.tegro.yamp.data.player.PlaylistSource) -> Unit
) : ViewModel() {

    // Narrow seams instead of the player and the local model themselves, so a test can build this view model (the
    // initialisation order mattered once: a property declared after `init` crashed the first open of the Music tab).
    @Inject
    constructor(
        accounts: JellyfinAccountStore,
        registry: ProviderRegistry,
        authRepository: AuthRepository,
        downloads: TrackDownloadManager,
        playbackController: PlaybackController,
        playRequests: PlayRequests,
        signedIn: org.tegro.yamp.data.account.SignedInAccounts,
        localOverview: org.tegro.yamp.data.provider.local.LocalOverviewModel,
        libraryRepository: org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
    ) : this(
        accounts, registry::provider, authRepository, downloads, playRequests, signedIn,
        localOverview.overview,
        { account -> yandexLikesRead(account, libraryRepository) },
        { account, tracks, source -> playbackController.playInAccount(account, tracks, null, source) }
    )

    /**
     * The sections as they are when the view model is made, so the first frame already has one per account (no placeholder);
     * the collector below keeps them up to date.
     */
    private val _sections = MutableStateFlow(
        sectionsOf(authRepository.allAccounts.value, accounts.accounts.value, signedIn.current(), localOverview.value, emptyList())
    )
    val sections: StateFlow<List<AccountLibrary>> = _sections.asStateFlow()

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
    private var firstCollect = true

    init {
        viewModelScope.launch {
            // The files or the items changed: every account's "Downloaded" is counted again, as the Downloaded page counts it
            combine(downloads.downloadedTrackIds, downloads.itemsChanged) { saved, _ -> saved }.collect { saved ->
                countedLikes.forEach { (account, ids) -> put(account, mapOf(LibraryRow.DOWNLOADED to downloadedCount(account, ids, saved))) }
            }
        }
        viewModelScope.launch {
            combine(authRepository.allAccounts, accounts.accounts, signedIn.accounts) { yandex, jellyfin, ordered ->
                sectionsOf(yandex, jellyfin, ordered, localOverview.value, _sections.value)
            }.collect { sections ->
                // The first collect finds the sections the view model started with: those accounts still need their counts
                val fresh = firstCollect || sections.map { it.account } != _sections.value.map { it.account }
                firstCollect = false
                _sections.value = sections
                watchChanges(sections.map { it.account })
                // Only a changed set of accounts asks again
                if (fresh) refresh()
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
            val provider = providerOf(account) ?: return@forEach
            changeWatchers[account] = viewModelScope.launch {
                // a scan ticks the signal in bursts: one count after it settles
                // A likes sync or a heart changes the account's likes: those rows count again (5a-5)
                provider.favorites?.let { favorites ->
                    launch { favorites.likedIds.drop(1).debounce(WATCH_SETTLE_MS).collect { loadLiked(account, provider) } }
                }
                // A Yandex account's first read of its likes (even an empty list) turns "not known" into its count
                if (account.provider == Provider.YANDEX) launch { likesRead(account).drop(1).collect { loadLiked(account, provider) } }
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
        val provider = providerOf(account) ?: return
        val canCreate = provider.playlistEdit?.supports?.contains(PlaylistOp.CREATE) == true
        _sections.update { list -> list.map { if (it.account == account) it.copy(canCreatePlaylist = canCreate) else it } }
        val counts = provider.browse?.counts()?.getOrNull()
        if (counts != null) {
            put(account, mapOf(LibraryRow.ALBUMS to counts.albums, LibraryRow.ARTISTS to counts.artists, LibraryRow.PLAYLISTS to counts.playlists, LibraryRow.GENRES to counts.genres))
        } else if (account.provider == Provider.YANDEX) {
            // The service did not answer (offline): the account's saved playlists, when it has any; none saved is not "0"
            provider.library?.playlists()?.getOrNull()?.takeIf { it.isNotEmpty() }?.let { put(account, mapOf(LibraryRow.PLAYLISTS to it.size)) }
        }
        // Every account counts its own likes
        loadLiked(account, provider)
        if (account.provider == Provider.YANDEX) return
        provider.folders?.root()?.getOrNull()?.let { put(account, mapOf(LibraryRow.FOLDERS to it.folders.size)) }
        provider.browse?.recentAlbums(RECENT)?.getOrNull()?.let { recent ->
            _sections.update { list -> list.map { if (it.account == account) it.copy(recent = recent) else it } }
        }
    }

    private suspend fun loadLiked(account: AccountId, provider: org.tegro.yamp.domain.provider.MusicProvider) {
        if (!likesRead(account).first()) {
            // Never read: its likes are not "0", they are not known yet
            countedLikes.remove(account)
            _sections.update { list -> list.map { if (it.account == account) it.copy(counts = it.counts - LibraryRow.LIKED - LibraryRow.DOWNLOADED) else it } }
            return
        }
        val liked = provider.library?.likedTracks()?.getOrNull() ?: return
        countedLikes[account] = liked.map { it.ref.id }
        put(account, mapOf(LibraryRow.LIKED to liked.size, LibraryRow.DOWNLOADED to downloadedCount(account, countedLikes.getValue(account), downloads.downloadedTrackIds.value)))
    }

    private fun downloadedCount(account: AccountId, likedIds: List<String>, saved: Set<String>): Int =
        downloadedCountOf(likedIds, saved, downloads.itemTracksOf(account.value))

    private fun put(account: AccountId, counts: Map<LibraryRow, Int>) =
        _sections.update { list -> list.map { if (it.account == account) it.copy(counts = it.counts + counts) else it } }

    private var playJob: Job? = null

    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    /** A string resource to tell the user (a snackbar): a Play / Shuffle that could not read its tracks. Retry is another tap. */
    val messages: SharedFlow<Int> = _messages.asSharedFlow()

    /**
     * A section's "Play" / "Shuffle" (Phase 11 §3.6), for exactly that [account]: its liked tracks (Yandex), its favourites
     * (Jellyfin) — for "This device" with no favourites, its whole library in folder order — in the account's own queue, labelled
     * as the Library's. The account's own provider answers, never another account's list.
     *
     * The last tap wins: a tap cancels the read of an earlier one, so a slow read cannot replace a newer tap (Phase 11 B7). A read
     * that failed plays nothing and says so ([messages]); only a successful empty list is "nothing to play".
     */
    fun playFavourites(account: AccountId, shuffle: Boolean) {
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val read = favouritesOf(account)
            // An older read that does not honour its cancellation must not play
            ensureActive()
            val tracks = when (read) {
                is Outcome.Err -> {
                    _messages.tryEmit(R.string.library_play_failed)
                    return@launch
                }
                is Outcome.Ok -> read.value.filter { it.available }
            }
            if (tracks.isEmpty()) return@launch
            playRequests.userStarted()
            playInAccount(account, if (shuffle) tracks.shuffled() else tracks, org.tegro.yamp.data.player.PlaylistSource.LIBRARY)
        }
    }

    /**
     * [account]'s favourites. "This device" with a successfully empty list reads all its files instead; a read that failed is an
     * error, never an empty list.
     */
    private suspend fun favouritesOf(account: AccountId): Outcome<List<org.tegro.yamp.domain.media.Track>> {
        val provider = providerOf(account)
        val liked = provider?.library?.likedTracks() ?: return Outcome.Ok(emptyList())
        if (liked !is Outcome.Ok || liked.value.isNotEmpty() || account.provider != Provider.LOCAL) return liked
        return allLocal(provider)
    }

    /** Every track of "This device": each root folder's, in folder order. A folder that fails to read fails the whole read: no partial list. */
    private suspend fun allLocal(provider: org.tegro.yamp.domain.provider.MusicProvider): Outcome<List<org.tegro.yamp.domain.media.Track>> {
        val folders = provider.folders ?: return Outcome.Ok(emptyList())
        val root = when (val level = folders.root()) {
            is Outcome.Ok -> level.value
            is Outcome.Err -> return level
        }
        val tracks = root.folders.flatMap { folder ->
            when (val read = folders.tracks(folder.ref)) {
                is Outcome.Ok -> read.value
                is Outcome.Err -> return read
            }
        }
        return Outcome.Ok(tracks + root.tracks)
    }

    private companion object {
        const val RECENT = 6
        const val WATCH_SETTLE_MS = 750L
    }
}

/**
 * The sections of the signed-in accounts, in the user's order ([ordered], D90): the Yandex accounts, then Jellyfin's and "This device"
 * (D92); what [known] counted is kept. Pure apart from reading [localOverview]'s value by the caller.
 */
private fun sectionsOf(
    yandex: List<org.tegro.yamp.domain.model.UserAccount>,
    jellyfin: List<org.tegro.yamp.data.provider.jellyfin.JellyfinAccount>,
    ordered: List<org.tegro.yamp.domain.account.ProviderAccount>,
    localOverview: org.tegro.yamp.data.provider.local.LocalOverview,
    known: List<AccountLibrary>
): List<AccountLibrary> = librarySections(
    yandex = yandex.map { AccountLibrary(it.accountId(), it.displayName.ifBlank { it.login }, YANDEX_SERVICE) },
    // Then the other services: Jellyfin, and "This device" while it exists (D92)
    jellyfin = jellyfin.map { AccountLibrary(it.id, it.userName, it.serverName.ifBlank { JELLYFIN_SERVICE }) } +
        ordered.filter { it.provider == Provider.LOCAL }
            .map { AccountLibrary(it.id, it.displayName, it.displayName, local = localOverview) },
    known = known,
    order = ordered.map { it.id.value }
)

private const val YANDEX_SERVICE = "Yandex"
private const val JELLYFIN_SERVICE = "Jellyfin"

/**
 * [account]'s liked list was read: a Yandex account's, once a sync of it finished or a saved copy exists; any other provider's
 * list is always "read" (its own server or database answers).
 */
internal fun yandexLikesRead(
    account: AccountId,
    library: org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
): kotlinx.coroutines.flow.Flow<Boolean> =
    if (account.provider != Provider.YANDEX) kotlinx.coroutines.flow.flowOf(true)
    else library.likesLoadedFlow(account)

/** The Library tab's automatic refresh: the data is fresh while younger than this; a pull always refreshes. */
internal const val REFRESH_TTL_MS = 5 * 60 * 1000L

internal fun refreshDue(lastAt: Long, now: Long, ttlMs: Long = REFRESH_TTL_MS): Boolean =
    lastAt <= 0L || now - lastAt >= ttlMs
