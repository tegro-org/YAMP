package org.tegro.yamp.presentation.main

import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.domain.model.WaveTuning
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.Flow
import org.tegro.yamp.presentation.main.components.MainTab
import org.tegro.yamp.domain.model.StartPage
import org.tegro.yamp.domain.model.StartMusic
import org.tegro.yamp.domain.model.AnimationMode
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.HomeKnob
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.tegro.yamp.data.account.AccountSessionManager
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.download.ItemDownloads
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.player.SleepTimerState
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.domain.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Playback and the "Liked" library with its downloads and settings. Accounts, search, playlists, radio
 * and updates have their own ViewModels; data and the network live in the repositories.
 */
@HiltViewModel
class MainViewModel @Inject constructor(
    private val signedInAccounts: org.tegro.yamp.data.account.SignedInAccounts,
    private val session: AccountSessionManager,
    private val playbackController: PlaybackController,
    private val settingsRepository: SettingsRepository,
    private val libraryRepository: LibraryRepository,
    private val downloadTriggers: DownloadTriggers,
    private val itemDownloads: ItemDownloads,
    networkMonitor: org.tegro.yamp.data.network.NetworkMonitor,
    offlineAvailability: org.tegro.yamp.data.download.OfflineAvailability,
    private val reactions: org.tegro.yamp.data.player.TrackReactions,
    private val playRequests: PlayRequests,
    private val plusGate: org.tegro.yamp.data.account.PlusGate,
    /** Which rows have hearts: the track's own account's provider says so (5b); MainScreen hands it to every list. */
    val trackHearts: org.tegro.yamp.data.favourites.ProviderTrackHearts,
    /** Which albums, artists and playlists have a heart: the item's own account's provider says so (5b); MainScreen hands it to every page and menu. */
    val itemHearts: org.tegro.yamp.data.favourites.ProviderItemHearts,
    /** Reads the accounts' favourites at start and on a pull (5b). */
    private val favouriteTriggers: org.tegro.yamp.data.favourites.FavouriteTriggers
) : ViewModel() {

    /** The Yandex accounts whose music is refused for want of Plus (D101): keys, `AccountId.value`. */
    val plusBlocked: StateFlow<Set<String>> = plusGate.blocked

    /** A start was refused for want of Plus: the account's name, for the message bar. */
    val plusRefused: SharedFlow<String> = playbackController.plusRefused

    /** A fresh sign-in of an account without Plus: its name until the notice is dismissed. */
    val plusNotice: StateFlow<String?> = session.plusNotice
    fun dismissPlusNotice() = session.dismissPlusNotice()

    /**
     * Any account of any provider is signed in: what decides between the app and the first-start chooser. Yandex
     * isn't required — with Jellyfin only the app runs on its queues.
     */
    val hasAnyAccount: StateFlow<Boolean> = signedInAccounts.accounts.map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, signedInAccounts.current().isNotEmpty())

    val needsYandexSignIn get() = signedInAccounts.needsYandexSignIn
    val needsJellyfinSignIn get() = signedInAccounts.needsJellyfinSignIn
    val canOpenMain = kotlinx.coroutines.flow.combine(hasAnyAccount, signedInAccounts.hasPendingSignIn) { ready, pending ->
        ready || pending
    }.stateIn(viewModelScope, SharingStarted.Eagerly, hasAnyAccount.value || signedInAccounts.hasPendingSignIn.value)

    // region Library

    val likedIdsByAccount = reactions.likedIdsByAccount
    /** A like or unlike the service refused: the screen says why. */
    val likeRefusals: SharedFlow<org.tegro.yamp.domain.provider.ProviderError> get() = reactions.refusals

    init {
        networkMonitor.isConnectedFlow
            .onEach { online ->
                if (online && (libraryRepository.likesSyncFailed.value || libraryRepository.likesWaitForNetwork())) loadLikedTracks()
            }
            .launchIn(viewModelScope)
        // Once music has sounded, the wave knob's play is a resume (see waveKnob)
        playbackController.isPlaying
            .onEach { if (it) playRequests.markPlayed() }
            .launchIn(viewModelScope)
    }

    /**
     * What the Library's download banner and the Music tab's dot show (5c-1): every item's audio download and every account's likes, as
     * one state, sampled off the main thread. Cover work never counts.
     */
    private val downloadStatusModel = org.tegro.yamp.data.download.DownloadStatusModel(
        viewModelScope, itemDownloads.items, networkMonitor.isConnectedFlow, playbackController.isPlaying
    )
    val downloadStatus: StateFlow<org.tegro.yamp.data.download.DownloadStatus> get() = downloadStatusModel.status

    /** The Music tab shows its dot: files are being fetched, or wait. */
    val downloadDot: StateFlow<Boolean> get() = downloadStatusModel.lightsTab

    /** The banner's Cancel is the notification's: every item stops after the file in progress, nothing is removed, nothing asks. */
    fun stopDownloads() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { itemDownloads.stopAll() }
    }

    /** A failed run's banner is closed until the next run. */
    fun dismissDownloadFailure() = downloadStatusModel.dismissFailed()

    /** The folded favourites groups (5c-1), `<account>|<kind>|<group>`: the Albums / Artists / Playlists pages' headers. */
    val foldedGroups: StateFlow<Set<String>> = settingsRepository.foldedGroups
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun setGroupFolded(account: String, kind: String, group: String, folded: Boolean) {
        viewModelScope.launch { settingsRepository.setGroupFolded(account, kind, group, folded) }
    }

    val steeringWheelOnLeft: StateFlow<Boolean> = settingsRepository.steeringWheelOnLeft
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.DEFAULT_STEERING_WHEEL_ON_LEFT)
    val linkState = playbackController.linkState

    /**
     * The «no network» banner: shown only when the playing or the next track of the queue is not available offline (or the server is
     * silent while the network is there), closed by the ✕ for this queue and this network episode. Memory only, off the main thread.
     */
    private val linkBannerModel = LinkBannerModel(
        viewModelScope, playbackController.linkProblem, playbackController.nowPlayingItem, playbackController.activeQueue,
        networkMonitor.isConnectedFlow, offlineAvailability::isAvailable, offlineAvailability.moved
    )
    val linkBanner get() = linkBannerModel.snapshot

    fun dismissLinkBanner(shown: LinkBannerSnapshot) = linkBannerModel.dismiss(shown)

    // endregion

    // region Playback state

    val currentSource: StateFlow<PlaylistSource> = playbackController.currentSource
    val currentPlaylist: StateFlow<List<Track>> = playbackController.currentPlaylist
    val currentTrack: StateFlow<Track?> = playbackController.currentTrack
    val nowPlayingItem = playbackController.nowPlayingItem
    val isPlaying: StateFlow<Boolean> = playbackController.isPlaying
    val isBuffering: StateFlow<Boolean> = playbackController.isBuffering
    val progress: StateFlow<Long> = playbackController.displayedProgress
    /** How far the current track is loaded: the lighter part of the progress bars ([Long.MAX_VALUE] = all of it). */
    val bufferedProgress: StateFlow<Long> = playbackController.bufferedProgress
    val seekLock: StateFlow<Float?> = playbackController.seekLock
    /** The next track's state: the Next button shows it (D81). */
    val nextTrack: StateFlow<org.tegro.yamp.domain.player.NextTrack> = playbackController.nextTrack
    val isFetchingMoreQueue: StateFlow<Boolean> = playbackController.isFetchingMoreQueue
    val wavePreview: StateFlow<List<Track>> = playbackController.wavePreview
    val streamQuality: StateFlow<String?> = playbackController.streamQuality
    val sleepTimer: StateFlow<SleepTimerState?> = playbackController.sleepTimer
    val playbackMessages: SharedFlow<String> = playbackController.messages
    /** The queues for the count badge, and the active one for the queue sheet's rows and modes. */
    val queues: StateFlow<List<org.tegro.yamp.domain.queue.QueueSummary>> = playbackController.queues
    val activeQueue: StateFlow<org.tegro.yamp.data.queue.ActiveQueue?> = playbackController.activeQueue

    /** The signed-in accounts as markers; markers show only with more than one (D58). */
    val accountTags: StateFlow<List<org.tegro.yamp.presentation.account.AccountTag>> = signedInAccounts.accounts
        .map { org.tegro.yamp.presentation.account.providerAccountTags(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, org.tegro.yamp.presentation.account.providerAccountTags(signedInAccounts.current()))

    /** The marker of [queue]'s account with more than one account; null otherwise (D58, D64). */
    fun markOf(tags: List<org.tegro.yamp.presentation.account.AccountTag>, account: String?): org.tegro.yamp.presentation.account.AccountTag? =
        if (tags.size > 1) tags.firstOrNull { it.key == account } else null

    // endregion

    init {
        downloadTriggers.onStart()
        favouriteTriggers.onStart()

        viewModelScope.launch {
            session.loadCached()
            session.syncAll()
        }
    }

    // region Library actions

    /** Pull-to-refresh and the Library tab: sync likes (joins a sync already running). */
    /** Pull-to-refresh also reads the downloads again: failed songs are queued, items refreshed (docs/downloads.md). */
    fun pullDownloads() {
        downloadTriggers.onPull()
        favouriteTriggers.onPull()
    }

    fun loadLikedTracks() {
        viewModelScope.launch { session.syncLikes() }
    }

    /**
     * The heart: a track's like, or a station's favourite (shared with the player in the notification). It writes to the
     * track's own account (5b); a provider without favourites for tracks has nothing to write and ignores it.
     */
    fun toggleLike(track: Track, account: AccountId?) {
        reactions.toggleLike(track, account)
    }

    /** Every track dislike from any place: the screen offers Undo for it. */
    val dislikes: kotlinx.coroutines.flow.SharedFlow<org.tegro.yamp.data.player.Dislike> get() = reactions.dislikes

    fun undoDislike(dislike: org.tegro.yamp.data.player.Dislike) = reactions.undoDislike(dislike)

    /** "Не нравится": a track leaves the wave and the next one plays; a station leaves the favourites. */
    fun dislikeTrack(track: Track, account: AccountId?) {
        if (track.ref.service != org.tegro.yamp.domain.account.Provider.YANDEX && !track.isRadio) return
        val playing = nowPlayingItem.value ?: return
        if (playing.track.ref == track.ref && playing.account == account) reactions.dislike(track, account)
    }

    /** What plays now and what the server offered, for the quality details in the player. */
    fun qualityDetails() = playbackController.qualityDetails()

    /** Clears rebuildable lists without deleting downloads or pending writes. */
    fun clearMusicCache() = session.launch { clearMusicCache() }

    // endregion

    // region Playback: delegated to the process-wide PlaybackController

    fun startSelectedWave() {
        viewModelScope.launch {
            playbackController.awaitRestoredSession()
            if (!isPlaying.value && activeQueue.value?.queue?.kind == org.tegro.yamp.domain.queue.QueueKind.WAVE) {
                homeKnob(wavePage = true, pagePlays = false)
            }
        }
    }
    fun playWaveFrom(trackId: String) {
        playRequests.userStarted()
        playbackController.playWaveFrom(trackId)
    }

    /**
     * The big knob on the first tab — the active queue's page (D49). It starts what the page shows (the wave,
     * or the queue at its cursor when a live station plays or nothing does), or plays the session restored at
     * launch: both count as switching music on (the full player may open). A play after the user's own pause
     * is a resume and opens nothing; so are the mini-player's buttons.
     */
    fun homeKnob(wavePage: Boolean, pagePlays: Boolean) {
        val press = HomeKnob.press(wavePage, pagePlays, playbackController.isPlaying.value, playRequests.hasPlayed)
        if (press.opensPlayer) playRequests.userStarted()
        when (press.action) {
            HomeKnob.Action.START_WAVE -> playbackController.playMyVibe()
            // The cursor track, where the queue was left; a queue without a cursor starts from its first entry
            HomeKnob.Action.START_QUEUE -> activeQueue.value?.cursorEntry?.let { playbackController.playEntry(it.entryId) }
                ?: playbackController.play()
            HomeKnob.Action.TOGGLE -> playbackController.togglePlayPause()
        }
    }

    fun loadMoreQueue() = playbackController.loadMoreQueue()

    fun playTrack(
        trackId: String,
        playlist: List<Track>,
        source: PlaylistSource,
        byUser: Boolean = true,
        account: AccountId
    ) {
        if (byUser) playRequests.userStarted()
        playbackController.playInAccount(account, playlist, trackId, source)
    }

    // region My Wave: tuning and a wave by a track

    val waveTuning: StateFlow<WaveTuning> = playbackController.waveTuning
    val waveSeed: StateFlow<Track?> = playbackController.waveSeed
    val trackWaveStarted: Flow<Track> = playbackController.trackWaveStarted

    fun setWaveTuning(tuning: WaveTuning) = playbackController.setWaveTuning(tuning)
    fun startTrackWave(track: Track, owner: AccountId) {
        playRequests.userStarted()
        playbackController.startTrackWave(track, owner)
    }
    /** The active queue is My Wave: the wave controls are wave-internal there and "Start radio" elsewhere (D54). */
    val waveActive: StateFlow<Boolean> = activeQueue
        .map { it?.queue?.kind == org.tegro.yamp.domain.queue.QueueKind.WAVE }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** D54, the one place the choice is made: a wave by [track] on My Wave, the radio picker on any other queue. */
    fun waveOrRadio(track: Track, owner: AccountId, openRadioPicker: () -> Unit) {
        val queue = activeQueue.value?.queue
        if (queue?.account == owner.value && queue.kind == org.tegro.yamp.domain.queue.QueueKind.WAVE) {
            startTrackWave(track, owner)
        } else openRadioPicker()
    }

    fun returnToMyWave() = playbackController.returnToMyWave()
    fun undoTrackWave() = playbackController.undoTrackWave()

    // endregion

    // region Launch and the look of things

    /** The user's latest start of music: the screen opens the full player for it, if [expandsOnPlay]. */
    val musicStarts: StateFlow<PlayRequests.Start?> = playRequests.starts

    /** «Разворачивать плеер», read when a start comes. */
    suspend fun expandsOnPlay(): Boolean = settingsRepository.expandPlayerOnPlay.first()

    /** "Без ненормативной лексики": what is shown as coming next leaves out what will be passed over. */
    val skipExplicit: StateFlow<Boolean> = settingsRepository.skipExplicit
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val swipeToCloseMiniPlayer: StateFlow<Boolean> = settingsRepository.swipeToCloseMiniPlayer
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    /** Settings → Player: the Car layout, three next tracks, likes by gestures. */
    val playerCarLayout: StateFlow<Boolean> = settingsRepository.playerCarLayout
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val playerNextThree: StateFlow<Boolean> = settingsRepository.playerNextThree
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val likeGestures: StateFlow<Boolean> = settingsRepository.likeGestures
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The Music library's List / Grid look (S4), for the catalog pages and the folder browser. */
    val musicViewMode: StateFlow<org.tegro.yamp.domain.model.ViewMode> = settingsRepository.musicViewMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, org.tegro.yamp.domain.model.ViewMode.LIST)
    val carClock: StateFlow<Boolean> = settingsRepository.carClock
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val animationMode: StateFlow<AnimationMode?> = settingsRepository.animationMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The tab the app opens on; null until the setting has been read, so no other tab flashes first. */
    val startTab: StateFlow<MainTab?> = combine(settingsRepository.startPage, settingsRepository.lastTab) { page, last ->
        when (page) {
            StartPage.WAVE -> MainTab.HOME
            StartPage.CAR -> MainTab.PLAYER
            StartPage.LAST -> MainTab.entries.firstOrNull { it.route == last } ?: MainTab.HOME
        }
    }.take(1).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun rememberTab(tab: MainTab) {
        viewModelScope.launch { settingsRepository.setLastTab(tab.route) }
    }

    /**
     * "Music on launch": once per opening of the app ([launch], see MainActivity), and never over music that
     * already plays.
     */
    fun applyStartMusic(launch: Long) {
        if (!hasAnyAccount.value || !playRequests.claimLaunchStart(launch)) return
        viewModelScope.launch {
            val mode = settingsRepository.startMusic.first()
            playbackController.awaitRestoredSession()
            if (playbackController.isPlaying.value) return@launch
            if (mode == StartMusic.OFF) {
                // Head unit: a short silent start makes YAMP the unit's player (docs/hu-claim-probe.md)
                if (settingsRepository.claimMediaOnStart.first()) playbackController.claimSessionAtStart()
                return@launch
            }
            // "My Wave" is the first signed-in Yandex account's wave (D35, revised); with none the last queue resumes
            when (val action = StartMusicPlan.action(mode, signedInAccounts.current())) {
                StartMusicPlan.Action.Resume -> playbackController.play()
                is StartMusicPlan.Action.PlayWave -> playbackController.playMyVibe(action.account)
                StartMusicPlan.Action.Nothing -> Unit
            }
        }
    }

    // endregion

    fun playNext() = playbackController.playNext()

    fun actOnBanner(shown: LinkBannerSnapshot, offline: Boolean) {
        val item = shown.item ?: return
        if (shown != linkBanner.value || !item.sameEntry(nowPlayingItem.value)) return
        if (!item.track.isRadio && item.queueId != activeQueue.value?.queue?.id) return
        if (offline) playbackController.playOfflineMix(item) else playbackController.play(item)
    }

    fun playPrev() = playbackController.playPrev()

    fun togglePlayPause() = playbackController.togglePlayPause()

    fun seekTo(positionMs: Long) = playbackController.seekTo(positionMs)

    fun removeEntry(entryId: Long) = playbackController.removeEntry(entryId)
    fun moveEntry(entryId: Long, targetId: Long) = playbackController.moveEntry(entryId, targetId)

    fun enqueueNext(track: Track, account: AccountId, queueId: Long) = playbackController.enqueueNext(track, account, queueId)

    /** "Add to end of queue" for a track or a whole list. */
    fun addToEnd(tracks: List<Track>, account: AccountId, queueId: Long) = playbackController.addToEnd(tracks, account, queueId)

    /**
     * History's row: the track plays now, right after the cursor; the active queue goes on after it. A track that
     * queue cannot take goes to the row's [account] (D84).
     */
    fun playNowKeepQueue(track: Track, account: AccountId) {
        playRequests.userStarted()
        playbackController.playNowKeepQueue(track, account)
    }

    /** The queue sheet's row: that entry, so a track that is in the queue twice works. */
    fun playEntry(entryId: Long) {
        playRequests.userStarted()
        playbackController.playEntry(entryId)
    }

    fun setShuffle(on: Boolean) = playbackController.setShuffle(on)
    fun setRepeat(mode: org.tegro.yamp.domain.queue.RepeatMode) = playbackController.setRepeat(mode)

    fun stopAndClearPlayer() = playbackController.stopAndClear()

    fun setSleepTimer(minutes: Int) = playbackController.setSleepTimer(minutes)

    fun setSleepAtEndOfTrack() = playbackController.setSleepAtEndOfTrack()

    fun cancelSleepTimer() = playbackController.cancelSleepTimer()

    // endregion
}

/** The liked ids of every account of [accounts] that has favourites, by account key. */
internal fun likedIdsByAccount(
    accounts: Flow<List<org.tegro.yamp.domain.account.ProviderAccount>>,
    favoritesOf: (org.tegro.yamp.domain.account.AccountId) -> org.tegro.yamp.domain.provider.Favorites?
): Flow<Map<String, Set<String>>> = org.tegro.yamp.data.favourites.likedIdsOfAccounts(accounts, favoritesOf)

internal fun likedIdsIn(account: AccountId?, byAccount: Map<String, Set<String>>): Set<String> =
    account?.let { byAccount[it.value] }.orEmpty()
