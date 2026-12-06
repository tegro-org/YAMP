package org.tegro.yamp.presentation.media

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaybackJournal
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.Catalog
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.fitsQueueOf
import javax.inject.Inject

/** The artist dialog: the page loaded for its counts, or still loading / failed. */
data class ArtistDialogState(
    val target: MediaTarget,
    val action: MediaAction,
    val page: ArtistPage? = null,
    val failed: Boolean = false
)

/**
 * Album / artist actions (tasks/todo.md "Album / artist actions"): loads the tracks through the item's own account
 * (Yandex: the context account; Jellyfin: an account on its server, D78) and hands them to the queue in one
 * operation — play now, play next, add to end, or the "Add to queue…" picker.
 */
@HiltViewModel
class MediaActionsViewModel @Inject constructor(
    private val registry: ProviderRegistry,
    private val accountContext: AccountContext,
    private val playbackController: PlaybackController,
    private val playRequests: PlayRequests,
    private val journal: PlaybackJournal,
    private val folderPins: org.tegro.yamp.data.folders.FolderPins
) : ViewModel() {

    /** Pin / Unpin a folder (Phase 4b) in its account's list. */
    fun togglePin(target: MediaTarget) {
        val account = target.account ?: accountOf(target.ref) ?: return
        folderPins.toggle(account, org.tegro.yamp.data.folders.PinnedFolder(target.ref.id, target.title, target.cover))
    }

    private val _artistDialog = MutableStateFlow<ArtistDialogState?>(null)
    val artistDialog: StateFlow<ArtistDialogState?> = _artistDialog.asStateFlow()

    /** Whether the active queue can take [target]'s tracks (D84): "Play next" and "Add to end" show only then. */
    fun fitsActiveQueue(target: MediaTarget): Boolean {
        val active = playbackController.activeQueue.value ?: return true
        val activeAccount = active.queue.account?.let(::AccountId)
        // A playlist knows its account: another Yandex account's list does not fit the active queue of a different one
        if (otherAccountsPlaylist(target, activeAccount)) return false
        return target.ref.fitsQueueOf(activeAccount)
    }

    private fun otherAccountsPlaylist(target: MediaTarget, active: AccountId?): Boolean =
        target.isPlaylist && target.account != null && active != null && target.account != active

    /**
     * An album's action at once; an artist's after the dialog ([chooseArtist] opens it). [onAddTo] opens the queue
     * picker with the loaded tracks; [onDone] reports how many went where (null = nothing to say), [onFailed] that
     * nothing could be loaded.
     */
    fun albumAction(
        target: MediaTarget,
        action: MediaAction,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onFailed: () -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit = {}
    ) {
        viewModelScope.launch {
            val tracks = when {
                target.isFolder -> folderTracks(target)
                target.isPlaylist -> playlistTracks(target)
                else -> albumTracks(target.ref)
            }
            if (tracks.isNullOrEmpty()) onFailed() else apply(target, action, tracks, onAddTo, onDone, onAddToPlaylist)
        }
    }

    fun chooseArtist(target: MediaTarget, action: MediaAction) {
        _artistDialog.value = ArtistDialogState(target, action)
        viewModelScope.launch {
            val page = catalogOf(target.ref)?.artist(target.ref)
            _artistDialog.value = _artistDialog.value?.takeIf { it.target == target }?.let { state ->
                if (page is Outcome.Ok) state.copy(page = page.value) else state.copy(failed = true)
            }
        }
    }

    fun dismissArtist() {
        _artistDialog.value = null
    }

    /** The dialog's "Add" / "Play": the chosen tracks in release order, then the action, one queue operation. */
    fun artistAction(
        choice: ArtistChoice,
        withExtras: Boolean,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onFailed: () -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit = {}
    ) {
        val state = _artistDialog.value ?: return
        val page = state.page ?: return
        _artistDialog.value = null
        viewModelScope.launch {
            val tracks = when (choice) {
                ArtistChoice.POPULAR -> page.popularTracks
                ArtistChoice.ALBUMS -> loadAlbums(artistReleases(page, withExtras).map { it.ref })
            }
            if (tracks.isEmpty()) onFailed() else apply(state.target, state.action, tracks, onAddTo, onDone, onAddToPlaylist)
        }
    }

    private suspend fun apply(
        target: MediaTarget,
        action: MediaAction,
        tracks: List<Track>,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit
    ) {
        val what = when {
            target.isArtist -> "artist"
            target.isFolder -> "folder"
            target.isPlaylist -> "playlist"
            else -> "album"
        }
        journal.record(PlaybackJournal.Kind.TAP, target.title, "${action.name.lowercase()} $what: ${tracks.size} tracks")
        when (action) {
            MediaAction.PLAY_NOW, MediaAction.SHUFFLE -> {
                playRequests.userStarted()
                val account = target.account ?: accountOf(target.ref)
                val queue = if (action == MediaAction.SHUFFLE) tracks.shuffled() else tracks
                // Another service's, or another Yandex account's (not the context): its own queue
                if (account != null && (account.provider != Provider.YANDEX || account != accountContext.current())) playbackController.playInAccount(account, queue, null)
                else playbackController.playFrom(queue, PlaylistSource.SEARCH, null)
            }
            MediaAction.PLAY_NEXT -> {
                playbackController.playNextTracks(tracks)
                onDone(tracks.size)
            }
            MediaAction.ADD_TO_END -> {
                playbackController.addToEnd(tracks)
                onDone(tracks.size)
            }
            MediaAction.ADD_TO_QUEUE -> onAddTo(tracks, target.title)
            MediaAction.ADD_TO_PLAYLIST -> onAddToPlaylist(tracks)
        }
    }

    /** Every track under a folder, subfolders included, in folder order (Phase 4b). */
    private suspend fun folderTracks(target: MediaTarget): List<Track>? {
        val account = target.account ?: accountOf(target.ref) ?: return null
        return (registry.provider(account)?.folders?.tracks(target.ref) as? Outcome.Ok)?.value
    }

    /** A playlist's tracks through its page's account (5a-4: any account's playlists have this menu). */
    private suspend fun playlistTracks(target: MediaTarget): List<Track>? {
        val account = target.account ?: accountOf(target.ref) ?: return null
        return (registry.provider(account)?.library?.playlistTracks(target.ref) as? Outcome.Ok)?.value
    }

    private suspend fun albumTracks(ref: MediaRef): List<Track>? =
        (catalogOf(ref)?.album(ref) as? Outcome.Ok)?.value?.tracks

    /** Every album's tracks, a few requests at a time, in the given order; an album that fails is left out. */
    private suspend fun loadAlbums(refs: List<MediaRef>): List<Track> = coroutineScope {
        val gate = Semaphore(PARALLEL_LOADS)
        refs.map { ref -> async { gate.withPermit { albumTracks(ref).orEmpty() } } }.awaitAll().flatten()
    }

    private fun catalogOf(ref: MediaRef): Catalog? = accountOf(ref)?.let(registry::provider)?.catalog

    /** Yandex: the context account (D56); Jellyfin: the signed-in account on the item's server (D78). */
    private fun accountOf(ref: MediaRef): AccountId? =
        if (ref.providerType == MediaRef.PROVIDER_YANDEX) accountContext.current()
        else accountContext.accountOf(org.tegro.yamp.domain.queue.TrackRef.of(ref.provider, ref.id))

    private companion object {
        const val PARALLEL_LOADS = 4
    }
}
