package org.tegro.yamp.presentation.main

import android.content.Context
import android.content.res.Resources
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.yandex.PlaylistEntry
import org.tegro.yamp.data.provider.yandex.YandexPlaylists
import org.tegro.yamp.data.provider.yandex.providerErrorOf
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistUnavailableReason
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.fitsQueueOf
import org.tegro.yamp.presentation.common.id
import javax.inject.Inject

/** Which accounts are signed in: all the playlist screens need to know about accounts. */
internal interface PlaylistAccounts {
    /** [account]'s provider; null when it is not signed in. */
    fun provider(account: AccountId): MusicProvider?

    /**
     * The account of the Library root's playlist count, a surface that has no account of its own until Phase 11 step 5 gives it
     * one: today the last used Yandex account ([org.tegro.yamp.data.account.AccountContext.lastUsedYandex]), live. Nothing else here reads it.
     */
    val rootAccount: Flow<AccountId?>

    /** [rootAccount]'s current value. */
    fun rootAccountNow(): AccountId?
}

private class RegistryAccounts(
    private val registry: ProviderRegistry,
    private val accountContext: org.tegro.yamp.data.account.AccountContext
) : PlaylistAccounts {
    override fun provider(account: AccountId): MusicProvider? = registry.provider(account)
    override val rootAccount: Flow<AccountId?> get() = accountContext.lastUsedYandexAccount
    override fun rootAccountNow(): AccountId? = accountContext.lastUsedYandex()
}

/** What [PlaylistsViewModel.saveQueueAsPlaylist] did; a failure has already been said to the user. */
sealed interface SaveAsPlaylistResult {
    /** [saved] of the queue's [total] tracks went into the new playlist (the rest belong to another provider). */
    data class Saved(val saved: Int, val total: Int) : SaveAsPlaylistResult

    /** The account cannot create playlists, or the call failed. */
    data object NotSaved : SaveAsPlaylistResult
}

/**
 * The playlists of every account: the opened one, and every edit (create, rename, delete, add, remove, move, make
 * public) through the account's [PlaylistEdit] capability (docs/playlist-editing.md) — nothing here knows which
 * provider an account is. Every call names its account, the surface's (D115); nothing here picks one. A Yandex
 * account's playlist keeps its revision-based reload and offline cache (via [YandexPlaylists]) whichever account it is;
 * every other account is read through its provider and reloads on its `changes` signal. Playing the opened playlist is the
 * catalog page's (5a-5).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlaylistsViewModel internal constructor(
    private val resources: Resources,
    private val repository: YandexPlaylists,
    private val accounts: PlaylistAccounts
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        repository: YandexPlaylists,
        providers: ProviderRegistry,
        accountContext: org.tegro.yamp.data.account.AccountContext
    ) : this(context.resources, repository, RegistryAccounts(providers, accountContext))

    /** The playlists of the Library root's account ([PlaylistAccounts.rootAccount]): the count on its Library row, live. */
    val playlists: StateFlow<List<Playlist>> = accounts.rootAccount
        .flatMapLatest { account -> account?.let { repository.entries(it) } ?: flowOf(emptyList()) }
        .map { list -> list.map { it.playlist } }
        .stateIn(
            viewModelScope, SharingStarted.Eagerly,
            accounts.rootAccountNow()?.let { repository.currentEntries(it) }.orEmpty().map { it.playlist }
        )

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    // region Accounts

    /** What [account] can do with playlists; empty when it is unknown or read-only. */
    fun supports(account: AccountId): Set<PlaylistOp> = accounts.provider(account)?.playlistEdit?.supports.orEmpty()

    /** Why [account]'s playlist editing is off (an old server, no Plus), when the capability says; null otherwise. */
    fun unavailableReason(account: AccountId): PlaylistUnavailableReason? = accounts.provider(account)?.playlistEdit?.unavailableReason

    /**
     * What the account can do with [playlist]: [supports], or nothing for a playlist the account cannot edit (another user's, which it
     * only liked: no rename, delete, reorder, add or remove).
     */
    fun supportsOf(account: AccountId, playlist: MediaRef): Set<PlaylistOp> =
        if (!canEdit(account, playlist)) emptySet() else supports(account)

    /** Whether [playlist] is [account]'s to edit ([PlaylistEdit.canEdit]); true when the account is unknown. */
    fun canEdit(account: AccountId, playlist: MediaRef): Boolean = accounts.provider(account)?.playlistEdit?.canEdit(playlist) ?: true

    /** True when [account] can take [track] into one of its playlists. */
    fun canAddToPlaylist(track: Track, account: AccountId): Boolean =
        can(PlaylistOp.ADD, MediaRef.parse(track.ref.value), account)

    /** True when [account] can take [ref]'s (an album's, an artist's) tracks into a playlist. */
    fun canAddToPlaylist(ref: MediaRef?, account: AccountId): Boolean = can(PlaylistOp.ADD, ref, account)

    /** True when [account] can create a playlist for [ref]'s (a track, an album): the picker's "New playlist" row. */
    fun canCreatePlaylist(ref: MediaRef?, account: AccountId): Boolean = can(PlaylistOp.CREATE, ref, account)

    private fun can(op: PlaylistOp, ref: MediaRef?, account: AccountId): Boolean =
        ref != null && ref.fitsQueueOf(account) && op in supports(account)

    /** [account]'s change signal (ticks after a successful write); pages and pickers reload on it. */
    fun changesOf(account: AccountId): Flow<Int> = accounts.provider(account)?.changes ?: emptyFlow()

    // endregion

    // region Opened playlist

    private val _opened = MutableStateFlow<OpenedPlaylist?>(null)
    val opened: StateFlow<OpenedPlaylist?> = _opened.asStateFlow()
    private var openJob: Job? = null

    /** The account the opened playlist belongs to. */
    private val openedAccountState = MutableStateFlow<AccountId?>(null)
    private var openedAccount: AccountId?
        get() = openedAccountState.value
        set(value) {
            openedAccountState.value = value
        }

    /** The opened Yandex playlist as the service has it: its revision says when to reload; null for any other. */
    private var openedEntry: PlaylistEntry? = null

    init {
        // Edits (here or in Android Auto's list) and server refreshes of the opened playlist's own account's list
        openedAccountState.flatMapLatest { account -> account?.let { repository.entries(it) } ?: emptyFlow() }.onEach { list ->
            val opened = _opened.value ?: return@onEach
            val shown = openedEntry ?: return@onEach
            val owner = openedAccount ?: return@onEach
            val now = list.firstOrNull { it.playlist.ref == shown.playlist.ref }
            when {
                now == null -> close() // deleted
                now.revision != shown.revision -> openEntry(owner, now, keepShownTracks = true)
                now != shown -> {
                    openedEntry = now
                    _opened.value = opened.copy(playlist = now.playlist)
                }
            }
        }.launchIn(viewModelScope)
    }

    /** Opens [playlist] of [account]. */
    fun open(playlist: Playlist, account: AccountId) {
        if (accounts.provider(account) == null || !playlist.ref.fitsQueueOf(account)) return
        openedAccount = account
        if (account.provider == Provider.YANDEX) {
            repository.entry(account, playlist.ref)?.let { openEntry(account, it); return }
        }
        openRemote(playlist, account)
    }

    /** @param keepShownTracks reload in place (after an edit) instead of showing the spinner. */
    private fun openEntry(account: AccountId, entry: PlaylistEntry, keepShownTracks: Boolean = false) {
        val playlist = entry.playlist
        openJob?.cancel()
        val shown = _opened.value?.takeIf { keepShownTracks && it.playlist.ref == playlist.ref }?.tracks.orEmpty()
        openedEntry = entry
        _opened.value = OpenedPlaylist(playlist, shown, isLoading = shown.isEmpty())
        openJob = viewModelScope.launch {
            val loaded = try {
                OpenedPlaylist(playlist, repository.tracks(account, playlist.ref).orEmpty(), isLoading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Playlist load failed", e)
                OpenedPlaylist(
                    playlist, isLoading = false, failed = true, failReason = failureReason(e),
                    refused = providerErrorOf(e) is ProviderError.Unavailable
                )
            }
            if (_opened.value?.playlist?.ref == playlist.ref) _opened.value = loaded
        }
    }

    /** Any other account's playlist: read through its provider, again after every write that provider reports. */
    private fun openRemote(playlist: Playlist, account: AccountId, keepShownTracks: Boolean = false) {
        openJob?.cancel()
        openedEntry = null
        val shown = _opened.value?.takeIf { keepShownTracks && it.playlist.ref == playlist.ref }?.tracks.orEmpty()
        _opened.value = OpenedPlaylist(playlist, shown, isLoading = shown.isEmpty())
        val provider = accounts.provider(account)
        if (provider == null) {
            _opened.value = OpenedPlaylist(playlist, isLoading = false, failed = true, failReason = "NO_ACCOUNT")
            return
        }
        openJob = viewModelScope.launch {
            // The signal's current value comes first: that is the load; each later tick reloads in place
            provider.changes.collect { loadRemote(provider, playlist) }
        }
    }

    private suspend fun loadRemote(provider: MusicProvider, playlist: Playlist) {
        val ref = playlist.ref
        val shown = _opened.value?.takeIf { it.playlist.ref == ref } ?: return
        val loaded = when (val result = provider.library?.playlistTracks(ref)) {
            // A playlist the provider cannot describe (another user's, liked on Yandex) keeps its card, with the count of what was read
            is Outcome.Ok -> OpenedPlaylist(
                metaOf(provider, ref) ?: shown.playlist.copy(trackCount = result.value.size), result.value, isLoading = false
            )
            is Outcome.Err -> when {
                result.error == ProviderError.NotFound -> { close(); return } // deleted meanwhile
                shown.tracks.isNotEmpty() -> shown.copy(isLoading = false) // a failed re-read keeps what is shown
                else -> OpenedPlaylist(
                    shown.playlist, isLoading = false, failed = true, failReason = result.error.reason(),
                    refused = result.error is ProviderError.Unavailable
                )
            }
            null -> OpenedPlaylist(shown.playlist, isLoading = false, failed = true, failReason = "NO_LIBRARY")
        }
        if (_opened.value?.playlist?.ref == ref) _opened.value = loaded
    }

    /** The playlist as the account lists it now (its title after a rename, public or not); null when it cannot say. */
    private suspend fun metaOf(provider: MusicProvider, ref: MediaRef): Playlist? =
        provider.catalog?.playlist(ref)?.getOrNull()?.copy(tracks = emptyList())
            ?: provider.library?.playlists()?.getOrNull()?.firstOrNull { it.ref == ref }

    fun close() {
        openJob?.cancel()
        openedEntry = null
        openedAccount = null
        _opened.value = null
    }

    /** Loads the opened playlist again after a failed edit; [hard] shows the spinner so the screen drops its edit state. */
    private fun reloadOpened(playlist: Playlist, hard: Boolean) {
        if (_opened.value?.playlist?.ref != playlist.ref) return
        val owner = openedAccount ?: return
        val entry = openedEntry
        if (entry != null) {
            viewModelScope.launch {
                repository.refresh(owner)
                openEntry(owner, repository.entry(owner, playlist.ref) ?: entry, keepShownTracks = !hard)
            }
        } else {
            openRemote(_opened.value?.playlist ?: playlist, owner, keepShownTracks = !hard)
        }
    }

    // endregion

    // region Picker: adding to the playlists of the target account

    private val _pickerPlaylists = MutableStateFlow<List<Playlist>?>(null)

    /** The playlists the picker offers: the target account's, loaded by [loadPickerFor]; null while loading. */
    val pickerPlaylists: StateFlow<List<Playlist>?> = _pickerPlaylists.asStateFlow()
    private var pickerJob: Job? = null

    /** Loads the picker's list for [track] in [account], the surface's it was opened from. */
    fun loadPickerFor(track: Track, account: AccountId) = loadPickerFor(MediaRef.parse(track.ref.value), account)

    /** Loads [account]'s playlists for the picker of [ref] (a track, album or artist), and keeps them current. */
    fun loadPickerFor(ref: MediaRef?, account: AccountId) {
        pickerJob?.cancel()
        val provider = accounts.provider(account)?.takeIf { ref == null || ref.fitsQueueOf(account) }
        // A Yandex account's list that is already here: no empty picker while it loads
        _pickerPlaylists.value = if (provider != null && account.provider == Provider.YANDEX) repository.currentEntries(account)?.map { it.playlist } else null
        val library = provider?.library
        if (provider == null || library == null) {
            _pickerPlaylists.value = emptyList()
            return
        }
        pickerJob = viewModelScope.launch {
            provider.changes.collect {
                when (val result = library.playlists()) {
                    is Outcome.Ok -> _pickerPlaylists.value = result.value
                    is Outcome.Err -> if (_pickerPlaylists.value == null) _pickerPlaylists.value = emptyList()
                }
            }
        }
    }

    // endregion

    // region Editing

    private class Target(val account: AccountId, val editor: PlaylistEdit)

    private fun target(ref: MediaRef?, account: AccountId): Target? {
        val editor = accounts.provider(account)?.takeIf { ref == null || ref.fitsQueueOf(account) }?.playlistEdit
        if (editor == null) {
            Log.w(TAG, "No playlist editor for $ref")
            _messages.tryEmit(resources.getString(R.string.playlist_msg_failed))
            return null
        }
        return Target(account, editor)
    }

    /**
     * The value of a successful call; a failure is said to the user by its kind ([playlistErrorMessage]) and, for an
     * edit of [reloading], the opened playlist is read again (a conflict drops the screen's edit state too).
     */
    private fun <T> Outcome<T>.orSay(reloading: Playlist? = null): T? = when (this) {
        is Outcome.Ok -> value
        is Outcome.Err -> {
            Log.w(TAG, "Playlist edit failed: $error")
            _messages.tryEmit(resources.getString(playlistErrorMessage(error)))
            reloading?.let { reloadOpened(it, hard = error == ProviderError.Conflict) }
            null
        }
    }

    /** Creates a playlist; with [thenAdd] the track goes straight into it. */
    fun create(title: String, account: AccountId, thenAdd: Track? = null) =
        createWith(title, listOfNotNull(thenAdd), account)

    /** A new playlist holding [tracks] (only those of the account's provider go in), private on every provider. */
    fun createWith(title: String, tracks: List<Track>, account: AccountId) = launchEdit {
        val target = target(tracks.firstOrNull()?.let { MediaRef.parse(it.ref.value) }, account) ?: return@launchEdit
        val created = target.editor.create(title, tracks).orSay() ?: return@launchEdit
        val shownTitle = created.title.ifEmpty { title }
        val sent = tracks.count { it.ref.fitsQueueOf(target.account) }
        when {
            sent == 0 -> say(R.string.playlist_msg_created, shownTitle)
            sent == 1 -> say(R.string.playlist_msg_added, shownTitle)
            else -> _messages.tryEmit(resources.getQuantityString(R.plurals.playlist_msg_added_many, sent, sent, shownTitle))
        }
    }

    /** Saves a queue's tracks as a new playlist of [account], its owner: only the tracks that fit it go in. */
    suspend fun saveQueueAsPlaylist(account: AccountId, title: String, tracks: List<Track>): SaveAsPlaylistResult {
        val editor = accounts.provider(account)?.playlistEdit
        if (editor == null || PlaylistOp.CREATE !in editor.supports) {
            _messages.tryEmit(resources.getString(playlistErrorMessage(ProviderError.Unsupported(PlaylistOp.CREATE))))
            return SaveAsPlaylistResult.NotSaved
        }
        val fitting = tracks.filter { it.ref.fitsQueueOf(account) }
        // Nothing of this queue can be in a playlist of this account: no empty playlist
        if (fitting.isEmpty() && tracks.isNotEmpty()) return SaveAsPlaylistResult.Saved(0, tracks.size)
        return try {
            editor.create(title, fitting).orSay()
                ?.let { SaveAsPlaylistResult.Saved(fitting.distinctBy { it.ref }.size, tracks.size) }
                ?: SaveAsPlaylistResult.NotSaved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Save as playlist failed", e)
            _messages.tryEmit(resources.getString(R.string.playlist_msg_failed))
            SaveAsPlaylistResult.NotSaved
        }
    }

    fun rename(playlist: Playlist, title: String, account: AccountId) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        target.editor.rename(playlist.ref, title).orSay(playlist) ?: return@launchEdit
        say(R.string.playlist_msg_renamed, title.trim())
    }

    fun delete(playlist: Playlist, account: AccountId) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        target.editor.delete(playlist.ref).orSay(playlist) ?: return@launchEdit
        if (_opened.value?.playlist?.ref == playlist.ref) close()
        say(R.string.playlist_msg_deleted, playlist.title)
    }

    fun setPublic(playlist: Playlist, public: Boolean, account: AccountId) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        target.editor.setPublic(playlist.ref, public).orSay(playlist) ?: return@launchEdit
        say(if (public) R.string.playlist_msg_public else R.string.playlist_msg_private, playlist.title)
    }

    /** Adds [tracks] (one track, an album, an artist's selection) to [playlist] of [account]. */
    fun addTracks(playlist: Playlist, tracks: List<Track>, account: AccountId) = launchEdit {
        if (tracks.isEmpty()) return@launchEdit
        val target = target(playlist.ref, account) ?: return@launchEdit
        val added = target.editor.add(playlist.ref, tracks).orSay() ?: return@launchEdit
        when {
            added == 0 -> say(R.string.playlist_msg_already, playlist.title)
            tracks.size == 1 -> say(R.string.playlist_msg_added, playlist.title)
            else -> _messages.tryEmit(resources.getQuantityString(R.plurals.playlist_msg_added_many, added, added, playlist.title))
        }
    }

    /**
     * Removes [trackId] from [playlist]: the entry at [index] (the row's position in the shown list) or, without
     * one, every entry of that track.
     */
    fun removeTrack(playlist: Playlist, trackId: String, account: AccountId, index: Int? = null) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        val shown = shownTracks(playlist, target) ?: return@launchEdit
        val at = (index?.let(::listOf) ?: shown.indices.toList())
            .filter { shown.getOrNull(it)?.id == trackId }
            .map { PlaylistSlot(it, shown[it].ref.ref) }
        if (at.isEmpty()) return@launchEdit
        target.editor.remove(playlist.ref, at).orSay(playlist) ?: return@launchEdit
        say(R.string.playlist_msg_removed, playlist.title)
    }

    /** The tracks the user sees: the opened playlist's, else the account's current ones. */
    private suspend fun shownTracks(playlist: Playlist, target: Target): List<Track>? {
        _opened.value?.takeIf { it.playlist.ref == playlist.ref && !it.isLoading && !it.failed }?.let { return it.tracks }
        val library = accounts.provider(target.account)?.library ?: return null
        return library.playlistTracks(playlist.ref).orSay()
    }

    /**
     * Saves a new track order of the opened [playlist] as the fewest moves ([planMoves]); when the playlist changed
     * elsewhere meanwhile, says so and reloads it instead.
     */
    fun reorder(playlist: Playlist, shownOrder: List<String>, newOrder: List<String>, account: AccountId) {
        if (shownOrder == newOrder) return
        launchEdit {
            val target = target(playlist.ref, account) ?: return@launchEdit
            val shown = _opened.value?.takeIf { it.playlist.ref == playlist.ref }?.tracks.orEmpty()
            val moves = planMoves(shownOrder, newOrder)
            if (moves == null || shown.map { it.id } != shownOrder) {
                _messages.tryEmit(resources.getString(playlistErrorMessage(ProviderError.Conflict)))
                reloadOpened(playlist, hard = true)
                return@launchEdit
            }
            val current = shown.toMutableList()
            for (move in moves) {
                val slot = PlaylistSlot(move.from, current[move.from].ref.ref)
                target.editor.move(playlist.ref, slot, move.to).orSay(playlist) ?: return@launchEdit
                current.add(move.to, current.removeAt(move.from))
            }
            say(R.string.playlist_msg_reordered, playlist.title)
        }
    }

    private fun launchEdit(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Playlist edit failed", e)
                _messages.tryEmit(resources.getString(R.string.playlist_msg_failed))
            }
        }
    }

    private fun say(resId: Int, title: String) {
        _messages.tryEmit(resources.getString(resId, title))
    }

    // endregion

    private companion object {
        const val TAG = "Playlists"
    }
}

/** One step of a reorder: the entry at [from] ends at index [to] (the capability's `move`). */
internal data class PlaylistMove(val from: Int, val to: Int)

/**
 * The moves that turn [shown] into [new] (track ids by position): a single dragged row is one move; anything else is
 * applied front to back, each step fixing the next position. Null when the two are not the same tracks (the list
 * changed under the screen).
 */
internal fun planMoves(shown: List<String>, new: List<String>): List<PlaylistMove>? {
    if (shown == new) return emptyList()
    if (shown.size != new.size || shown.sorted() != new.sorted()) return null
    val first = shown.indices.first { shown[it] != new[it] }
    val last = shown.indices.last { shown[it] != new[it] }
    // The row at `first` dragged down to `last`, or the row at `last` dragged up to `first`
    if (new.subList(first, last + 1) == shown.subList(first + 1, last + 1) + shown[first]) return listOf(PlaylistMove(first, last))
    if (new.subList(first, last + 1) == listOf(shown[last]) + shown.subList(first, last)) return listOf(PlaylistMove(last, first))
    val current = shown.toMutableList()
    val moves = mutableListOf<PlaylistMove>()
    for (i in current.indices) {
        if (current[i] == new[i]) continue
        val from = (i + 1 until current.size).first { current[it] == new[i] }
        moves += PlaylistMove(from, i)
        current.add(i, current.removeAt(from))
    }
    return moves
}

/** The one place an error kind becomes text: the domain carries kinds, never strings. */
@StringRes
internal fun playlistErrorMessage(error: ProviderError): Int = when (error) {
    ProviderError.Conflict -> R.string.playlist_msg_changed_elsewhere
    ProviderError.Forbidden -> R.string.playlist_msg_forbidden
    is ProviderError.Unsupported -> R.string.playlist_msg_unsupported
    is ProviderError.Unavailable -> R.string.playlist_msg_unavailable
    else -> R.string.playlist_msg_failed
}

/** An error in the fewest words, for the failed screen of a playlist. */
private fun ProviderError.reason(): String = when (this) {
    ProviderError.Network -> "NETWORK"
    ProviderError.Timeout -> "TIMEOUT"
    ProviderError.Unauthorized -> "UNAUTHORIZED"
    ProviderError.NotFound -> "NOT_FOUND"
    ProviderError.RateLimited -> "RATE_LIMITED"
    is ProviderError.Server -> "HTTP $code"
    else -> this::class.java.simpleName.uppercase()
}

/** A playlist opened from the library, with its tracks once loaded. */
data class OpenedPlaylist(
    val playlist: Playlist,
    val tracks: List<Track> = emptyList(),
    val isLoading: Boolean = true,
    val failed: Boolean = false,
    /** Short and technical: a tester's screenshot should say what to fix. */
    val failReason: String? = null,
    /** The service refuses the account (HTTP 451, no Plus): the screen says that. */
    val refused: Boolean = false
)

/** What went wrong with a request, in the fewest words: the HTTP status and the server's own error name, or the kind of failure. */
internal fun failureReason(e: Throwable): String = when (e) {
    is retrofit2.HttpException -> {
        val name = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
            ?.let { Regex(""""name"\s*:\s*"([^"]+)"""").find(it)?.groupValues?.get(1) }
        "HTTP ${e.code()}" + name?.let { " $it" }.orEmpty()
    }
    is java.net.SocketTimeoutException -> "TIMEOUT"
    is java.net.UnknownHostException -> "NO_DNS"
    is java.io.IOException -> "NETWORK"
    is kotlinx.serialization.SerializationException -> "BAD_RESPONSE"
    else -> e::class.java.simpleName
}
