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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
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

internal fun interface PlaylistAccounts {
    /** [account]'s provider; null when it is not signed in. */
    fun provider(account: AccountId): MusicProvider?
}

data class PlaylistPickerState(val account: AccountId, val playlists: List<Playlist>)

/** What [PlaylistsViewModel.saveQueueAsPlaylist] did; a failure has already been said to the user. */
sealed interface SaveAsPlaylistResult {
    /** [saved] of the queue's [total] tracks went into the new playlist (duplicates may be skipped). */
    data class Saved(val saved: Int, val total: Int) : SaveAsPlaylistResult

    /** The account cannot create playlists, or the call failed. */
    data object NotSaved : SaveAsPlaylistResult
}

/**
 * The playlists of every account: the opened one, and every edit (create, rename, delete, add, remove, move, make
 * public) through the account's [PlaylistEdit] capability (docs/playlist-editing.md) — nothing here knows which
 * provider an account is. The opened playlist and picker follow their own provider's `changes` signal.
 */
@HiltViewModel
class PlaylistsViewModel internal constructor(
    private val resources: Resources,
    private val accounts: PlaylistAccounts
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        providers: ProviderRegistry
    ) : this(context.resources, PlaylistAccounts(providers::provider))

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    // region Accounts

    private fun providerFor(ref: MediaRef?, account: AccountId?): MusicProvider? =
        account?.takeIf { ref == null || ref.fitsQueueOf(it) }?.let(accounts::provider)

    /** What [account] can do with playlists; empty when it is unknown or read-only. */
    fun supports(account: AccountId?): Set<PlaylistOp> =
        account?.let(accounts::provider)?.playlistEdit?.supports.orEmpty()

    /** Why [account]'s playlist editing is off (an old server, no Plus), when the capability says; null otherwise. */
    fun unavailableReason(account: AccountId?): PlaylistUnavailableReason? =
        account?.let(accounts::provider)?.playlistEdit?.unavailableReason

    /**
     * What the account can do with [playlist]: [supports], or nothing for a playlist the account cannot edit (another user's, which it
     * only liked: no rename, delete, reorder, add or remove).
     */
    fun supportsOf(account: AccountId?, playlist: MediaRef?): Set<PlaylistOp> =
        if (playlist != null && !canEdit(account, playlist)) emptySet() else supports(account)

    /** Whether [playlist] is [account]'s to edit ([PlaylistEdit.canEdit]). */
    fun canEdit(account: AccountId?, playlist: MediaRef): Boolean =
        providerFor(playlist, account)?.playlistEdit?.canEdit(playlist) == true

    /** True when [track]'s account can take it into a playlist. */
    fun canAddToPlaylist(track: Track, account: AccountId?): Boolean =
        can(PlaylistOp.ADD, MediaRef.parse(track.ref.value), account)

    /** True when [ref]'s (an album's, an artist's) account can take tracks into a playlist. */
    fun canAddToPlaylist(ref: MediaRef?, account: AccountId?): Boolean = can(PlaylistOp.ADD, ref, account)

    /** True when [ref]'s (a track's, an album's) account can create a playlist: the picker's "New playlist" row. */
    fun canCreatePlaylist(ref: MediaRef?, account: AccountId?): Boolean = can(PlaylistOp.CREATE, ref, account)

    private fun can(op: PlaylistOp, ref: MediaRef?, account: AccountId?): Boolean =
        ref != null && op in providerFor(ref, account)?.playlistEdit?.supports.orEmpty()

    /** [account]'s change signal (ticks after a successful write); pages and pickers reload on it. */
    fun changesOf(account: AccountId): Flow<Int> = accounts.provider(account)?.changes ?: emptyFlow()

    // endregion

    // region Opened playlist

    private val _opened = MutableStateFlow<OpenedPlaylist?>(null)
    val opened: StateFlow<OpenedPlaylist?> = _opened.asStateFlow()
    private var openJob: Job? = null

    fun open(playlist: Playlist, account: AccountId, keepShownTracks: Boolean = false) {
        openJob?.cancel()
        val shown = openedFor(playlist, account)?.tracks?.takeIf { keepShownTracks }.orEmpty()
        _opened.value = OpenedPlaylist(playlist, shown, isLoading = shown.isEmpty(), account = account)
        val provider = providerFor(playlist.ref, account)
        if (provider == null) {
            _opened.value = OpenedPlaylist(playlist, isLoading = false, failed = true, failReason = "NO_ACCOUNT", account = account)
            return
        }
        openJob = viewModelScope.launch {
            // The signal's current value comes first: that is the load; each later tick reloads in place
            provider.changes.collect {
                if (accounts.provider(account) === provider) loadRemote(provider, playlist)
            }
        }
    }

    private suspend fun loadRemote(provider: MusicProvider, playlist: Playlist) {
        val ref = playlist.ref
        val shown = openedFor(playlist, provider.account) ?: return
        val result = provider.library?.playlistTracks(ref)
        currentCoroutineContext().ensureActive()
        if (accounts.provider(provider.account) !== provider) return
        val loaded = when (result) {
            // A playlist the provider cannot describe (another user's, liked on Yandex) keeps its card, with the count of what was read
            is Outcome.Ok -> OpenedPlaylist(
                metaOf(provider, ref) ?: shown.playlist.copy(trackCount = result.value.size), result.value, isLoading = false, account = provider.account
            )
            is Outcome.Err -> when {
                result.error == ProviderError.NotFound -> { close(); return } // deleted meanwhile
                shown.tracks.isNotEmpty() -> shown.copy(isLoading = false) // a failed re-read keeps what is shown
                else -> OpenedPlaylist(
                    shown.playlist, isLoading = false, failed = true, failReason = result.error.reason(),
                    refused = result.error is ProviderError.Unavailable, account = provider.account
                )
            }
            null -> OpenedPlaylist(shown.playlist, isLoading = false, failed = true, failReason = "NO_LIBRARY", account = provider.account)
        }
        currentCoroutineContext().ensureActive()
        if (accounts.provider(provider.account) === provider && _opened.value === shown) _opened.value = loaded
    }

    private fun openedFor(playlist: Playlist, account: AccountId) =
        _opened.value?.takeIf { it.account == account && it.playlist.ref == playlist.ref }

    /** The playlist as the account lists it now (its title after a rename, public or not); null when it cannot say. */
    private suspend fun metaOf(provider: MusicProvider, ref: MediaRef): Playlist? =
        provider.catalog?.playlist(ref)?.getOrNull()?.copy(tracks = emptyList())
            ?: provider.library?.playlists()?.getOrNull()?.firstOrNull { it.ref == ref }

    fun close() {
        openJob?.cancel()
        _opened.value = null
    }

    /** Loads the opened playlist again after a failed edit; [hard] shows the spinner so the screen drops its edit state. */
    private fun reloadOpened(playlist: Playlist, account: AccountId, hard: Boolean) {
        val current = openedFor(playlist, account) ?: return
        open(current.playlist, account, keepShownTracks = !hard)
    }

    // endregion

    // region Picker: adding to the playlists of the target account

    private val _pickerPlaylists = MutableStateFlow<PlaylistPickerState?>(null)

    /** The playlists the picker offers: the target account's, loaded by [loadPickerFor]; null while loading. */
    val pickerPlaylists = _pickerPlaylists.asStateFlow()
    private var pickerJob: Job? = null

    fun loadPickerFor(track: Track, account: AccountId) =
        loadPickerFor(MediaRef.parse(track.ref.value), account)

    /** Loads the picker's list for the account of [ref] (a track, album or artist), and keeps it current. */
    fun loadPickerFor(ref: MediaRef?, account: AccountId) {
        pickerJob?.cancel()
        _pickerPlaylists.value = null
        val provider = ref?.let { providerFor(it, account) }
        val library = provider?.library
        if (provider == null || library == null) {
            _pickerPlaylists.value = PlaylistPickerState(account, emptyList())
            return
        }
        pickerJob = viewModelScope.launch {
            provider.changes.collect {
                if (accounts.provider(account) !== provider) return@collect
                val loaded = library.playlists().getOrNull()
                currentCoroutineContext().ensureActive()
                val options = if (accounts.provider(account) !== provider) emptyList()
                else loaded?.filter { canEdit(account, it.ref) } ?: _pickerPlaylists.value?.playlists.orEmpty()
                _pickerPlaylists.value = PlaylistPickerState(account, options)
            }
        }
    }

    // endregion

    // region Editing

    private class Target(val account: AccountId, val editor: PlaylistEdit)

    private fun target(ref: MediaRef?, account: AccountId, tracks: List<Track> = emptyList()): Target? {
        val editor = providerFor(ref, account)?.playlistEdit?.takeIf { ref == null || it.canEdit(ref) }
        if (editor == null || tracks.any { !it.ref.fitsQueueOf(account) }) {
            Log.w(TAG, "No playlist editor for $ref ($account)")
            _messages.tryEmit(resources.getString(R.string.playlist_msg_failed))
            return null
        }
        return Target(account, editor)
    }

    /**
     * The value of a successful call; a failure is said to the user by its kind ([playlistErrorMessage]) and, for an
     * edit of [reloading], the opened playlist is read again (a conflict drops the screen's edit state too).
     */
    private fun <T> Outcome<T>.orSay(reloading: Playlist? = null, owner: AccountId? = null): T? = when (this) {
        is Outcome.Ok -> value
        is Outcome.Err -> {
            Log.w(TAG, "Playlist edit failed: $error")
            _messages.tryEmit(resources.getString(playlistErrorMessage(error)))
            if (reloading != null && owner != null) reloadOpened(reloading, owner, hard = error == ProviderError.Conflict)
            null
        }
    }

    /** Creates a playlist; with [thenAdd] the track goes straight into it. */
    fun create(title: String, thenAdd: Track? = null, account: AccountId) =
        createWith(title, listOfNotNull(thenAdd), account)

    /** A new playlist holding [tracks] (only those of the account's provider go in), private on every provider. */
    fun createWith(title: String, tracks: List<Track>, account: AccountId) = launchEdit {
        val target = target(null, account, tracks) ?: return@launchEdit
        val created = target.editor.create(title, tracks).orSay() ?: return@launchEdit
        val shownTitle = created.title.ifEmpty { title }
        val sent = tracks.size
        when {
            sent == 0 -> say(R.string.playlist_msg_created, shownTitle)
            sent == 1 -> say(R.string.playlist_msg_added, shownTitle)
            else -> _messages.tryEmit(resources.getQuantityString(R.plurals.playlist_msg_added_many, sent, sent, shownTitle))
        }
    }

    /** A queue is saved only under its own account and only if the entire batch is compatible. */
    suspend fun saveQueueAsPlaylist(account: AccountId, title: String, tracks: List<Track>): SaveAsPlaylistResult {
        val editor = accounts.provider(account)?.playlistEdit
        if (editor == null || PlaylistOp.CREATE !in editor.supports) {
            _messages.tryEmit(resources.getString(playlistErrorMessage(ProviderError.Unsupported(PlaylistOp.CREATE))))
            return SaveAsPlaylistResult.NotSaved
        }
        if (tracks.any { !it.ref.fitsQueueOf(account) }) {
            _messages.tryEmit(resources.getString(R.string.playlist_msg_failed))
            return SaveAsPlaylistResult.NotSaved
        }
        return try {
            editor.create(title, tracks).orSay()
                ?.let { SaveAsPlaylistResult.Saved(tracks.distinctBy { it.ref }.size, tracks.size) }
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
        target.editor.rename(playlist.ref, title).orSay(playlist, account) ?: return@launchEdit
        say(R.string.playlist_msg_renamed, title.trim())
    }

    fun delete(playlist: Playlist, account: AccountId) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        target.editor.delete(playlist.ref).orSay(playlist, account) ?: return@launchEdit
        if (openedFor(playlist, account) != null) close()
        say(R.string.playlist_msg_deleted, playlist.title)
    }

    fun setPublic(playlist: Playlist, public: Boolean, account: AccountId) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        target.editor.setPublic(playlist.ref, public).orSay(playlist, account) ?: return@launchEdit
        say(if (public) R.string.playlist_msg_public else R.string.playlist_msg_private, playlist.title)
    }

    /** Adds [tracks] (one track, an album, an artist's selection) to [playlist] of [account]. */
    fun addTracks(playlist: Playlist, tracks: List<Track>, account: AccountId) = launchEdit {
        if (tracks.isEmpty()) return@launchEdit
        val target = target(playlist.ref, account, tracks) ?: return@launchEdit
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
    fun removeTrack(playlist: Playlist, trackId: String, index: Int? = null, account: AccountId) = launchEdit {
        val target = target(playlist.ref, account) ?: return@launchEdit
        val shown = shownTracks(playlist, target) ?: return@launchEdit
        val at = (index?.let(::listOf) ?: shown.indices.toList())
            .filter { shown.getOrNull(it)?.id == trackId }
            .map { PlaylistSlot(it, shown[it].ref.ref) }
        if (at.isEmpty()) return@launchEdit
        target.editor.remove(playlist.ref, at).orSay(playlist, account) ?: return@launchEdit
        say(R.string.playlist_msg_removed, playlist.title)
    }

    /** The tracks the user sees: the opened playlist's, else the account's current ones. */
    private suspend fun shownTracks(playlist: Playlist, target: Target): List<Track>? {
        openedFor(playlist, target.account)?.takeIf { !it.isLoading && !it.failed }?.let { return it.tracks }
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
            val shown = openedFor(playlist, account)?.tracks.orEmpty()
            val moves = planMoves(shownOrder, newOrder)
            if (moves == null || shown.map { it.id } != shownOrder) {
                _messages.tryEmit(resources.getString(playlistErrorMessage(ProviderError.Conflict)))
                reloadOpened(playlist, account, hard = true)
                return@launchEdit
            }
            val current = shown.toMutableList()
            for (move in moves) {
                val slot = PlaylistSlot(move.from, current[move.from].ref.ref)
                target.editor.move(playlist.ref, slot, move.to).orSay(playlist, account) ?: return@launchEdit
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
    val refused: Boolean = false,
    val account: AccountId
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
