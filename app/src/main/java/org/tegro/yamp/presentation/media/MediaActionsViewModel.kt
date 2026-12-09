package org.tegro.yamp.presentation.media

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
internal interface MediaAccounts {
    /** [account]'s provider; null when it is not signed in. */
    fun provider(account: AccountId): MusicProvider?

    /** The Yandex account in context. */
    fun context(): AccountId?

    /** The account a non-Yandex [ref] names: "This device", or the first signed-in one on its server (D78). */
    fun ofRef(ref: MediaRef): AccountId?
}

/** What the album / artist actions ask the player to do. */
internal interface MediaPlayer {
    /** The active queue's account; null with no queue or a queue of none. */
    fun activeAccount(): AccountId?
    fun hasQueue(): Boolean
    fun playInAccount(account: AccountId, tracks: List<Track>)
    fun playFrom(tracks: List<Track>)
    fun playNextTracks(tracks: List<Track>)
    fun addToEnd(tracks: List<Track>)
}

/**
 * Album / artist actions (tasks/todo.md "Album / artist actions"): loads the tracks through the item's account — the
 * page's or list's it was held on (5a-5), else found from the ref (Yandex: the context account; Jellyfin: an account
 * on its server, D78) — and hands them to the queue in one operation: play now, play next, add to end, or the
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
        accountContext: AccountContext,
        playbackController: PlaybackController,
        playRequests: PlayRequests,
        journal: PlaybackJournal,
        folderPins: org.tegro.yamp.data.folders.FolderPins
    ) : this(
        object : MediaAccounts {
            override fun provider(account: AccountId) = registry.provider(account)
            override fun context() = accountContext.current()
            override fun ofRef(ref: MediaRef) = accountContext.accountOf(ref)
        },
        object : MediaPlayer {
            override fun activeAccount() = playbackController.activeQueue.value?.queue?.account?.let(::AccountId)
            override fun hasQueue() = playbackController.activeQueue.value != null
            override fun playInAccount(account: AccountId, tracks: List<Track>) = playbackController.playInAccount(account, tracks, null)
            override fun playFrom(tracks: List<Track>) = playbackController.playFrom(tracks, PlaylistSource.SEARCH, null)
            override fun playNextTracks(tracks: List<Track>) {
                playbackController.playNextTracks(tracks)
            }
            override fun addToEnd(tracks: List<Track>) {
                playbackController.addToEnd(tracks)
            }
        },
        playRequests::userStarted,
        { title, line -> journal.record(PlaybackJournal.Kind.TAP, title, line) },
        folderPins
    )

    /** Pin / Unpin a folder (Phase 4b) in its account's list. */
    fun togglePin(target: MediaTarget) {
        val account = accountOf(target) ?: return
        folderPins.toggle(account, org.tegro.yamp.data.folders.PinnedFolder(target.ref.id, target.title, target.cover))
    }

    private val _artistDialog = MutableStateFlow<ArtistDialogState?>(null)
    val artistDialog: StateFlow<ArtistDialogState?> = _artistDialog.asStateFlow()

    /** Whether the active queue can take [target]'s tracks (D84): "Play next" and "Add to end" show only then. */
    fun fitsActiveQueue(target: MediaTarget): Boolean {
        if (!player.hasQueue()) return true
        val activeAccount = player.activeAccount()
        // A playlist knows its account: another Yandex account's list does not fit the active queue of a different one
        if (otherAccountsPlaylist(target, activeAccount)) return false
        return target.ref.fitsQueueOf(activeAccount)
    }

    private fun otherAccountsPlaylist(target: MediaTarget, active: AccountId?): Boolean =
        target.isPlaylist && target.account != null && active != null && target.account != active

    /**
     * An album's action at once; an artist's after the dialog ([chooseArtist] opens it). [onAddTo] opens the queue
     * picker with the loaded tracks; [onDone] reports how many went where (null = nothing to say), [onFailed] that
     * nothing could be loaded, with the error when the service gave one.
     */
    fun albumAction(
        target: MediaTarget,
        action: MediaAction,
        onAddTo: (List<Track>, String) -> Unit,
        onDone: (Int) -> Unit,
        onFailed: (ProviderError?) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit = {}
    ) {
        viewModelScope.launch {
            val loaded = when {
                target.isFolder -> folderTracks(target)
                target.isPlaylist -> playlistTracks(target)
                else -> albumTracks(target.ref, accountOf(target))
            }
            val tracks = (loaded as? Outcome.Ok)?.value
            if (tracks.isNullOrEmpty()) onFailed((loaded as? Outcome.Err)?.error)
            else apply(target, action, tracks, onAddTo, onDone, onAddToPlaylist)
        }
    }

    fun chooseArtist(target: MediaTarget, action: MediaAction) {
        _artistDialog.value = ArtistDialogState(target, action)
        viewModelScope.launch {
            val page = catalogOf(accountOf(target))?.artist(target.ref)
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
        onFailed: (ProviderError?) -> Unit,
        onAddToPlaylist: (List<Track>) -> Unit = {}
    ) {
        val state = _artistDialog.value ?: return
        val page = state.page ?: return
        _artistDialog.value = null
        val account = accountOf(state.target)
        viewModelScope.launch {
            val tracks = when (choice) {
                ArtistChoice.POPULAR -> page.popularTracks
                ArtistChoice.ALBUMS -> artistTracks(page, withExtras) { (albumTracks(it, account) as? Outcome.Ok)?.value }
            }
            if (tracks.isEmpty()) onFailed(null) else apply(state.target, state.action, tracks, onAddTo, onDone, onAddToPlaylist)
        }
    }

    private fun apply(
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
        record(target.title, "${action.name.lowercase()} $what: ${tracks.size} tracks")
        when (action) {
            MediaAction.PLAY_NOW, MediaAction.SHUFFLE -> {
                onUserStarted()
                val account = accountOf(target)
                val queue = if (action == MediaAction.SHUFFLE) tracks.shuffled() else tracks
                // Another service's, or another Yandex account's (not the context): its own queue
                if (account != null && (account.provider != Provider.YANDEX || account != accounts.context())) player.playInAccount(account, queue)
                else player.playFrom(queue)
            }
            MediaAction.PLAY_NEXT -> {
                player.playNextTracks(tracks)
                onDone(tracks.size)
            }
            MediaAction.ADD_TO_END -> {
                player.addToEnd(tracks)
                onDone(tracks.size)
            }
            MediaAction.ADD_TO_QUEUE -> onAddTo(tracks, target.title)
            MediaAction.ADD_TO_PLAYLIST -> onAddToPlaylist(tracks)
            // A download counts and starts through the downloads view model, never through the queue
            MediaAction.DOWNLOAD -> Unit
        }
    }

    /** Every track under a folder, subfolders included, in folder order (Phase 4b). */
    private suspend fun folderTracks(target: MediaTarget): Outcome<List<Track>>? =
        accountOf(target)?.let(accounts::provider)?.folders?.tracks(target.ref)

    /** A playlist's tracks through its page's account (5a-4: any account's playlists have this menu). */
    private suspend fun playlistTracks(target: MediaTarget): Outcome<List<Track>>? =
        accountOf(target)?.let(accounts::provider)?.library?.playlistTracks(target.ref)

    private suspend fun albumTracks(ref: MediaRef, account: AccountId?): Outcome<List<Track>>? =
        when (val album = catalogOf(account)?.album(ref)) {
            is Outcome.Ok -> Outcome.Ok(album.value.tracks)
            is Outcome.Err -> album
            null -> null
        }

    private fun catalogOf(account: AccountId?): Catalog? = account?.let(accounts::provider)?.catalog

    /** The target's own account, else (Yandex) the context account (D56), (other services) the one its ref names (D78). */
    fun accountOf(target: MediaTarget): AccountId? = target.account
        ?: if (target.ref.providerType == MediaRef.PROVIDER_YANDEX) accounts.context() else accounts.ofRef(target.ref)
}
