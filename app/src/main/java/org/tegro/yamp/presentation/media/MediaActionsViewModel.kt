package org.tegro.yamp.presentation.media

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaybackJournal
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.artistTracks
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.fitsQueueOf
import javax.inject.Inject

/** The artist dialog: the page loaded for its counts, or still loading / failed. */
data class ArtistDialogState(
    val target: MediaTarget,
    val action: MediaAction,
    val destination: PlayQueue?,
    val page: ArtistPage? = null,
    val failed: Boolean = false
)

/** The accounts the album / artist actions act in. */
internal fun interface MediaAccounts {
    /** [account]'s provider; null when it is not signed in. */
    fun provider(account: AccountId): MusicProvider?
}

/** What the album / artist actions ask the player to do. */
internal interface MediaPlayer {
    fun activeQueue(): PlayQueue?
    fun playInAccount(account: AccountId, tracks: List<Track>)
    suspend fun playNextTracks(tracks: List<Track>, source: AccountId, expectedId: Long): Boolean
    suspend fun addToEnd(tracks: List<Track>, source: AccountId, expectedId: Long): Boolean
}

/**
 * Album / artist actions (tasks/todo.md "Album / artist actions"): loads the tracks through the item's account — the
 * page's or list's it was held on — and hands them to the queue in one operation: play now, play next, add to end, or the
 * "Add to queue…" picker.
 */
@HiltViewModel
class MediaActionsViewModel internal constructor(
    private val accounts: MediaAccounts,
    private val player: MediaPlayer,
    private val onUserStarted: () -> Unit,
    private val record: (title: String, line: String) -> Unit,
    private val folderPins: org.tegro.yamp.data.folders.FolderPins
) : ViewModel() {

    // Narrow seams instead of the registry and the player, so a test can build it
    @Inject
    constructor(
        registry: ProviderRegistry,
        playbackController: PlaybackController,
        playRequests: PlayRequests,
        journal: PlaybackJournal,
        folderPins: org.tegro.yamp.data.folders.FolderPins
    ) : this(
        MediaAccounts(registry::provider),
        object : MediaPlayer {
            override fun activeQueue() = playbackController.activeQueue.value?.queue
            override fun playInAccount(account: AccountId, tracks: List<Track>) =
                playbackController.playInAccount(account, tracks, null, PlaylistSource.SEARCH)
            override suspend fun playNextTracks(tracks: List<Track>, source: AccountId, expectedId: Long) =
                playbackController.playNextTracks(tracks, source, expectedId).await()
            override suspend fun addToEnd(tracks: List<Track>, source: AccountId, expectedId: Long) =
                playbackController.addToEnd(tracks, source, expectedId).await()
        },
        playRequests::userStarted,
        { title, line -> journal.record(PlaybackJournal.Kind.TAP, title, line) },
        folderPins
    )

    /** Pin / Unpin a folder (Phase 4b) in its account's list. */
    fun togglePin(target: MediaTarget) {
        if (provider(target) == null) return
        folderPins.toggle(target.account, org.tegro.yamp.data.folders.PinnedFolder(target.ref.id, target.title, target.cover))
    }

    private val _artistDialog = MutableStateFlow<ArtistDialogState?>(null)
    val artistDialog: StateFlow<ArtistDialogState?> = _artistDialog.asStateFlow()

    fun destination(target: MediaTarget): PlayQueue? = player.activeQueue()?.takeIf {
        it.acceptsActiveEdits &&
            target.ref.fitsQueueOf(it.account?.let(::AccountId), target.account)
    }

    private fun provider(target: MediaTarget) =
        if (target.ref.fitsQueueOf(target.account)) accounts.provider(target.account) else null

    fun available(target: MediaTarget): Boolean = provider(target) != null

    /**
     * An album's action at once; an artist's after the dialog ([chooseArtist] opens it). [onAddTo] opens the queue
     * picker with the loaded tracks; [onDone] reports how many went where (null = nothing to say), [onFailed] that
     * nothing could be loaded, with the error when the service gave one.
     */
    fun albumAction(
        target: MediaTarget,
        action: MediaAction,
        destination: PlayQueue?,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onFailed: (ProviderError?) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit
    ) {
        val source = provider(target) ?: return onFailed(null)
        viewModelScope.launch {
            val loaded = when {
                target.isFolder -> source.folders?.tracks(target.ref)
                target.isPlaylist -> source.library?.playlistTracks(target.ref)
                else -> albumTracks(target.ref, source)
            }
            val tracks = (loaded as? Outcome.Ok)?.value
            if (tracks.isNullOrEmpty() || provider(target) !== source) onFailed((loaded as? Outcome.Err)?.error)
            else apply(target, action, destination, tracks, onAddTo, onDone, onAddToPlaylist, onFailed)
        }
    }

    private var artistProvider: MusicProvider? = null

    fun chooseArtist(target: MediaTarget, action: MediaAction, destination: PlayQueue?) {
        val source = provider(target)
        val pending = ArtistDialogState(target, action, destination)
        artistProvider = source
        _artistDialog.value = pending
        viewModelScope.launch {
            val page = source?.catalog?.artist(target.ref)
            if (_artistDialog.value !== pending) return@launch
            _artistDialog.value = if (page is Outcome.Ok && provider(target) === source) pending.copy(page = page.value)
            else pending.copy(failed = true)
        }
    }

    fun dismissArtist() {
        artistProvider = null
        _artistDialog.value = null
    }

    /**
     * The dialog's "Add" / "Play": the chosen tracks in release order ([artistTracks]: from every release only those
     * crediting the artist), then the action, one queue operation.
     */
    fun artistAction(
        choice: ArtistChoice,
        withExtras: Boolean,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onFailed: (ProviderError?) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit
    ) {
        val state = _artistDialog.value ?: return
        val page = state.page ?: return
        val source = artistProvider
        dismissArtist()
        if (source == null || provider(state.target) !== source) return onFailed(null)
        viewModelScope.launch {
            val tracks = when (choice) {
                ArtistChoice.POPULAR -> page.popularTracks
                ArtistChoice.ALBUMS -> artistTracks(page, withExtras) { (albumTracks(it, source) as? Outcome.Ok)?.value }
            }
            if (tracks.isEmpty() || provider(state.target) !== source) onFailed(null)
            else apply(state.target, state.action, state.destination, tracks, onAddTo, onDone, onAddToPlaylist, onFailed)
        }
    }

    private suspend fun apply(
        target: MediaTarget,
        action: MediaAction,
        destination: PlayQueue?,
        tracks: List<Track>,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit,
        onFailed: (ProviderError?) -> Unit
    ) {
        val account = target.account
        if (tracks.any { !it.ref.fitsQueueOf(account) }) return onFailed(null)
        val what = when {
            target.isArtist -> "artist"
            target.isFolder -> "folder"
            target.isPlaylist -> "playlist"
            else -> "album"
        }
        record(target.title, "${action.name.lowercase()} $what: ${tracks.size} tracks")
        when (action) {
            MediaAction.PLAY_NOW, MediaAction.SHUFFLE -> {
                onUserStarted()
                val queue = if (action == MediaAction.SHUFFLE) tracks.shuffled() else tracks
                player.playInAccount(account, queue)
            }
            MediaAction.PLAY_NEXT, MediaAction.ADD_TO_END -> {
                if (destination == null || !target.ref.fitsQueueOf(destination.account?.let(::AccountId), account)) {
                    return onFailed(null)
                }
                val success = if (action == MediaAction.PLAY_NEXT) player.playNextTracks(tracks, account, destination.id)
                else player.addToEnd(tracks, account, destination.id)
                if (success) onDone(tracks.size)
            }
            MediaAction.ADD_TO_QUEUE -> onAddTo(tracks, target.title)
            MediaAction.ADD_TO_PLAYLIST -> onAddToPlaylist(tracks)
            // A download counts and starts through the downloads view model, never through the queue
            MediaAction.DOWNLOAD -> Unit
        }
    }

    private suspend fun albumTracks(ref: MediaRef, source: MusicProvider): Outcome<List<Track>>? =
        when (val album = source.catalog?.album(ref)) {
            is Outcome.Ok -> Outcome.Ok(album.value.tracks)
            is Outcome.Err -> album
            null -> null
        }
}
