package org.tegro.yamp.presentation.media

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.player.StartList
import org.tegro.yamp.data.player.StartRequest
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaybackJournal
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Catalog
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.artistTracks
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

/** The accounts the album / artist actions act in. */
internal fun interface MediaAccounts {
    /** [account]'s provider; null when it is not signed in. */
    fun provider(account: AccountId): MusicProvider?
}

/** What the album / artist actions ask the player to do. */
internal interface MediaPlayer {
    fun activeQueue(): PlayQueue?
    /** The controller's `requestStart`: it asks before anything is replaced (D125). */
    fun start(request: StartRequest)
    /** [account]'s [tracks] right after the current track; the number really inserted (0: the queue took none), once done. */
    suspend fun playNextTracks(tracks: List<Track>, account: AccountId): Int
    /** [account]'s [tracks] at the end of the active queue (its own, with none); the number really inserted, once done. */
    suspend fun addToEnd(tracks: List<Track>, account: AccountId): Int
}

/**
 * Album / artist actions (tasks/todo.md "Album / artist actions"): loads the tracks through the item's account
 * ([MediaTarget.account]) and hands them to the queue in one operation: Play / Shuffle (asked where it goes, D125),
 * play next, add to end, or the "Add to queue…" picker.
 */
@HiltViewModel
class MediaActionsViewModel internal constructor(
    private val accounts: MediaAccounts,
    private val player: MediaPlayer,
    private val record: (title: String, line: String) -> Unit,
    private val folderPins: org.tegro.yamp.data.folders.FolderPins,
    /** True when the account must sign in again (D126), which is then told: nothing is read or sent for it. */
    private val refused: (AccountId) -> Boolean = { false }
) : ViewModel() {

    // Narrow seams instead of the registry and the player, so a test can build it
    @Inject
    constructor(
        registry: ProviderRegistry,
        playbackController: PlaybackController,
        journal: PlaybackJournal,
        folderPins: org.tegro.yamp.data.folders.FolderPins,
        signInGate: org.tegro.yamp.data.account.SignInGate
    ) : this(
        MediaAccounts { registry.provider(it) },
        object : MediaPlayer {
            override fun activeQueue() = playbackController.activeQueue.value?.queue
            override fun start(request: StartRequest) = playbackController.requestStart(request)
            override suspend fun playNextTracks(tracks: List<Track>, account: AccountId) =
                playbackController.playNextTracks(tracks, account).await()
            override suspend fun addToEnd(tracks: List<Track>, account: AccountId) =
                playbackController.addToEnd(tracks, account).await()
        },
        { title, line -> journal.record(PlaybackJournal.Kind.TAP, title, line) },
        folderPins,
        signInGate::refuse
    )

    /** Pin / Unpin a folder (Phase 4b) in its account's list. */
    fun togglePin(target: MediaTarget) =
        folderPins.toggle(target.account, org.tegro.yamp.data.folders.PinnedFolder(target.ref.id, target.title, target.cover))

    private val _artistDialog = MutableStateFlow<ArtistDialogState?>(null)
    val artistDialog: StateFlow<ArtistDialogState?> = _artistDialog.asStateFlow()

    /** Whether the user may add [target]'s tracks to the active queue (D124): "Play next" and "Add to end" show only then. */
    fun fitsActiveQueue(target: MediaTarget): Boolean {
        val queue = player.activeQueue() ?: return true
        if (queue.origin == PlaybackController.OFFLINE_MIX_ORIGIN) return false
        val activeQueueAccount = queue.account?.let(::AccountId)
        // A playlist knows its account: another Yandex account's list does not fit the active queue of a different one
        if (otherAccountsPlaylist(target, activeQueueAccount)) return false
        return target.ref.fitsQueueOf(activeQueueAccount, target.account)
    }

    private fun otherAccountsPlaylist(target: MediaTarget, active: AccountId?): Boolean =
        target.isPlaylist && active != null && target.account != active

    /**
     * An album's action at once; an artist's after the dialog ([chooseArtist] opens it). [onAddTo] opens the queue
     * picker with the loaded tracks; [onDone] reports how many really went into the queue (never 0), [onFailed] that
     * nothing could be loaded, with the error when the service gave one, [onNotAdded] that the queue took none, or that
     * writing to it failed.
     */
    fun albumAction(
        target: MediaTarget,
        action: MediaAction,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onNotAdded: (writeFailed: Boolean) -> Unit,
        onFailed: (ProviderError?) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit = {}
    ) {
        if (refused(target.account)) return
        viewModelScope.launch {
            val loaded = when {
                target.isFolder -> folderTracks(target)
                target.isPlaylist -> playlistTracks(target)
                else -> albumTracks(target.ref, target.account)
            }
            val tracks = (loaded as? Outcome.Ok)?.value
            if (tracks.isNullOrEmpty()) onFailed((loaded as? Outcome.Err)?.error)
            else apply(target, action, tracks, onAddTo, onDone, onNotAdded, onAddToPlaylist)
        }
    }

    fun chooseArtist(target: MediaTarget, action: MediaAction) {
        if (refused(target.account)) return
        _artistDialog.value = ArtistDialogState(target, action)
        viewModelScope.launch {
            val page = catalogOf(target.account)?.artist(target.ref)
            _artistDialog.value = _artistDialog.value?.takeIf { it.target == target }?.let { state ->
                if (page is Outcome.Ok) state.copy(page = page.value) else state.copy(failed = true)
            }
        }
    }

    fun dismissArtist() {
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
        onNotAdded: (writeFailed: Boolean) -> Unit,
        onFailed: (ProviderError?) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit = {}
    ) {
        val state = _artistDialog.value ?: return
        val page = state.page ?: return
        _artistDialog.value = null
        val account = state.target.account
        viewModelScope.launch {
            val tracks = when (choice) {
                ArtistChoice.POPULAR -> page.popularTracks
                ArtistChoice.ALBUMS -> artistTracks(page, withExtras) { (albumTracks(it, account) as? Outcome.Ok)?.value }
            }
            if (tracks.isEmpty()) onFailed(null) else apply(state.target, state.action, tracks, onAddTo, onDone, onNotAdded, onAddToPlaylist)
        }
    }

    private suspend fun apply(
        target: MediaTarget,
        action: MediaAction,
        tracks: List<Track>,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onNotAdded: (writeFailed: Boolean) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit
    ) {
        val what = when {
            target.isArtist -> "artist"
            target.isFolder -> "folder"
            target.isPlaylist -> "playlist"
            else -> "album"
        }
        record(target.title, "${action.name.lowercase()} $what: ${tracks.size} tracks")
        when (action) {
            // A list, not a song: the controller asks where it goes (D125)
            MediaAction.PLAY_NOW, MediaAction.SHUFFLE -> player.start(
                StartRequest.list(
                    listOf(StartList(target.account, tracks)), action == MediaAction.SHUFFLE, PlaylistSource.SEARCH, target.title
                )
            )
            // The queue answers after its operation ran: it may take only some of the tracks, or none (D84)
            MediaAction.PLAY_NEXT -> reportAdded({ player.playNextTracks(tracks, target.account) }, onDone, onNotAdded)
            MediaAction.ADD_TO_END -> reportAdded({ player.addToEnd(tracks, target.account) }, onDone, onNotAdded)
            MediaAction.ADD_TO_QUEUE -> onAddTo(tracks, target.title)
            MediaAction.ADD_TO_PLAYLIST -> onAddToPlaylist(tracks)
            // A download counts and starts through the downloads view model, never through the queue
            MediaAction.DOWNLOAD -> Unit
        }
    }

    private suspend fun reportAdded(add: suspend () -> Int, onDone: (Int) -> Unit, onNotAdded: (writeFailed: Boolean) -> Unit) {
        val inserted = try {
            add()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            // The queue could not be written (a full disk): said here, it must not end the app from this scope
            Log.e("MediaActions", "Adding to the queue failed", failure)
            onNotAdded(true)
            return
        }
        if (inserted > 0) onDone(inserted) else onNotAdded(false)
    }

    /** Every track under a folder, subfolders included, in folder order (Phase 4b). */
    private suspend fun folderTracks(target: MediaTarget): Outcome<List<Track>>? =
        accounts.provider(target.account)?.folders?.tracks(target.ref)

    /** A playlist's tracks through its page's account (5a-4: any account's playlists have this menu). */
    private suspend fun playlistTracks(target: MediaTarget): Outcome<List<Track>>? =
        accounts.provider(target.account)?.library?.playlistTracks(target.ref)

    private suspend fun albumTracks(ref: MediaRef, account: AccountId): Outcome<List<Track>>? =
        when (val album = catalogOf(account)?.album(ref)) {
            is Outcome.Ok -> Outcome.Ok(album.value.tracks)
            is Outcome.Err -> album
            null -> null
        }

    private fun catalogOf(account: AccountId): Catalog? = accounts.provider(account)?.catalog
}
