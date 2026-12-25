package org.tegro.yamp.presentation.main

import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.queue.fitsQueueOf
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.domain.model.WaveTuning
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import org.tegro.yamp.domain.account.Provider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.Flow
import org.tegro.yamp.presentation.main.components.MainTab
import org.tegro.yamp.domain.model.StartPage
import org.tegro.yamp.domain.model.StartMusic
import org.tegro.yamp.domain.model.AnimationMode
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.StartChoice
import org.tegro.yamp.data.player.StartList
import org.tegro.yamp.data.player.StartQuestion
import org.tegro.yamp.data.player.StartRequest
import org.tegro.yamp.data.player.HomeKnob
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.tegro.yamp.data.account.AccountSessionManager
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.download.ItemDownloads
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.player.SleepTimerState
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.domain.repository.AuthRepository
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
    authRepository: AuthRepository,
    private val signedInAccounts: org.tegro.yamp.data.account.SignedInAccounts,
    private val session: AccountSessionManager,
    private val playbackController: PlaybackController,
    private val settingsRepository: SettingsRepository,
    private val libraryRepository: LibraryRepository,
    private val downloadManager: TrackDownloadManager,
    private val downloadTriggers: DownloadTriggers,
    private val itemDownloads: ItemDownloads,
    networkMonitor: org.tegro.yamp.data.network.NetworkMonitor,
    offlineAvailability: org.tegro.yamp.data.download.OfflineAvailability,
    private val reactions: org.tegro.yamp.data.player.TrackReactions,
    private val playRequests: PlayRequests,
    private val plusGate: org.tegro.yamp.data.account.PlusGate,
    private val signInGate: org.tegro.yamp.data.account.SignInGate,
    registry: org.tegro.yamp.data.provider.ProviderRegistry,
    /** Which rows have hearts: the track's own account's provider says so (5b); MainScreen hands it to every list. */
    val trackHearts: org.tegro.yamp.data.favourites.ProviderTrackHearts,
    /** Which albums, artists and playlists have a heart: the item's own account's provider says so (5b); MainScreen hands it to every page and menu. */
    val itemHearts: org.tegro.yamp.data.favourites.ProviderItemHearts,
    /** Reads the accounts' favourites at start and on a pull (5b). */
    private val favouriteTriggers: org.tegro.yamp.data.favourites.FavouriteTriggers
) : ViewModel() {

    /** The Yandex accounts whose music is refused for want of Plus (D101): keys, `AccountId.value`. */
    val plusBlocked: StateFlow<Set<String>> = plusGate.blocked

    /** The accounts that must sign in again (D126), and each use of one that was asked for. */
    val signInLocked: StateFlow<Set<String>> = signInGate.locked
    val signInRefusals: SharedFlow<org.tegro.yamp.domain.account.AccountId> = signInGate.refusals
    fun accountName(account: org.tegro.yamp.domain.account.AccountId): String = signInGate.nameOf(account)

    /** A start was refused for want of Plus: the account's name, for the message bar. */
    val plusRefused: SharedFlow<String> = playbackController.plusRefused

    /** A fresh sign-in of an account without Plus: its name until the notice is dismissed. */
    val plusNotice: StateFlow<String?> = session.plusNotice
    fun dismissPlusNotice() = session.dismissPlusNotice()

    /** A Yandex account is signed in (the wave, the Library's Play / Shuffle of its likes). */
    val hasYandex: StateFlow<Boolean> = signedInAccounts.accounts.map { list -> list.any { it.id.provider == Provider.YANDEX } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, signedInAccounts.current().any { it.id.provider == Provider.YANDEX })

    /**
     * Any account of any provider is signed in: what decides between the app and the first-start chooser. Yandex
     * isn't required — with Jellyfin only the app runs on its queues ([hasYandex] stays Yandex's).
     */
    val hasAnyAccount: StateFlow<Boolean> = signedInAccounts.accounts.map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, signedInAccounts.current().isNotEmpty())

    // region Library

    /**
     * One Yandex account's liked tracks, as the Library root shows them when that account is the only section (the Recent grid, its
     * loading / empty / failed states): from the account's own list and sync state, never another account's. Held per account, so a
     * return to the tab shows the last answer at once.
     */
    fun likesView(account: org.tegro.yamp.domain.account.AccountId): StateFlow<AccountLikes> =
        likesViews.getOrPut(account) {
            accountLikes(libraryRepository, account)
                .flowOn(kotlinx.coroutines.Dispatchers.Default)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(LIKES_VIEW_KEEP_MS), AccountLikes())
        }

    private val likesViews = java.util.concurrent.ConcurrentHashMap<org.tegro.yamp.domain.account.AccountId, StateFlow<AccountLikes>>()

    // Library and charts live in the process-wide LibraryRepository (single-flight, incremental sync)
    /**
     * Every account's liked ids by key, for the accounts that have favourites: a library page and a History row show
     * their own account's hearts (5a-5).
     */
    val likedIdsByAccount: StateFlow<Map<String, Set<String>>> = likedIdsByAccount(signedInAccounts.accounts) { registry.provider(it)?.favorites }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** A like or unlike the service refused: the screen says why. */
    val likeRefusals: SharedFlow<org.tegro.yamp.domain.provider.ProviderError> get() = reactions.refusals
    val popularTracks: StateFlow<List<Track>> = libraryRepository.popularTracks.map { list -> list.map { it.toTrack() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, libraryRepository.popularTracks.value.map { it.toTrack() })

    init {
        // A likes sync that failed for want of a connection is retried by itself as soon as the network is back
        networkMonitor.isConnectedFlow
            .onEach { online ->
                if (online && libraryRepository.likesWaitForNetwork()) loadLikedTracks()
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

    val downloadedTrackIds: StateFlow<Set<String>> = downloadManager.downloadedTrackIds

    val steeringWheelOnLeft: StateFlow<Boolean> = settingsRepository.steeringWheelOnLeft
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.DEFAULT_STEERING_WHEEL_ON_LEFT)
    val linkState = playbackController.linkState

    /**
     * The «no network» banner: shown only when the playing or the next track of the queue is not available offline (or the server is
     * silent while the network is there), closed by the ✕ for this queue and this network episode. Memory only, off the main thread.
     */
    private val linkBannerModel = LinkBannerModel(
        viewModelScope, playbackController.linkProblem, playbackController.currentTrack, playbackController.activeQueue,
        networkMonitor.isConnectedFlow, { track -> offlineAvailability.isAvailable(track, playbackController.playingAccount) }, offlineAvailability.moved
    )
    val linkBanner: StateFlow<LinkBannerState> get() = linkBannerModel.state

    fun dismissLinkBanner() = linkBannerModel.dismiss()

    // endregion

    // region Playback state

    val currentSource: StateFlow<PlaylistSource> = playbackController.currentSource
    val currentPlaylist: StateFlow<List<Track>> = playbackController.currentPlaylist
    val currentTrack: StateFlow<Track?> = playbackController.currentTrack
    val currentTrackId: StateFlow<String?> = playbackController.currentTrack
        .map { it?.id }
        .stateIn(viewModelScope, SharingStarted.Eagerly, playbackController.currentTrack.value?.id)
    val isPlaying: StateFlow<Boolean> = playbackController.isPlaying
    val isBuffering: StateFlow<Boolean> = playbackController.isBuffering
    val progress: StateFlow<Long> = playbackController.progress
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
        // The controller outlives this ViewModel; give it every Yandex account's likes for "play liked" fallbacks.
        signedInAccounts.accounts.map { list -> list.map { it.id }.filter { it.provider == Provider.YANDEX } }.distinctUntilChanged()
            .flatMapLatest { ids ->
                ids.map { id -> libraryRepository.likedTracksFlow(id).map { list -> id to list.map { it.toTrack() } } }.merge()
            }
            .onEach { (account, list) -> playbackController.updateLibrary(account, list) }
            .launchIn(viewModelScope)

        viewModelScope.launch { session.refreshProfileIfIncomplete() }

        // Once per start: favourites set on a Jellyfin server (YAMP cannot set them) and likes from other devices
        // arrive for the accounts with auto-download on; nothing runs for the others
        downloadTriggers.onStart()
        favouriteTriggers.onStart()

        // Cached library instantly, then exactly one network sync per authorization
        viewModelScope.launch {
            session.loadCached()
            authRepository.allAccounts.map { it.isNotEmpty() }.distinctUntilChanged().collect { signedIn ->
                if (signedIn) session.syncAll()
            }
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

    /** The Library tab opened: every account's likes are read when some Yandex account holds none yet (a first start, a fresh sign-in). */
    fun loadLikedTracksIfMissing() {
        if (signedInAccounts.current().filter { it.id.provider == Provider.YANDEX }.any { libraryRepository.heldLikedIds(it.id).isNullOrEmpty() }) {
            loadLikedTracks()
        }
    }

    /**
     * The heart of a page, a row or a track menu, in that surface's [account]; a provider without favourites for tracks has
     * nothing to write and ignores it. What plays has [togglePlayingLike].
     */
    fun toggleLike(track: Track, account: org.tegro.yamp.domain.account.AccountId) = reactions.pressHeart(track, account)

    /** The playing entry's account, live: what the player, its ⋮ and Home act on and show the heart of. */
    val playingAccount: StateFlow<org.tegro.yamp.domain.account.AccountId?> = playbackController.playingAccountFlow

    /** The heart of what plays (the full player, its ⋮, Home): [account] is the one the screen shows it filled for. */
    fun togglePlayingLike(track: Track, account: org.tegro.yamp.domain.account.AccountId?) = reactions.pressHeart(track, account)

    /** Every track dislike from any place: the screen offers Undo for it. */
    val dislikes: kotlinx.coroutines.flow.SharedFlow<org.tegro.yamp.data.player.Dislike> get() = reactions.dislikes

    fun undoDislike(dislike: org.tegro.yamp.data.player.Dislike) = reactions.undoDislike(dislike)

    /**
     * Whether «Не нравится» is shown for [track] playing under [account] (the playing entry's): a Yandex track, or a track of a
     * signed-in Jellyfin / This device account (`TrackReactions.dislikeOffered`). In memory only.
     */
    fun dislikeOffered(track: Track, account: org.tegro.yamp.domain.account.AccountId?) = reactions.dislikeOffered(track, account)

    /**
     * "Не нравится" on what plays, under [account]: a Yandex track leaves the wave and the next one plays; a Jellyfin or This device
     * track leaves the queue (only the playing entry) and the next one plays; a station leaves the favourites.
     */
    fun dislikePlaying(track: Track, account: org.tegro.yamp.domain.account.AccountId?) = reactions.pressDislike(track, account)

    /** What plays now and what the server offered, for the quality details in the player. */
    fun qualityDetails() = playbackController.qualityDetails()

    /** Deletes the active user's downloads (except tracks other saved accounts liked) and reloads the lists. */
    fun clearMusicCache() = session.launch { clearMusicCache() }

    // endregion

    // region Playback: delegated to the process-wide PlaybackController

    fun playMyVibe() = playbackController.playMyVibe()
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

    /**
     * A cover of the Library's Recent grid (the only section's, so its account's): a tap on that song of its liked list
     * [playlist] (D125).
     */
    fun playLikedFrom(account: org.tegro.yamp.domain.account.AccountId, trackId: String, playlist: List<Track>) {
        val tapped = playlist.firstOrNull { it.id == trackId } ?: return
        playbackController.requestStart(StartRequest.song(account, playlist, tapped, PlaylistSource.LIBRARY))
    }

    fun playHits(shuffle: Boolean = true) {
        playRequests.userStarted()
        playbackController.playHits(libraryRepository.weeklyHits.value.map { it.toTrack() }, shuffle)
    }

    /**
     * A row of the queue now playing (the player's list and shelf): the cursor moves to it.
     *
     * @param byUser the user chose this track; false when the app moves on by itself.
     */
    fun playTrack(trackId: String, source: PlaylistSource? = null, byUser: Boolean = true) {
        if (byUser) playRequests.userStarted()
        playbackController.playQueued(trackId, source)
    }

    // region Ask before playing (docs/ask-before-playing.md)

    /** The open question, drawn by [MainScreen] as a sheet. */
    val startQuestion: StateFlow<StartQuestion?> = playbackController.startQuestion

    fun chooseStartAccount(account: org.tegro.yamp.domain.account.AccountId) = playbackController.chooseStartAccount(account)

    fun chooseStart(account: org.tegro.yamp.domain.account.AccountId, choice: StartChoice) = playbackController.chooseStart(account, choice)

    fun cancelStart() = playbackController.cancelStart()

    /** A tap on a search result: that song, of the account that found it, among that account's results. */
    fun playResult(trackId: String, playlist: List<Track>, account: org.tegro.yamp.domain.account.AccountId) {
        val tapped = playlist.firstOrNull { it.id == trackId } ?: return
        playbackController.requestStart(StartRequest.song(account, playlist, tapped, PlaylistSource.SEARCH))
    }

    /** Play / Shuffle of the search's songs: one list per account that found some. */
    fun playResults(lists: List<StartList>, shuffle: Boolean) =
        playbackController.requestStart(StartRequest.list(lists, shuffle, PlaylistSource.SEARCH, name = null))

    /** A tap on a chart's card: that song. */
    fun playChartSong(trackId: String, chart: List<Track>) {
        val tapped = chart.firstOrNull { it.id == trackId } ?: return
        playbackController.requestChartStart(chart, tapped, shuffle = false, name = null)
    }

    /** A chart's Play / Shuffle; [name] is the chart's title, a new queue takes it. */
    fun playChart(chart: List<Track>, shuffle: Boolean, name: String) =
        playbackController.requestChartStart(chart, song = null, shuffle = shuffle, name = name)

    // endregion

    // region My Wave: tuning and a wave by a track

    val waveTuning: StateFlow<WaveTuning> = playbackController.waveTuning
    val waveSeed: StateFlow<Track?> = playbackController.waveSeed
    val trackWaveStarted: Flow<Track> = playbackController.trackWaveStarted

    fun setWaveTuning(tuning: WaveTuning) = playbackController.setWaveTuning(tuning)
    fun startTrackWave(track: Track) {
        playRequests.userStarted()
        playbackController.startTrackWave(track)
    }
    /** The active queue is My Wave: the wave controls are wave-internal there and "Start radio" elsewhere (D54). */
    val waveActive: StateFlow<Boolean> = activeQueue
        .map { it?.queue?.kind == org.tegro.yamp.domain.queue.QueueKind.WAVE }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** D54, the one place the choice is made: a wave by [track] on My Wave, the radio picker on any other queue. */
    fun waveOrRadio(track: Track, openRadioPicker: () -> Unit) {
        if (waveActive.value) startTrackWave(track) else openRadioPicker()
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
            // A locked account's wave is not picked for the user (D126); with nothing else, its refusal is said
            val asked = playbackController.userIntentEpoch
            val usable = StartMusicPlan.usable(signInGate, signedInAccounts::current)
            // The listener did something during the wait
            if (asked != playbackController.userIntentEpoch || playbackController.isPlaying.value) return@launch
            when (val action = StartMusicPlan.action(mode, usable)) {
                StartMusicPlan.Action.Resume -> playbackController.play()
                is StartMusicPlan.Action.PlayWave -> playbackController.playMyVibe(action.account)
                StartMusicPlan.Action.Nothing -> Unit
            }
        }
    }

    // endregion

    fun playNext() = playbackController.playNext()

    /** The banner's «Слушать скачанное». */
    fun playOfflineMix() = playbackController.playOfflineMix()

    /** The banner's «Повторить»: another try at the current track, the check of the link included. */
    fun retryPlay() = playbackController.play()

    fun playPrev() = playbackController.playPrev()

    /** A swipe right on the cover: always the previous track (no restart after three seconds). */
    fun playPreviousTrack() = playbackController.playPreviousTrack()

    fun togglePlayPause() = playbackController.togglePlayPause()

    fun seekTo(positionMs: Long) = playbackController.seekTo(positionMs)

    fun removeFromQueue(trackId: String) = playbackController.removeFromQueue(trackId)
    fun removeEntry(entryId: Long) = playbackController.removeEntry(entryId)
    fun moveInQueue(trackId: String, targetId: String) = playbackController.moveInQueue(trackId, targetId)

    fun enqueueNext(track: Track, account: org.tegro.yamp.domain.account.AccountId) = playbackController.enqueueNext(track, account)

    /** "Add to end of queue" for a track of [account]'s page or menu: with no queue its own one is made (D84). */
    fun addToEnd(tracks: List<Track>, account: org.tegro.yamp.domain.account.AccountId) {
        playbackController.addToEnd(tracks, account)
    }

    /** Whether the active queue can take all of [account]'s [tracks] (D124): a list header's "Add to end" shows only then. */
    fun fitsActiveQueue(tracks: List<Track>, account: org.tegro.yamp.domain.account.AccountId): Boolean =
        queueTakes(activeQueue.value, tracks, account)

    /**
     * History's row: the track plays now, right after the cursor; the queue goes on after it and none is replaced (D35).
     * [account] is the row's: where a track the active queue cannot take goes (D84).
     */
    fun playNowKeepQueue(track: Track, account: org.tegro.yamp.domain.account.AccountId) {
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

/** One Yandex account's liked list with its sync state: what the Library root's only section draws. [syncing] is true until the first answer. */
data class AccountLikes(
    val tracks: List<Track> = emptyList(),
    val syncing: Boolean = true,
    val failed: Boolean = false
)

private const val LIKES_VIEW_KEEP_MS = 5_000L

/** [account]'s own liked list with its own sync state, live: nothing of any other account's. */
internal fun accountLikes(library: LibraryRepository, account: org.tegro.yamp.domain.account.AccountId): Flow<AccountLikes> = combine(
    library.likedTracksFlow(account).map { list -> list.map { it.toTrack() } },
    library.isSyncingLikes(account),
    library.likesSyncFailed(account)
) { tracks, syncing, failed -> AccountLikes(tracks, syncing, failed) }

/** Whether the user may add all of [source]'s [tracks] to [active] (D124); to anything while there is no queue. Pure; unit-tested. */
internal fun queueTakes(
    active: org.tegro.yamp.data.queue.ActiveQueue?,
    tracks: List<Track>,
    source: org.tegro.yamp.domain.account.AccountId
): Boolean = active == null || tracks.all { org.tegro.yamp.data.player.queueAcceptsEdit(it.ref, source, active.queue) }

/** The liked ids of every account of [accounts] that has favourites, by account key. */
internal fun likedIdsByAccount(
    accounts: Flow<List<org.tegro.yamp.domain.account.ProviderAccount>>,
    favoritesOf: (org.tegro.yamp.domain.account.AccountId) -> org.tegro.yamp.domain.provider.Favorites?
): Flow<Map<String, Set<String>>> = org.tegro.yamp.data.favourites.likedIdsOfAccounts(accounts, favoritesOf)

/**
 * The hearts of [account]'s rows: its own liked ids — none until they are read, never another account's, whatever its
 * provider (5b). Pure; unit-tested.
 */
internal fun likedIdsIn(account: org.tegro.yamp.domain.account.AccountId, byAccount: Map<String, Set<String>>): Set<String> =
    byAccount[account.value].orEmpty()

/** Whether the playing [track]'s heart is filled: in the likes of the account a press writes to, [account]. Pure; unit-tested. */
internal fun playingLiked(track: Track?, account: org.tegro.yamp.domain.account.AccountId?, byAccount: Map<String, Set<String>>): Boolean =
    track != null && account != null && track.ref.id in byAccount[account.value].orEmpty()

/**
 * The hearts of the player's queue rows (Phase 11-a A) from what the host has: the queue's account when it is signed in
 * ([signedIn], the account keys), else the playing entry's ([playingAccount]), so the list is never left without an account
 * only because the queue's was removed; with neither, no row has a heart. [liked] reads one account's liked
 * ids (a state read, see [QueueHearts]); [onToggle] is `MainViewModel.toggleLike`. Pure; unit-tested.
 */
internal fun queueHeartsOf(
    queueAccount: String?,
    signedIn: Collection<String>,
    playingAccount: org.tegro.yamp.domain.account.AccountId?,
    liked: (org.tegro.yamp.domain.account.AccountId) -> Set<String>,
    onToggle: (Track, org.tegro.yamp.domain.account.AccountId) -> Unit
): org.tegro.yamp.presentation.player.QueueHearts = org.tegro.yamp.presentation.player.QueueHearts(
    account = queueAccount?.takeIf { it in signedIn }?.let { org.tegro.yamp.domain.account.AccountId(it) } ?: playingAccount,
    liked = liked,
    onToggle = onToggle
)
