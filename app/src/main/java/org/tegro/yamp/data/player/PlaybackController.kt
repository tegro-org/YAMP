package org.tegro.yamp.data.player

import org.tegro.yamp.data.provider.yandex.queue.RotorFeedbackBody
import org.tegro.yamp.data.provider.yandex.queue.RotorFeedbackLine
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.data.provider.yandex.toYandexTracks
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.account.SignOutPlan
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.WaveTuning
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import org.tegro.yamp.utils.CoverSize
import org.tegro.yamp.utils.prefetchCovers
import org.tegro.yamp.utils.toCoverUrl
import org.tegro.yamp.R
import androidx.core.net.toUri
import android.content.Context
import android.media.AudioManager
import android.util.Log
import android.widget.Toast
import org.tegro.yamp.data.cache.CacheDao
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.cache.ValueEntity
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackUrlResolver
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.data.provider.yandex.queue.LegacySessionImport
import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.data.queue.RemovedEntry
import org.tegro.yamp.data.provider.yandex.queue.RotorStationSource
import org.tegro.yamp.data.provider.yandex.queue.RotorStations
import org.tegro.yamp.data.provider.radio.FmRadio
import org.tegro.yamp.domain.model.RadioStation
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueuePolicy
import org.tegro.yamp.domain.queue.QueuePolicy.Advance
import org.tegro.yamp.domain.queue.QueueSummary
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.RadioSeed
import org.tegro.yamp.domain.provider.MidTrackAction
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.queue.RadioTarget
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.fitsQueueOf
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.domain.repository.PlaybackFailure
import org.tegro.yamp.domain.repository.PlayerRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import retrofit2.HttpException
import java.io.IOException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.tegro.yamp.domain.player.NextTrack
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.plus
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import org.tegro.yamp.data.provider.yandex.wave.WaveQueue
import org.tegro.yamp.data.provider.yandex.wave.RecentlyPlayed

/** The entry reactions are bound to: its [key] (queue, entry and ref; a station's ref), its track and whose it is. */
data class ReactionTarget(val key: String, val track: Track, val account: AccountId?)

/**
 * Makes every playback decision (next/previous, My Wave refill, error recovery) over the queues that
 * [QueueManager] owns: the controller reads the active queue and asks the manager for changes, it never holds
 * a queue of its own (docs/phase-1-queues.md §4). It is a process-wide singleton, so notification, headset and
 * track-end events keep working after the Activity and its ViewModel are destroyed (e.g. the task is swiped away).
 */
@Singleton
class PlaybackController @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val clients: YandexClients,
    private val authRepository: AuthRepository,
    private val playerRepository: PlayerRepository,
    private val downloadManager: TrackDownloadManager,
    private val preloadManager: TrackUrlResolver,
    private val cacheManager: PlaylistCacheManager,
    private val fmRadio: FmRadio,
    private val queueManager: QueueManager,
    private val legacyImport: LegacySessionImport,
    private val cacheDao: CacheDao,
    private val settingsRepository: org.tegro.yamp.domain.repository.SettingsRepository,
    private val networkMonitor: org.tegro.yamp.data.network.NetworkMonitor,
    /** The Playback cache's track index (docs/playback-cache.md): what is on the device, from memory. */
    private val playbackCache: PlaybackCacheView,
    private val journal: PlaybackJournal,
    private val diagnosticLog: org.tegro.yamp.data.diagnostics.DiagnosticLog,
    private val history: org.tegro.yamp.data.history.ListeningHistory,
    private val accountContext: AccountContext,
    /** Every provider's accounts in the user's order (D90): the last fallback of a sign-out. */
    private val signedInAccounts: org.tegro.yamp.data.account.SignedInAccounts,
    /** Told of a start the user chose, so the player may open (D125: only after the choice). */
    private val playRequests: PlayRequests,
    /** Streams are resolved here, never in the engine (D74): it plays what it is handed. */
    private val streams: org.tegro.yamp.data.provider.StreamResolvers,
    /** The next track's whole file is fetched to disk ahead of time (D86). */
    private val nextFetch: NextTrackFetch,
    /** MonJaro Audio Router: while it routes to USB, transitions are hard cuts (it rewrites player volume). */
    private val audioRouter: AudioRouterWatch = AudioRouterWatch.None,
    /** Local files (docs/phase-4d-local-files.md §4): whether a track's volume is mounted, and when that changes. */
    private val localPlayback: LocalPlayback = LocalPlayback.None,
    /** Which Yandex accounts have no Plus (D101): nothing of theirs starts, and what plays pauses. */
    private val plusGate: org.tegro.yamp.data.account.PlusGate = org.tegro.yamp.data.account.PlusGate.None,
    /** Where the keeper saves the queue ahead of the next track (docs/playback-cache.md, "Prefetch"). */
    private val aheadCache: AheadCache = AheadCache.None,
    /** What each account has downloaded: its offline mix holds its own cache and downloads (docs/downloads.md, "The offline mix"). */
    private val offlineDownloads: org.tegro.yamp.data.download.OfflineDownloads = org.tegro.yamp.data.download.OfflineDownloads.None,
    /** Which accounts must sign in again (D126): nothing of theirs plays, downloads and cache included. */
    private val signInGate: org.tegro.yamp.data.account.SignInGate = org.tegro.yamp.data.account.SignInGate.None
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled playback coroutine error", e)
        }
    )

    /**
     * The queue operations run one after another, in call order, so each one reads the active queue as the
     * one before left it (two quick presses on "next" move on twice). The manager's calls suspend; a user
     * action is one operation.
     */
    private var lastQueueOp: Job? = null

    /** An FM station on air (D41): a fake track beside the active queue, which stays as it is meanwhile. */
    private val liveStation = MutableStateFlow<Track?>(null)

    /** The active queue as the manager holds it right now; the operations read this, never the derived flows. */
    private val active: ActiveQueue? get() = queueManager.active.value

    /** Every queue for the switcher, and the active one with its entries. */
    val queues: StateFlow<List<QueueSummary>> = queueManager.queues
    val activeQueue: StateFlow<ActiveQueue?> = queueManager.active

    /**
     * The active queue's tracks, its cursor track (or the station on air) and where the track comes from, as the
     * callers have always read them. Mirrored from the manager's state the moment it changes (on the writing
     * thread, undispatched), so nothing that runs after a queue operation reads a value the mirror has not reached.
     */
    private val _currentPlaylist = MutableStateFlow<List<Track>>(emptyList())
    /** The active queue's tracks: the screens, Android Auto, the session and the tests read it. */
    val currentPlaylist: StateFlow<List<Track>> = _currentPlaylist.asStateFlow()

    private val _currentTrack = MutableStateFlow<Track?>(null)
    /** The cursor track (or the station on air); see [currentPlaylist]. */
    val currentTrack: StateFlow<Track?> = _currentTrack.asStateFlow()

    private val _currentSource = MutableStateFlow(PlaylistSource.NONE)
    val currentSource: StateFlow<PlaylistSource> = _currentSource.asStateFlow()

    private val _playingAccount = MutableStateFlow<AccountId?>(null)

    /**
     * [playingAccount], live: what the hearts of the player, the notification, the car and the widgets follow. It changes
     * on its own too — two users on one server queue the same track. Read only; set before [currentTrack].
     */
    val playingAccountFlow: StateFlow<AccountId?> = _playingAccount.asStateFlow()

    private val _reactionTarget = MutableStateFlow<ReactionTarget?>(null)

    /**
     * The entry a widget's, the notification's, the lock screen's and the car's heart and «Не нравится» are bound to (R2-7):
     * the one [currentTrack] shows, with its account. One value, so a press can never pair one entry's button with another.
     */
    val reactionTarget: StateFlow<ReactionTarget?> = _reactionTarget.asStateFlow()

    private val _startQuestion = MutableStateFlow<StartQuestion?>(null)

    /** The open "ask before playing" question (D125): the sheet's content, null when none. It survives a rotation. */
    val startQuestion: StateFlow<StartQuestion?> = _startQuestion.asStateFlow()

    /** What the current queue was when [startQuestion] was asked: it closes by itself when this changes. */
    private var askedOn: CurrentStamp? = null

    private data class CurrentStamp(val queueId: Long?, val entries: List<Long>?)

    /** Counts what the user asked to start: a later one, or a pause, wins over a [requestStart] still being planned. */
    private var askCounter = 0L

    init {
        queueManager.active.onEach { dismissStaleQuestion() }.launchIn(scope + Dispatchers.Unconfined)
        queueManager.active.onEach { refreshDerivedState() }.launchIn(scope + Dispatchers.Unconfined)
        // The cache is told which tracks it must not give up whenever the cursor or the queue changes (never I/O: a memory swap)
        queueManager.active.onEach { pushUpcoming(it) }.launchIn(scope)
        liveStation.onEach { refreshDerivedState() }.launchIn(scope + Dispatchers.Unconfined)
        localPlayback.changes.onEach { onVolumesChanged() }.launchIn(scope)
    }

    /** Playback was requested but the stream URL is still being resolved. */
    private val _isStarting = MutableStateFlow(false)
    val isStarting: StateFlow<Boolean> = _isStarting.asStateFlow()

    private val sleep = SleepTimer(
        scope = scope,
        fadeOutAndPause = { playerRepository.fadeOutAndPause(it) },
        onFinished = { persistSession() }
    )
    val sleepTimer: StateFlow<SleepTimerState?> get() = sleep.state

    /** Real stream quality of the current track ("MP3 · 320 кбит/с"), null for radio or while unknown. */
    private val _streamQuality = MutableStateFlow<String?>(null)
    val streamQuality: StateFlow<String?> = _streamQuality.asStateFlow()

    /** Position of a restored (not yet loaded) session, shown until the player takes over. */
    private val restoredPositionMs = MutableStateFlow(0L)

    /** Play/Pause icon state: true while playing, buffering, or resolving the next stream. */
    val isPlaying: StateFlow<Boolean> = combine(playerRepository.isPlaying, _isStarting) { playing, starting ->
        playing || starting
    }.stateIn(scope, SharingStarted.Eagerly, false)

    val isBuffering: StateFlow<Boolean> = combine(playerRepository.isBuffering, _isStarting, playerRepository.soundingTrackId) { buffering, starting, sounding ->
        // A start that waits behind a track still sounding (the crossfade's hold) is not "loading" on screen
        buffering || (starting && sounding == null)
    }.stateIn(scope, SharingStarted.Eagerly, false)

    /** The track whose whole file is on disk (a copy, or the stream cache had all of it): its bar is full. */
    private val onDiskTrackId = MutableStateFlow<String?>(null)

    /** The last next track whose whole file went to disk: when it starts, its bar is full from the first second. */
    @Volatile private var lastOnDiskId: String? = null

    /**
     * How far the current track is loaded, for the lighter part of the progress bars (D81). [Long.MAX_VALUE]
     * when its whole file is on disk (the bars clamp it to the duration).
     */
    val bufferedProgress: StateFlow<Long> =
        combine(playerRepository.bufferedProgress, onDiskTrackId, playerRepository.currentTrackId) { buffered, onDisk, current ->
            if (onDisk != null && onDisk == current) Long.MAX_VALUE else buffered
        }.stateIn(scope, SharingStarted.Eagerly, 0L)

    /**
     * Seeking waits for the playing track's disk copy (a converted stream, D79): null when it seeks, else the share
     * of the copy on disk (0..1). The seek bars draw it, a seek meanwhile is refused with a message.
     */
    val seekLock: StateFlow<Float?> get() = playerRepository.seekLock

    /** The playing track seeks only by a reopen, its whole download in (D91): the session offers seeking anyway. */
    val seekByReopen: StateFlow<Boolean> get() = playerRepository.seekByReopen

    /** When a refused seek last showed its message: one per attempt, never a queue of them. */
    private var seekRefusedAt = 0L

    val progress: StateFlow<Long> = combine(
        playerRepository.progress,
        playerRepository.currentTrackId,
        restoredPositionMs,
        playerRepository.holdsClaimedSilence
    ) { position, loadedId, restored, claimed ->
        // A claimed clip is not the track: its position is the restored one, as in a process that has nothing loaded
        if (loadedId == null || claimed) restored else position
    }.stateIn(scope, SharingStarted.Eagerly, 0L)

    private val recentPlayedTrackIds = RecentlyPlayed(RECENT_LIMIT)

    // Declared before the wave and the init blocks below: both may read them at once
    private val skipExplicit = settingsRepository.skipExplicit.stateIn(scope, SharingStarted.Eagerly, false)

    private val _waveSeed = MutableStateFlow<Track?>(null)
    /** The track a "wave by track" was started from; null while My Wave (or anything else) plays. */
    val waveSeed: StateFlow<Track?> = _waveSeed.asStateFlow()

    private fun setWaveSeed(seed: Track?) {
        _waveSeed.value = seed
    }

    private val _waveTuning = MutableStateFlow(WaveTuning())
    /** The current station's character, mood and language. */
    val waveTuning: StateFlow<WaveTuning> = _waveTuning.asStateFlow()

    private val _trackWaveStarted = kotlinx.coroutines.flow.MutableSharedFlow<Track>(extraBufferCapacity = 1)
    /** A wave by a track has just started: the screen offers to undo it. */
    val trackWaveStarted: kotlinx.coroutines.flow.Flow<Track> = _trackWaveStarted

    /** Where the music was when a wave by a track started: the queue, its cursor entry and the position. */
    private data class BeforeTrackWave(
        val queueId: Long?,
        val entryId: Long?,
        val positionMs: Long,
        val seed: Track?
    )

    private var beforeTrackWave: BeforeTrackWave? = null

    init {
        // Volume normalization: the gains of the queued tracks and of the station on air, applied as each one plays
        var previousGains = emptyMap<String, Float>()
        combine(currentPlaylist, liveStation, settingsRepository.normalizeVolume) { queue, live, on ->
            if (!on) emptyMap() else (queue + listOfNotNull(live))
                .mapNotNull { track -> track.loudness?.integratedLufs?.let { track.idString to Loudness.gainFor(it) } }
                .toMap()
        }.distinctUntilChanged().onEach { gains ->
            // The previous queue's gains stay one more turn: the track fading out over a crossfade into another
            // queue (the wave into the radio) lost its gain and grew louder for the fade (1.14.11 feedback)
            playerRepository.setTrackGains(if (gains.isEmpty()) gains else previousGains + gains)
            previousGains = gains
        }.launchIn(scope)
    }

    /**
     * "Моя волна": the rotor fetching, its de-dup and the preview the wave page shows. What it fetches joins
     * the account's WAVE queue, which is the wave the user plays; the wave's own list stays for the preview.
     */
    private val wave = WaveQueue(
        owner = { waveOwner },
        apiOf = { clients.api(it) },
        cacheManager = cacheManager,
        preloadManager = preloadManager,
        scope = scope,
        recent = recentPlayedTrackIds,
        isOffline = ::isOffline,
        keep = { !(skipExplicit.value && it.isExplicit) },
        onGathered = { offered, heard ->
            if (offered > 0) journal.record(PlaybackJournal.Kind.WAVE, detail = "offered $offered, heard $heard")
        },
        // Appended to the wave queue as it is now: tracks the user removed or moved stay that way
        onFresh = { fresh -> queueOp { waveQueueId()?.let { queueManager.appendFetched(it, fresh.map { t -> t.toTrack() }) } } }
    )

    /**
     * What the wave's station hears, sent one after another in the order it happened ("started" before
     * "finished"): one IO consumer, so a start of the station never overtakes its first track. Each goes with the
     * account it was heard under, whatever account the user is in by the time it is sent.
     */
    private val rotorFeedback = Channel<Pair<AccountId?, RotorFeedbackBody>>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((account, item) in rotorFeedback) deliverFeedback(account, item)
        }
    }

    /**
     * The active radio's source (docs/phase-2-radio.md §4): made for the active RADIO queue when first needed,
     * dropped on a re-seed; a batch that lands after a switch or re-seed is discarded.
     */
    private var radio: RotorStationSource? = null
    private var radioQueueId: Long? = null
    private var radioFetch: Deferred<Boolean>? = null
    private val radioFetching = MutableStateFlow(false)

    val isFetchingMoreQueue: StateFlow<Boolean> = combine(wave.isFetching, radioFetching) { w, r -> w || r }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** What the wave will play when it is started; shown on the wave page while the wave is not playing. */
    val wavePreview: StateFlow<List<Track>> = wave.preview.map { list -> list.map { it.toTrack() } }
        .stateIn(scope, SharingStarted.Eagerly, wave.preview.value.map { it.toTrack() })
    /** Every Yandex account's liked tracks, kept current by the Library's view model; "play all liked" plays the account named. */
    @Volatile
    private var libraryTracksByAccount: Map<String, List<Track>> = emptyMap()

    private val link = LinkTracker(android.os.SystemClock::elapsedRealtime)
    /** The track that has been heard: only its waits count, not the wait before a track first sounds. */
    private val heardTrack = HeardTrack()
    /** Tracks that got no link lately: the track's trouble or the link's (R7). */
    private val unresolved = UnresolvedTracks(android.os.SystemClock::elapsedRealtime)
    private val _linkState = MutableStateFlow(LinkState.GOOD)
    private val _networkPresent = MutableStateFlow(true)
    /** The provider of the last track: an account switch resets the reachability the previous provider gave. */
    private var linkProvider: String? = null

    /** Why the music cannot go on, for the banner (`null` when it can): network absent, or the server unreachable. */
    val linkProblem: StateFlow<LinkProblem?> = kotlinx.coroutines.flow.combine(
        _linkState, _networkPresent, currentTrack
    ) { state, network, track ->
        when {
            state != LinkState.NONE || track == null -> null
            // A local track needs no network: nothing to warn about
            track.ref.service == org.tegro.yamp.domain.account.Provider.LOCAL -> null
            else -> LinkProblem(network = network)
        }
    }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)
    /** How the music gets through right now: the "Слабая связь" and "Нет связи" labels. */
    val linkState: StateFlow<LinkState> = _linkState.asStateFlow()

    /** The track now coming from a stream: only its sound proves the link is good again. */
    private var streamingTrackId: String? = null
    /** The server that stream comes from: the service may answer while that one does not. */
    private var streamingHost: String? = null
    /** A stream host found not answering while the service did; null while streams get through. */
    @Volatile
    private var blockedStreamHost: String? = null
    private var playingCopyId: String? = null
    /** The cache entry that plays [playingCopyId]'s copy: what goes if it does not play. */
    private var playingCopyKey: String? = null
    /** The cache key the playing track's stream reads; null for a file, or while not known (the warm standby's). */
    private var playingStreamKey: String? = null
    /** The key the standby's stream of a track reads (null: a file): what [playingStreamKey] becomes when it takes over. */
    private var standbyStreamKey: Pair<String, String?>? = null
    /** Nothing on the device to play: the music continues by itself once the connection is back. */
    private var waitingForConnection = false
    /** What the music left for a mix of what is on the device, to go back to once the connection is good. */
    private var returnPoint: ReturnPoint? = null

    /** When the music may go back to the streams: a return is a trial with a growing wait after each failure. */
    private val streamReturn = StreamReturn { android.os.SystemClock.elapsedRealtime() }
    private var returnTrial: Job? = null
    private var returnTrialTarget: String? = null

    /** The queue and entry the music left; [wave] when it was My Wave that was asked for. */
    private class ReturnPoint(val queueId: Long?, val leftEntryId: Long?, val wave: Boolean)

    /**
     * Fills the Playback cache with the queue ahead, for every provider, while the music plays: one track at a time, the
     * stream the player would open on this network (docs/playback-cache.md, "Prefetch"). It runs only while the playing
     * track has sound in hand: the two downloads must not compete. All of its cache work is on IO.
     */
    private val cacheKeeper = CacheKeeper(
        scope = scope,
        cache = aheadCache,
        limitBytes = settingsRepository.streamCacheMb.map(StreamCache::bytesOf),
        mayFill = combine(
            playerRepository.isPlaying,
            _linkState,
            currentTrack,
            queueManager.active
        ) { playing, state, track, _ ->
            playing && state == LinkState.GOOD && track != null && !track.isRadio &&
                track.ref.service != org.tegro.yamp.domain.account.Provider.LOCAL &&
                playbackAccount != null && !plusGate.blocks(gateAccount()) && !signInGate.locks(gateAccount())
        },
        resolve = { track -> streams.forAccount(accountOf(track)).resolve(track.ref).getOrNull() },
        streamNeedsTheLine = {
            isBuffering.value || playerRepository.inTransition || progress.value < TRACK_SETTLE_MS ||
                playerRepository.bufferedAheadMs < RESERVE_HEADROOM_MS
        },
        upcoming = ::upcomingTracks,
        moreTracks = {
            // The wave goes on after the queue; only a Yandex queue has one
            if (active?.cursorTrack?.ref?.service == org.tegro.yamp.domain.account.Provider.YANDEX) wave.tracks.value.map { it.toTrack() } else emptyList()
        },
        accountOf = { accountOf(it)?.value },
        isHeld = ::heldInCache,
        isDownloaded = downloadManager::isKnownDownloaded,
        isPlayingOrNext = ::isPlayingOrNext,
        fetchMore = { wave.fetchMoreAwait() },
        beforeSave = { noteInCache(it) },
        report = { track, detail -> journal.record(PlaybackJournal.Kind.CACHE, track.title, detail) },
        onStored = { prefetchCovers(context, listOf(it), listOf(CoverSize.Small, CoverSize.Medium, CoverSize.Large), accountOf(it)) }
    )

    /**
     * A complete copy of [track] as good as the one the player would open is in the cache (from memory): the keeper then
     * leaves it. The wanted quality is known only for a link resolved lately; otherwise any copy counts, and a worse one
     * is upgraded when the player resolves the track.
     */
    private fun heldInCache(track: Track): Boolean {
        val account = accountOf(track)
        val wanted = streams.forAccount(account).cached(track.ref)?.takeIf { !it.localFile }?.cacheKey?.let(CacheQuality::parse)?.quality
        return playbackCache.bestComplete(account?.value, track.idString, wanted, soundCompatible(account)) != null
    }

    /** The track playing now or the one that plays next: the next-track cacher's, never the keeper's. */
    private fun isPlayingOrNext(trackId: String): Boolean {
        val queue = active ?: return false
        if (queue.cursorTrack?.idString == trackId) return true
        val next = nextAdvance(queue, manual = false) as? Advance.To ?: return false
        return queue.tracks.getOrNull(next.index)?.idString == trackId
    }

    /** The track History has open as sounding, and since when (elapsed time), for its played time. */
    private var heard: String? = null
    private var heardSince = 0L

    /** A pause the device slept through: Play opens the track afresh instead of the stale one. */
    private val afterRest = AfterRest()

    /**
     * The output got stuck once in this run (media3: no sound taken for 10 s, ERROR_CODE_TIMEOUT): from now on the
     * next track is not prepared beside the playing one. With a Bluetooth headset and the screen off the output
     * stood at the end of every track, while the next one was readied beside it; such a device keeps doing it, so
     * for the rest of the run the next track starts the usual way when the playing one ends.
     */
    @Volatile
    private var earlyStandbyOff = false

    /** Accounts a sign-out is taking down: gone for every start from [leaveAccount] until [accountLeft]. */
    private val leavingAccounts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private var currentPlayJob: Job? = null
    private var bufferingWatchdog: Job? = null
    private var stallWatchdog: Job? = null
    private var stallLastedJob: Job? = null
    /** Incremented on every explicit start/stop so stale async callbacks can tell they were superseded. */
    private var startRequestId = 0L
    private var retriedTrackId: String? = null
    private var consecutiveFailedTracks = 0
    /** Completes once the saved session (if any) has been loaded from the queue store. */
    private val sessionRestored = kotlinx.coroutines.CompletableDeferred<Unit>()

    /**
     * The active queue's signed-in Yandex account. A queue of no account (an old one) is of the last used Yandex account
     * ([AccountContext.lastUsedYandex], §3.3). Null: no queue, or the queue is another service's or of a signed-out account.
     */
    private fun yandexQueueAccount(): AccountId? {
        val queue = active?.queue ?: return null
        val key = queue.account ?: return accountContext.lastUsedYandex()
        return accountContext.signedIn(key)
    }

    /**
     * The Yandex account whose My Wave, tuning and recently played the controller holds — one instance of each, not one per
     * account. Set when the state is taken over ([takeWaveOwner]): by a Yandex queue becoming active, a wave start, the
     * cold start and a sign-out; null until then (no Yandex account). Never "the context".
     */
    @Volatile
    private var waveOwner: AccountId? = null

    /** Whether the wave state in memory (recently played, saved wave) was read for [waveOwner]. Queue operations only. */
    private var waveStateLoaded = false

    /**
     * The account the playing track's link is resolved under (docs/phase-2a-accounts.md §4): the playing queue's
     * — the active one — while its account is signed in. With no queue, none.
     */
    private val playbackAccount: AccountId?
        get() = mixAccountOf(active?.cursorTrack) ?: jellyfinQueueAccount() ?: yandexQueueAccount()

    /**
     * The account [track] plays under: the queue's, except an entry of an offline mix that the mix's own account cannot hold
     * ([mixAccountOf]).
     */
    private fun accountOf(track: Track): AccountId? = mixAccountOf(track) ?: playbackAccount

    /**
     * In the offline mix only: a mix holds its own account's tracks (D84), which play under it — also for a Jellyfin user whose
     * server has other users: null there, the queue's account decides. What the queue's account cannot hold (an older mix queue that many accounts shared:
     * another service's track) keeps the guess it always had: a Jellyfin track's server account, a Yandex track's last used
     * Yandex account unless only another Yandex account has it cached. Null elsewhere. Memory only.
     */
    private fun mixAccountOf(track: Track?): AccountId? {
        val queue = active?.queue
        if (track == null || queue?.origin != OFFLINE_MIX_ORIGIN) return null
        val owner = queue.account?.let(::AccountId)?.takeIf { !isYandex(it) && accountContext.signedInAnyProvider(it.value) }
        if (owner != null && fits(track, owner.value)) return null
        accountContext.accountOf(track.ref)?.let { return it }
        val own = accountContext.lastUsedYandex()
        val id = track.idString
        if (own != null && playbackCache.hasPlayable(own.value, id)) return own
        return yandexAccounts().firstOrNull { playbackCache.hasPlayable(it.value, id) } ?: own
    }

    private fun yandexAccounts(): List<AccountId> = authRepository.getAllAccounts().map { it.accountId() }

    /** A copy plays only in sound the device can decode: a lossless one is silent in compatible sound (D-I, "Playable"). */
    private fun soundCompatible(account: AccountId?): Boolean = preloadManager.isCompatibleSound(account)

    /**
     * The playing entry's account (Phase 11 §5.1): what the player-side surfaces act on, and the Jellyfin play reports
     * (step 26). Null when there is none. [playingAccountFlow] is its live form.
     */
    val playingAccount: AccountId? get() = playbackAccount

    /**
     * The active queue's account when it is a signed-in account of another service — Jellyfin (step 23) or "This
     * device" (D92): its tracks resolve through its own provider, never through a Yandex account (D84). A Yandex
     * queue's is [yandexQueueAccount].
     */
    private fun jellyfinQueueAccount(): AccountId? = active?.queue?.account
        ?.let(::AccountId)
        ?.takeIf { !isYandex(it) && accountContext.signedInAnyProvider(it.value) }

    /** Whether [track] may go into the queue of [account] — a queue holds its own account's tracks (D84). */
    private fun fits(track: Track, account: String?): Boolean = track.ref.fitsQueueOf(account?.let(::AccountId))

    /** [tracks] of [source] the user may add to the active queue (D124); all of them while there is no queue. */
    private fun fittingActive(tracks: List<Track>, source: AccountId): List<Track> =
        active?.queue?.let { queue -> tracks.filter { queueAcceptsEdit(it.ref, source, queue) } } ?: tracks

    /** Whether [account] is a Yandex account (or none, a start of Yandex music): the service-only helpers apply to it. */
    private fun isYandex(account: AccountId?): Boolean = account?.provider.let { it == null || it == org.tegro.yamp.domain.account.Provider.YANDEX }

    /** The ref of a track the engine names by id: from the active queue (any provider), else a Yandex track. */
    private fun refOf(trackId: String): TrackRef =
        active?.tracks?.firstOrNull { it.idString == trackId }?.ref ?: TrackRef.yandex(trackId)

    /**
     * The Yandex account a start of Yandex music with no queue of its own goes to: [AccountContext.lastUsedYandex] (§3.3); when
     * every account is refused for want of Plus, still the first one in the user's order, so the refusal names it (D101).
     */
    private val yandexForNew: AccountId?
        // With every account locked, still the first one, so the refusal names it (D126)
        get() = accountContext.lastUsedYandex() ?: accountContext.firstYandex() ?: accountContext.yandexInOrder().firstOrNull()

    /** The account a queue made now is bound to (D57): the active queue's, else [yandexForNew]. */
    private val accountForNew: String?
        get() = active?.queue?.account?.takeIf { accountContext.signedInAnyProvider(it) } ?: yandexForNew?.value

    /**
     * The account the Plus gate looks at (D101): the active queue's — a queue holds its own account's tracks (D84). No
     * queue, no gate: an FM station on air with no queue (or a standby) is account-less (D76).
     */
    private fun gateAccount(): AccountId? = active?.queue?.account?.let(::AccountId)

    /**
     * The sign-in gate (D126), then the Plus gate (D101): true when [account]'s music is refused. The refusal is told once (journal `STOP no-plus`,
     * the message bar with the way out) and the caller starts nothing. It is never a failure: no skip, no retry, no
     * change of the link state (D67).
     */
    private fun refuses(account: AccountId?, title: String? = null): Boolean {
        // Being signed out (R2-12): as if it were gone already
        if (account != null && isLeaving(account.value)) return isGone(account, title)
        if (signInRefuses(account, title)) return true
        if (!plusGate.blocks(account)) return false
        journal.record(PlaybackJournal.Kind.STOP, title, "no-plus")
        _isStarting.value = false
        val name = account?.let(::plusAccountName).orEmpty()
        if (_plusRefused.subscriptionCount.value == 0) {
            Toast.makeText(context, context.getString(R.string.msg_plus_missing, name), Toast.LENGTH_LONG).show()
        } else {
            _plusRefused.tryEmit(name)
        }
        return true
    }

    /** True when [account] must sign in again: told (journal `STOP sign-in`, the message), and nothing starts. */
    private fun signInRefuses(account: AccountId?, title: String? = null): Boolean {
        if (!signInGate.refuse(account)) return false
        journal.record(PlaybackJournal.Kind.STOP, title, "sign-in")
        _isStarting.value = false
        return true
    }

    /**
     * The locked account a start of [track] in the active queue would be of, or null: the queue's, the one the entry plays
     * under (an offline mix), and for a queue of no account a Yandex track when every Yandex account is locked.
     */
    private fun lockedFor(track: Track?): AccountId? {
        // The usual case, nothing locked: nothing to look up on the way of a track
        if (signInGate.locked.value.isEmpty()) return null
        val queued = gateAccount()
        if (signInGate.locks(queued)) return queued
        if (track == null || track.isRadio) return null
        val own = accountOf(track)
        if (signInGate.locks(own)) return own
        if (own != null || track.ref.service != org.tegro.yamp.domain.account.Provider.YANDEX) return null
        val all = yandexAccounts()
        return all.firstOrNull().takeIf { all.all(signInGate::locks) }
    }

    /** A start waits while an account's token is still being read (D126), and for the developer option (D101). */
    private suspend fun awaitGates() {
        signInGate.awaitReady()
        plusGate.awaitReady()
    }

    /** The account of the music now became locked (a token the service rejects): it stops where it is, the queue stays. */
    private fun stopWhenLocked() {
        val account = lockedFor(currentTrackNow()) ?: return
        dropNext()
        if (!playerRepository.isPlaying.value && !_isStarting.value) return
        signInRefuses(account, currentTrackNow()?.title)
        userIntentEpoch++
        startRequestId++
        currentPlayJob?.cancel()
        playerRepository.pause()
        persistNow()
    }

    private fun plusAccountName(account: AccountId): String =
        authRepository.getAllAccounts().firstOrNull { it.accountId() == account }
            ?.let { it.displayName.ifBlank { it.login }.ifBlank { it.uid } }.orEmpty()

    /** A start was refused for want of Plus: the account's name, for the message bar (with its «Queues» action). */
    private val _plusRefused = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 2)
    val plusRefused: kotlinx.coroutines.flow.SharedFlow<String> = _plusRefused

    /** An answer about Plus changed while the music plays: a refused account's music stops where it is, the queue stays. */
    private fun stopWhenNoPlus() {
        val account = gateAccount()
        if (!plusGate.blocks(account)) return
        if (!playerRepository.isPlaying.value && !_isStarting.value) return
        userIntentEpoch++
        journal.record(PlaybackJournal.Kind.STOP, currentTrackNow()?.title, "no-plus")
        startRequestId++
        currentPlayJob?.cancel()
        _isStarting.value = false
        playerRepository.pause()
        persistNow()
    }

    private val mainName: String get() = context.getString(R.string.queue_main_name)
    private val waveName: String get() = context.getString(R.string.queue_my_wave_name)

    private val _nextTrack = MutableStateFlow<NextTrack>(NextTrack.None)

    /** The next track's state (D80): what the Next button shows — loading, ready (warm or on disk), failed. */
    val nextTrack: StateFlow<NextTrack> = _nextTrack.asStateFlow()

    init {
        playerRepository.trackEndedEvent.onEach { onTrackEnded() }.launchIn(scope)
        watchTheNextTrack()
        // A queue of another Yandex account became active: the wave state is that account's now (D56)
        queueManager.active.map { it?.queue?.account }.distinctUntilChanged().onEach { followQueueAccount(it) }.launchIn(scope)
        // A sign-in, a sign-out or a source removed can change whose the playing entry is, without a change of queue
        combine(authRepository.allAccounts, signedInAccounts.accounts) { _, _ -> }
            .onEach {
                refreshPlayingAccount()
                releaseWaveOwnerIfGone()
            }
            .launchIn(scope)
        playerRepository.prepareNextTrackEvent.onEach { prepareNextTrackInQueue() }.launchIn(scope)
        plusGate.blocked.drop(1).onEach { stopWhenNoPlus() }.launchIn(scope)
        signInGate.locked.drop(1).onEach { stopWhenLocked() }.launchIn(scope)
        playerRepository.skipNextEvent.onEach { playNext() }.launchIn(scope)
        playerRepository.skipPrevEvent.onEach { playPrev() }.launchIn(scope)
        playerRepository.playbackErrorEvent.onEach { onPlaybackFailure(it) }.launchIn(scope)
        // A player failed on a stream (a standby, a fading tail): its link is spent, the next start asks afresh
        playerRepository.staleStreamEvent.onEach { streams.forAccount(playbackAccount).invalidate(refOf(it)) }.launchIn(scope)
        // The router rewrites every routed player's volume every 2.5 s: crossfades and fades can't work while it routes
        audioRouter.active
            .drop(1)
            .onEach { journal.record(PlaybackJournal.Kind.ROUTER, null, if (it) "active → hard cuts" else "inactive → transitions as set") }
            .launchIn(scope)
        combine(settingsRepository.crossfadeMs, audioRouter.active) { ms, routed -> if (routed) 0 else ms }
            .onEach { playerRepository.setCrossfadeDuration(it.toLong()) }
            .launchIn(scope)
        combine(settingsRepository.playPauseMs, audioRouter.active) { ms, routed -> if (routed) 0 else ms }
            .onEach { playerRepository.setPlayPauseDuration(it.toLong()) }
            .launchIn(scope)
        combine(settingsRepository.seekMs, audioRouter.active) { ms, routed -> if (routed) 0 else ms }
            .onEach { playerRepository.setSeekDuration(it.toLong()) }
            .launchIn(scope)
        settingsRepository.transitionFadeThenRise
            .onEach { playerRepository.setTransitionFadeThenRise(it) }
            .launchIn(scope)

        // Another track in the player: not heard yet, whichever way it started (a crossfade, a source of its own)
        playerRepository.currentTrackId.onEach {
            heardTrack.onStart()
            link.onStallForgotten()
        }.launchIn(scope)

        // The track that actually renders audio: it resets error recovery, and it is what History records (D46) —
        // a track skipped before it sounded is not listed, and the time it sounded is what is counted
        combine(playerRepository.soundingTrackId, playerRepository.isBuffering, playerRepository.currentTrackId) { sounding, buffering, current ->
            sounding?.takeIf { it == current && !buffering }
        }
            .distinctUntilChanged()
            .onEach { audible ->
                if (heard != null) {
                    history.stopped(android.os.SystemClock.elapsedRealtime() - heardSince)
                    heard = null
                }
                if (audible == null) return@onEach
                _isStarting.value = false
                consecutiveFailedTracks = 0
                retriedTrackId = null
                val track = currentTrackNow()
                heardTrack.onAudible(audible)
                if (streamingTrackId != null && streamingTrackId == track?.idString) {
                    blockedStreamHost = null
                    streamReturn.onAudible()
                    if (audible == returnTrialTarget) returnTrial?.cancel()
                    updateLink(LinkReason.STREAM_SOUNDS) { onStreamAudible() }
                }
                if (track != null && track.idString == audible && !track.isRadio) {
                    heard = audible
                    heardSince = android.os.SystemClock.elapsedRealtime()
                    history.started(track, active?.queue)
                }
            }
            .launchIn(scope)

        // The player stopped wanting to play with a track still loaded (focus loss during a call, a Bluetooth
        // unplug, a manual pause): no start is in flight any more. Clearing this flag stops the "loading" spinner
        // from sticking and lets play()/resume() run again afterwards (it early-returns while a start is pending).
        playerRepository.isPlaying
            .onEach { wantsToPlay ->
                if (!wantsToPlay && playerRepository.currentTrackId.value != null) _isStarting.value = false
                if (wantsToPlay) afterRest.onPlaying() else afterRest.onPaused()
            }
            .launchIn(scope)

        // Watchdog: a stream that never finishes buffering (a dead link that reports no error) would spin forever.
        // After a timeout, treat it as a failure so the usual retry/skip recovery kicks in instead of a stuck UI.
        isBuffering
            .onEach { buffering ->
                bufferingWatchdog?.cancel()
                stallWatchdog?.cancel()
                if (buffering) {
                    val trackId = currentTrackNow()?.idString
                    stallWatchdog = scope.launch {
                        delay(LINK_STALL_MS)
                        val track = currentTrackNow()
                        // Only a stream: a slow copy or a station is not the link
                        if (isBuffering.value && track != null && isStillStreamed(track, trackId)) onStreamStalled(track)
                    }
                    // Slowness never skips (D67): the load goes on while data arrives; only no data at all for
                    // NO_DATA_TIMEOUT_MS pauses playback, so the user hears and sees that it stopped. A converted
                    // stream's download counts as data while a reopen waits for it (D91)
                    bufferingWatchdog = scope.launch {
                        var stillFor = 0L
                        var lastBuffered = playerRepository.loadingProgress()
                        while (true) {
                            delay(NO_DATA_CHECK_MS)
                            if (!isBuffering.value || trackId == null || currentTrackNow()?.idString != trackId) return@launch
                            val buffered = playerRepository.loadingProgress()
                            if (buffered > lastBuffered) {
                                lastBuffered = buffered
                                stillFor = 0L
                            } else {
                                stillFor += NO_DATA_CHECK_MS
                            }
                            if (stillFor >= org.tegro.yamp.data.repository.PlayerRepositoryImpl.NO_DATA_TIMEOUT_MS) {
                                Log.w(TAG, "No data for ${org.tegro.yamp.data.diagnostics.logId(trackId)} in ${stillFor / 1000} s: pausing")
                                pauseForNoData()
                                return@launch
                            }
                        }
                    }
                }
            }
            .launchIn(scope)

        watchTheStalls()
        keepWaveShelfFilled()
        keepRadioShelfFilled()
        watchTheLink()
        cacheKeeper.start()

        // Persist the position while playing so a killed process resumes close to where it stopped.
        scope.launch {
            while (true) {
                delay(SNAPSHOT_INTERVAL_MS)
                if (playerRepository.isPlaying.value) persistSession()
            }
        }

        // The first queue operation: everything the user asks for waits for the restore
        queueOp {
            try {
                restoreSession()
            } finally {
                sessionRestored.complete(Unit)
            }
        }
    }

    // region Public API

    fun updateLibrary(account: AccountId, tracks: List<Track>) {
        libraryTracksByAccount = libraryTracksByAccount + (account.value to tracks)
    }

    /**
     * Plays [trackId] out of [playlist]. The same list as the active queue (the queue sheet's rows) moves the
     * cursor to its first entry with that track; any other list replaces the queue (E5). Kept for the screens
     * that still hand in lists; the queue sheet will pass entry ids to [playEntry].
     */
    fun playTrack(
        trackId: String,
        playlist: List<Track>,
        source: PlaylistSource? = null,
        crossfade: Boolean = true,
        startPositionMs: Long = 0L
    ) {
        val tapped = playlist.firstOrNull { it.idString == trackId } ?: return
        // A merged list (Search, step 24) mixes services: a Jellyfin track plays in its own account's queue (D84)
        accountContext.accountOf(tapped.ref)?.takeIf { active == null || !fits(tapped, active?.queue?.account) }?.let { account ->
            playInAccount(account, playlist.filter { it.ref.provider == tapped.ref.provider }, trackId)
            return
        }
        val own = playlist.filter { it.ref.provider == tapped.ref.provider }
        if (own.size != playlist.size) {
            playTrack(trackId, own, source, crossfade, startPositionMs)
            return
        }
        dropFailedNextLink(trackId)
        // A context chosen on purpose: there is nothing to go back to any more
        if (source != null) returnPoint = null
        pickOp(playlist.firstOrNull { it.idString == trackId }?.title) {
            val queue = active
            if (queue != null && queue.tracks.map { it.idString } == playlist.map { it.idString }) {
                val entry = queue.entries.firstOrNull { it.ref.id == trackId } ?: return@pickOp
                startEntry(entry.entryId, crossfade, startPositionMs)
            } else {
                playFromNow(playlist, source?.name ?: queue?.queue?.origin, trackId, crossfade, startPositionMs)
            }
        }
    }

    // region Ask before playing (docs/ask-before-playing.md, D125)

    /**
     * The one way a screen starts a song or a list. Nothing is written until the answer is known: with a question,
     * [startQuestion] holds it and [chooseStart] carries the choice out; without one the music starts at once.
     */
    fun requestStart(request: StartRequest) {
        if (request.lists.all { it.tracks.isEmpty() }) return
        val tapAt = android.os.SystemClock.elapsedRealtime()
        val asked = ++askCounter
        _startQuestion.value = null
        queueOp {
            awaitGates()
            if (asked == askCounter) decide(request, tapAt)
        }
    }

    /** A chart tap or a chart's Play / Shuffle: the charts are the first Yandex account's (R2-11). */
    fun requestChartStart(tracks: List<Track>, song: Track?, shuffle: Boolean, name: String?) {
        val account = yandexForNew ?: return
        requestStart(
            if (song != null) StartRequest.song(account, tracks, song, PlaylistSource.SEARCH)
            else StartRequest.list(listOf(StartList(account, tracks)), shuffle, PlaylistSource.SEARCH, name)
        )
    }

    /** The account chip of the open question. */
    fun chooseStartAccount(account: AccountId) {
        _startQuestion.value = _startQuestion.value?.takeIf { q -> q.options.any { it.account == account } }?.copy(chosen = account)
    }

    /** Cancel, Back or a tap outside: nothing changes. */
    fun cancelStart() {
        _startQuestion.value = null
    }

    /** A row of the open question; the rules are checked again against the queues as they are now. */
    fun chooseStart(account: AccountId, choice: StartChoice) {
        val question = _startQuestion.value ?: return
        val stamp = askedOn
        _startQuestion.value = null
        val list = question.request.lists.firstOrNull { it.account == account } ?: return
        val tapAt = android.os.SystemClock.elapsedRealtime()
        val asked = ++askCounter
        queueOp {
            awaitGates()
            if (asked != askCounter || stamp != currentStamp(stamp?.entries != null)) return@queueOp
            val plan = planOf(list, question.request)
            val answer = (plan as? StartPlan.Plan.Ask)?.answer
            when {
                choice == StartChoice.PlayNow && answer is StartAnswer.Here -> insertAndPlay(question.request, list, answer.queue.queueId, tapAt)
                choice == StartChoice.Replace && answer is StartAnswer.Here -> replaceAndPlay(question.request, list, answer.queue.queueId, tapAt)
                choice is StartChoice.PlayIn && answer is StartAnswer.Elsewhere && answer.queues.any { it.queueId == choice.queueId } ->
                    insertAndPlay(question.request, list, choice.queueId, tapAt)
                choice == StartChoice.NewQueue && answer is StartAnswer.Elsewhere -> replaceAndPlay(question.request, list, null, tapAt)
                // What was chosen no longer holds (a station came on, an account was refused): the rules answer anew
                else -> decide(question.request, tapAt)
            }
        }
    }

    private fun currentStamp(withEntries: Boolean) =
        CurrentStamp(active?.queue?.id, if (withEntries) active?.entries?.map { it.entryId } else null)

    private fun dismissStaleQuestion() {
        val stamp = askedOn ?: return
        if (_startQuestion.value != null && currentStamp(stamp.entries != null) != stamp) _startQuestion.value = null
    }

    private suspend fun planOf(list: StartList, request: StartRequest): StartPlan.Plan {
        val shown = list.tracks.filter { it.ref.fitsQueueOf(list.account) }.map { it.ref }
        val state = StartPlan.State(
            current = active?.let { StartPlan.Current(it.queue, it.entries) },
            queues = queueManager.storedSummaries(),
            stationOnAir = liveStation.value != null,
            usable = { staysSignedIn(it.value) && !signInGate.locks(it) },
            mayPlay = ::mayPlay
        )
        return StartPlan.of(list.account, shown, request.song?.ref, request.shuffle, state)
    }

    /** Whether music of a queue of [account] may start: signed in, no "Sign in again", Plus. Says nothing. */
    private fun mayPlay(account: AccountId?): Boolean = when (account) {
        null -> yandexAccounts().let { all -> all.isEmpty() || !all.all(signInGate::locks) }
        else -> staysSignedIn(account.value) && !signInGate.locks(account) && !plusGate.blocks(account)
    }

    /** Plans every account of [request] and either starts at once or publishes the question. */
    private suspend fun decide(request: StartRequest, tapAt: Long) {
        val offered = request.lists.map { it to planOf(it, request) }.filter { it.second != StartPlan.Plan.Refused }
        if (offered.isEmpty()) {
            // Today's Plus panel or "Sign in again" message
            val account = request.lists.first().account
            val title = request.song?.title ?: request.name
            if (!isGone(account, title)) refuses(account, title)
            return
        }
        val single = offered.singleOrNull()
        if (single != null) {
            val (list, plan) = single
            when (plan) {
                is StartPlan.Plan.Ask -> ask(request, offered)
                else -> startWithoutQuestion(request, list, plan, tapAt)
            }
            return
        }
        ask(request, offered)
    }

    private fun ask(request: StartRequest, offered: List<Pair<StartList, StartPlan.Plan>>) {
        val options = offered.map { (list, plan) ->
            StartOption(list.account, request.addedFrom(list).size, (plan as? StartPlan.Plan.Ask)?.answer ?: StartAnswer.Play)
        }
        // The current queue's account first, else the account of the first song shown
        val chosen = options.firstOrNull { it.account.value == active?.queue?.account }?.account ?: options.first().account
        askedOn = currentStamp(options.any { it.answer is StartAnswer.Here })
        _startQuestion.value = StartQuestion(request, options, chosen)
    }

    private suspend fun startWithoutQuestion(request: StartRequest, list: StartList, plan: StartPlan.Plan, tapAt: Long) {
        when (plan) {
            is StartPlan.Plan.Jump -> chosenStart(request, list, tapAt) {
                startEntry(plan.entryId, crossfade = true, startPositionMs = 0L)
            }
            is StartPlan.Plan.Reshuffle -> chosenStart(request, list, tapAt) {
                queueManager.reshuffle()?.let { startEntry(it, crossfade = true, startPositionMs = 0L) }
            }
            is StartPlan.Plan.Start -> replaceAndPlay(request, list, plan.queueId, tapAt)
            is StartPlan.Plan.Ask, StartPlan.Plan.Refused -> Unit
        }
    }

    /** What every start the user chose does around [block]: the player may open, the old track fades as for a pick. */
    private suspend fun chosenStart(request: StartRequest, list: StartList, tapAt: Long, block: suspend () -> Unit) {
        val first = request.song ?: list.tracks.firstOrNull() ?: return
        returnPoint = null
        dropFailedNextLink(first.idString)
        journal.record(PlaybackJournal.Kind.TAP, first.title, "pick")
        playRequests.userStarted()
        userPickAt = tapAt
        pickFromEntryId = active?.cursorEntry?.entryId
        try {
            block()
        } finally {
            userPickAt = 0L
        }
    }

    /** [queueId] (null: a new queue) holds only what was asked for, and it plays. */
    private suspend fun replaceAndPlay(request: StartRequest, list: StartList, queueId: Long?, tapAt: Long) = chosenStart(request, list, tapAt) {
        val queue = queueManager.startList(
            queueId, request.addedFrom(list).filter { it.ref.fitsQueueOf(list.account) }, request.source.name, startRef = null,
            newName = request.name ?: ownQueueName(list.account), account = list.account.value,
            leftPositionMs = progress.value.takeIf { liveStation.value == null },
            shuffled = request.shuffle, keepsCarMark = false
        )
        followQueueAccount(queue.queue.account)
        queue.cursorEntry?.let { startEntry(it.entryId, crossfade = true, startPositionMs = 0L) }
    }

    /** What was asked for goes after [queueId]'s current track and plays; that queue goes on after it. */
    private suspend fun insertAndPlay(request: StartRequest, list: StartList, queueId: Long, tapAt: Long) = chosenStart(request, list, tapAt) {
        val added = request.addedFrom(list).filter { it.ref.fitsQueueOf(list.account) }
        val queue = queueManager.playInto(
            queueId, if (request.shuffle) added.shuffled() else added, progress.value.takeIf { liveStation.value == null }
        ) ?: return@chosenStart
        followQueueAccount(queue.queue.account)
        queue.cursorEntry?.let { startEntry(it.entryId, crossfade = true, startPositionMs = 0L) }
    }

    /**
     * Android Auto, voice, and the liked tracks a wave or radio falls back to (§4.4): no screen to ask. The current
     * queue is replaced when it is [account]'s own and can take the list; else [account]'s car queue. Plays [startId],
     * or the first one.
     */
    fun playFromCar(account: AccountId, tracks: List<Track>, startId: String?, source: PlaylistSource) {
        if (tracks.isEmpty()) return
        returnPoint = null
        val start = tracks.firstOrNull { it.idString == startId } ?: tracks.first()
        dropFailedNextLink(start.idString)
        pickOp(start.title) { startFromCar(account, tracks, start, source.name) }
    }

    private suspend fun startFromCar(account: AccountId, tracks: List<Track>, start: Track, origin: String) {
        if (isGone(account, start.title) || refuses(account, start.title)) return
        val current = active?.takeIf { q ->
            q.queue.account == account.value && liveStation.value == null && isOrdinary(q.queue) &&
                tracks.all { queueAcceptsEdit(it.ref, account, q.queue) }
        }
        // The list that is already the queue's: the queue stays as it is
        val same = current?.takeIf { q -> q.tracks.map { it.idString } == tracks.map { it.idString } }
        val entry = if (same != null) {
            same.entries.firstOrNull { it.ref.id == start.idString }
        } else {
            val target = current?.queue?.id ?: queueManager.carQueue(account.value, context.getString(R.string.queue_car_name))
            val started = queueManager.startList(
                target, tracks, origin, start.ref, newName = ownQueueName(account), account = account.value,
                leftPositionMs = progress.value.takeIf { liveStation.value == null }, shuffled = false, keepsCarMark = true
            )
            // Before the start: what it records as heard belongs to this queue's account, and the collector may be later
            followQueueAccount(started.queue.account)
            started.cursorEntry
        }
        startEntry(entry?.entryId ?: return, crossfade = true, startPositionMs = 0L)
    }

    /**
     * A list with no queue to go into and nothing to ask (⋮ "Play next" with no current queue): an empty own queue of
     * [account], else a new one — never one that holds music.
     */
    private suspend fun startInFreeQueue(account: AccountId, tracks: List<Track>): Boolean {
        if (isGone(account, tracks.first().title) || refuses(account, tracks.first().title)) return false
        val started = queueManager.startList(
            emptyOwnQueue(account), tracks, origin = null, startRef = null, newName = ownQueueName(account), account = account.value,
            leftPositionMs = progress.value.takeIf { liveStation.value == null }, shuffled = false, keepsCarMark = false
        )
        followQueueAccount(started.queue.account)
        startEntry(started.cursorEntry?.entryId ?: return false, crossfade = true, startPositionMs = 0L)
        return true
    }

    private suspend fun emptyOwnQueue(account: AccountId): Long? =
        queueManager.storedSummaries().firstOrNull { it.size == 0 && it.queue.account == account.value && isOrdinary(it.queue) }?.queue?.id

    // endregion

    /** Replaces the active queue with [tracks] (E5) and plays [startId], or the first one. */
    fun playFrom(tracks: List<Track>, source: PlaylistSource, startId: String?) {
        if (tracks.isEmpty()) return
        returnPoint = null
        pickOp((tracks.firstOrNull { it.idString == startId } ?: tracks.first()).title) {
            playFromNow(tracks, source.name, startId, crossfade = true, startPositionMs = 0L)
        }
    }

    /**
     * Plays [tracks] of [account] (a library page of any account, a search result) from [startId] in that account's
     * own queue (D84, [ownQueueOf]). Never another account's queue, so the tracks resolve through their own provider,
     * and never its My Wave, a radio or its offline mix. A queue that already holds this very list only moves its
     * cursor. [source] labels the queue's music (5a-5: a library list of an account is "My music").
     */
    fun playInAccount(account: AccountId, tracks: List<Track>, startId: String?, source: PlaylistSource = PlaylistSource.SEARCH) {
        if (tracks.isEmpty()) return
        returnPoint = null
        val start = tracks.firstOrNull { it.idString == startId } ?: tracks.first()
        dropFailedNextLink(start.idString)
        pickOp(start.title) { startListIn(account, tracks, start, source.name) }
    }

    /**
     * Starts [tracks] at [start] in [account]'s own queue ([ownQueueOf]), which becomes active and takes the list. False:
     * the Plus gate refuses the account (nothing is touched) or the list gave no entry to play.
     */
    private suspend fun startListIn(account: AccountId, tracks: List<Track>, start: Track, origin: String?): Boolean {
        if (isGone(account, start.title) || refuses(account, start.title)) return false
        val target = existingOwnQueueOf(account)
        // The list that is already the queue's (a second tap on a page): the queue stays as it is
        val same = active?.takeIf { q -> q.queue.id == target && q.tracks.map { it.idString } == tracks.map { it.idString } }
        val entry = if (same != null) {
            same.entries.firstOrNull { it.ref.id == start.idString }
        } else {
            // Switch (or create), replace and cursor as one change (R2-13)
            val started = queueManager.startList(
                target, tracks, origin, start.ref, newName = ownQueueName(account), account = account.value,
                leftPositionMs = progress.value.takeIf { liveStation.value == null }, shuffled = false, keepsCarMark = false
            )
            // Before the start: what it records as heard belongs to this queue's account, and the collector may be later
            followQueueAccount(started.queue.account)
            started.cursorEntry
        }
        startEntry(entry?.entryId ?: return false, crossfade = true, startPositionMs = 0L)
        return true
    }

    /**
     * [account] was removed meanwhile (a Library read that ended late, a row still on screen): it gets no queue, and nothing of it
     * starts or is added.
     */
    private fun isGone(account: AccountId, title: String? = null): Boolean {
        if (staysSignedIn(account.value)) return false
        journal.record(PlaybackJournal.Kind.STOP, title, "no-account")
        _isStarting.value = false
        return true
    }

    private fun isLeaving(account: String?): Boolean = account != null && account in leavingAccounts

    /** [account] is signed in and no sign-out of it is under way. */
    private fun staysSignedIn(account: String): Boolean = !isLeaving(account) && accountContext.signedInAnyProvider(account)

    /**
     * The queue of the user's own that a start in [account] takes: the active one, else its latest, else a new one.
     * Only an ordinary queue ([isOrdinary]).
     */
    private suspend fun ownQueueOf(account: AccountId): Long =
        existingOwnQueueOf(account) ?: queueManager.create(ownQueueName(account), account = account.value).id

    /** [ownQueueOf] without creating one: null when the account has no queue of its own yet. */
    private suspend fun existingOwnQueueOf(account: AccountId): Long? {
        val key = account.value
        active?.queue?.takeIf { it.account == key && isOrdinary(it) }?.let { return it.id }
        return queueManager.stored().filter { it.account == key && isOrdinary(it) }.maxByOrNull { it.updatedAt }?.id
    }

    /** A Jellyfin account's and "This device"'s own queue is named after it (D83). */
    private fun ownQueueName(account: AccountId): String =
        accountContext.otherAccounts().firstOrNull { it.first == account }?.second ?: mainName

    /** A queue of the user's own lists: not My Wave, a radio or an offline mix, whose content the app owns. */
    private fun isOrdinary(queue: PlayQueue): Boolean = isOrdinaryQueue(queue)

    /** Moves the cursor to [entryId] of the active queue and plays it: the queue sheet's row, duplicates included. */
    fun playEntry(entryId: Long) {
        returnPoint = null
        pickOp(active?.let { q -> q.tracks.getOrNull(q.entries.indexOfFirst { it.entryId == entryId })?.title }) {
            startEntry(entryId, crossfade = true, startPositionMs = 0L)
        }
    }

    /**
     * "Play now, keep my queue" (History's tap): [track] goes right after the cursor and plays; the queue goes on after
     * it. Never replaces a queue (D35). The active queue takes it when [queueTakesRow] says so; otherwise — also with no
     * active queue — the queue of the row's account becomes active first ([enterQueueFor]). [rowAccount] is the History row's account; null
     * only when the row recorded none.
     */
    fun playNowKeepQueue(track: Track, rowAccount: AccountId?) {
        returnPoint = null
        pickOp(track.title) {
            // A row of a locked account says so: no other account plays it in its place (D126)
            if (signInRefuses(rowAccount, track.title)) return@pickOp
            // The queue of a removed account takes nothing, also while it is still the active one
            val takes = active?.queue?.let { queue ->
                queue.account?.let(::staysSignedIn) != false && queueTakesRow(track.ref, rowAccount, queue)
            } == true
            if (!takes && !enterQueueFor(track, rowAccount)) return@pickOp
            val queue = active ?: return@pickOp
            queueManager.insertAfterCursor(listOf(track))
            val entry = active?.entries?.getOrNull(queue.cursorIndex + 1) ?: return@pickOp
            startEntry(entry.entryId, crossfade = true, startPositionMs = 0L)
        }
    }

    /**
     * Makes active the queue a History tap goes to when the playing one cannot take [track] (D84): that of the account
     * the row stands for ([AccountContext.standInFor]), chosen as a start's is ([ownQueueOf]); nothing in it changes
     * here. False: there is no such account, or the Plus gate refuses it — then nothing is switched.
     */
    private suspend fun enterQueueFor(track: Track, rowAccount: AccountId?): Boolean {
        val account = accountContext.standInFor(track.ref, rowAccount)
        if (account == null) {
            journal.record(PlaybackJournal.Kind.STOP, track.title, "no-account")
            return false
        }
        if (isGone(account, track.title)) return false
        awaitGates()
        if (refuses(account, track.title)) return false
        queueManager.switchTo(ownQueueOf(account), progress.value.takeIf { liveStation.value == null })
        leaveStation()
        return true
    }

    /** Starts the wave from a track of its preview (the wave page's "next up" shelf). */
    fun playWaveFrom(trackId: String) {
        if (wave.tracks.value.none { it.idString == trackId }) {
            playMyVibe()
            return
        }
        returnPoint = null
        pickOp(wave.tracks.value.firstOrNull { it.idString == trackId }?.title) {
            playWaveFromNow(trackId)
        }
    }

    /** Returns once the saved session (track, queue, position) is back, so "continue" has something to continue. */
    suspend fun awaitRestoredSession() = sessionRestored.await()

    /**
     * Head-unit start (`docs/hu-claim-probe.md`): on a cold launch with "Music on launch" off, plays a very short
     * silent clip on the session's player so the unit hands the wheel keys and its card to YAMP; the queue stays as
     * it was, paused. Never over something that already sounds.
     */
    suspend fun claimSessionAtStart() {
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio?.isMusicActive == true) {
            diagnosticLog.event("CLAIM", "skipped: another player is sounding")
            return
        }
        val track = currentTrackNow()
        if (track == null) {
            diagnosticLog.event("CLAIM", "skipped: no track to show")
            return
        }
        // A surviving process holds the track at its real place: the clip is parked there and the next Play continues from
        // it (restoredPositionMs is only set at a restore or a start, so it may be older). A fresh process has no such place
        if (playerRepository.currentTrackId.value == track.idString) restoredPositionMs.value = progress.value
        val result = playerRepository.claimMediaSession(
            title = track.title,
            artist = track.artists.firstOrNull()?.name,
            coverUrl = coverUrlFor(track)?.toString(),
            durationMs = track.durationMs ?: 0L,
            positionMs = restoredPositionMs.value
        )
        diagnosticLog.event("CLAIM", result.detail)
    }

    /**
     * Ends every coroutine of the controller and waits for them. The app never calls it (the singleton lives as
     * long as the process); the tests do, so a controller of one test leaves nothing running into the next.
     */
    suspend fun shutdown() = scope.coroutineContext.job.cancelAndJoin()

    /** Waits for the queue operations asked for so far. Like [shutdown], only the tests need it. */
    suspend fun awaitQueueIdle() {
        lastQueueOp?.join()
    }

    /**
     * My Wave of the account the rule names ([yandexForNew]: the active Yandex queue's account, else
     * [AccountContext.lastUsedYandex] — also while a Jellyfin or "This device" queue plays): the widget, Home's knob, the car.
     * The wave takes that account over as its owner. Nothing happens with no Yandex account.
     */
    fun playMyVibe() {
        returnPoint = null
        pickOp("My Wave") {
            adoptWaveOwner(yandexForNew ?: return@pickOp)
            playMyVibeNow()
        }
    }

    /** [account]'s My Wave, the account named (the Start music setting): the user is taken into it first. */
    fun playMyVibe(account: AccountId) {
        returnPoint = null
        pickOp("My Wave") {
            enterAccountNow(account)
            adoptWaveOwner(account)
            resetSeededWaveNow()
            playMyVibeNow()
        }
    }

    /**
     * The car's "My Wave" of a Yandex account its browse tree names: the same start as [playMyVibe], in [account]'s wave
     * queue. What plays goes on until the pick is ready, and a wave by a track stays.
     */
    fun playMyVibeOf(account: AccountId) {
        returnPoint = null
        pickOp("My Wave") {
            if (refuses(account, "My Wave")) return@pickOp
            val waveId = queueManager.waveQueue(account.value, waveName).id
            if (active?.queue?.id != waveId) queueManager.switchTo(waveId, progress.value.takeIf { active != null && liveStation.value == null })
            // What was heard and the saved wave are the account's before it starts
            adoptWaveOwner(account)
            active?.let { followWaveStation(it) }
            playMyVibeNow()
        }
    }

    /** Plays [account]'s liked tracks: the wave's and a radio's last fallback ([playAllLikedOfQueue]). The Library's Play / Shuffle go through [playInAccount]. */
    fun playAllLikedTracks(account: AccountId, shuffle: Boolean = false) {
        val liked = libraryTracksByAccount[account.value].orEmpty()
        val playlist = if (shuffle) liked.shuffled() else liked
        // No screen to ask (§4.4): the car's rule
        playFromCar(account, playlist, startId = null, PlaylistSource.LIBRARY)
    }

    fun playHits(hits: List<Track>, shuffle: Boolean = true) {
        val hitsList = if (shuffle) hits.shuffled() else hits
        if (hitsList.isEmpty()) return
        val trackToPlay = hitsList.firstOrNull { it.idString !in recentPlayedTrackIds } ?: hitsList.first()
        playFrom(hitsList, PlaylistSource.TRENDS, trackToPlay.idString)
    }

    /** A station goes on air beside the active queue, which stays as it is; anything played from a queue ends it. */
    fun playRadioStation(station: RadioStation) {
        returnPoint = null
        pickOp(station.name) {
            if (refuses(gateAccount(), station.name)) return@pickOp
            val radioTrack = radioTrackFor(station)
            liveStation.value = radioTrack
            restoredPositionMs.value = 0L
            waitingForConnection = false
            scope.launch { cacheDao.putValue(ValueEntity(CacheDatabase.SHARED, LIVE_STATION, station.id)) }
            resolveAndPlay(radioTrack, crossfade = true, startPositionMs = 0L, pickAt = takePick())
        }
    }

    // region Queues: switching, modes, adding

    /**
     * Makes [id] the active queue: shown paused at its saved track and position; keeps playing if the player
     * was, or starts it when [play] asks (a queue picked in Android Auto). A track that sounds is never cut: it
     * crossfades into the target's, or fades out when the target has nothing to play.
     */
    fun switchQueue(id: Long, play: Boolean = false) = playOp { switchQueueNow(id, play) }

    private suspend fun switchQueueNow(id: Long, play: Boolean) {
        if (isLeaving(queueManager.queues.value.firstOrNull { it.queue.id == id }?.queue?.account)) return
        if (active?.queue?.id == id) {
            if (play && !isPlaying.value) this.play()
            return
        }
        val wasPlaying = isPlaying.value || play
        val position = progress.value.takeIf { liveStation.value == null }
        val sounding = playerRepository.soundingTrackId.value != null
        currentPlayJob?.cancel()
        _isStarting.value = false
        queueManager.switchTo(id, position)
        leaveStation()
        val target = active
        val entry = target?.let { it.cursorEntry ?: it.entries.firstOrNull() }
        when {
            sounding && wasPlaying && entry != null && !signInGate.locks(gateAccount()) -> playerRepository.fadeOutForSkip(overlap = true) // the target crossfades in like a skip's
            sounding -> playerRepository.stopSmoothly()
            else -> playerRepository.stop()
        }
        if (target == null) return
        restoredPositionMs.value = target.queue.positionMs
        followWaveStation(target)
        if (entry == null) return
        if (wasPlaying) startEntry(entry.entryId, crossfade = true, startPositionMs = if (entry == target.cursorEntry) target.queue.positionMs else 0L)
    }

    /** Shuffle keeps the current track where it is and can be switched off again. */
    fun setShuffle(on: Boolean) = queueOp { keepingStandby { queueManager.setShuffle(on) } }

    fun setRepeat(mode: RepeatMode) = queueOp { queueManager.setRepeat(mode) }

    /** "Add to queue…" for [tracks] of [source]: to the end of any queue that takes them (D124), the active one included. */
    fun addToQueue(queueId: Long, tracks: List<Track>, source: AccountId) = queueOp {
        val queue = queueManager.queues.value.firstOrNull { it.queue.id == queueId }?.queue ?: return@queueOp
        tracks.filter { queueAcceptsEdit(it.ref, source, queue) }.takeIf { it.isNotEmpty() }?.let { queueManager.appendTo(queueId, it) }
    }

    /**
     * "Add to end of queue" for [tracks] of [account]: the active queue, or — with none — [account]'s own ([ownQueueOf],
     * D84), which becomes active. Answers how many tracks really went in, once the operation has run: the active queue
     * may take only some of them (D84), or none (0).
     */
    fun addToEnd(tracks: List<Track>, account: AccountId): Deferred<Int> = queueOpResult {
        val fitting = (if (active == null) tracks.filter { fits(it, account.value) } else fittingActive(tracks, account)).ifEmpty { return@queueOpResult 0 }
        if (active == null && isGone(account)) return@queueOpResult 0
        val queueId = active?.queue?.id ?: ownQueueOf(account).also { queueManager.switchTo(it, null) }
        queueManager.appendTo(queueId, fitting)
        fitting.size
    }

    /**
     * "Play next" for a list of [account]: right after the current track; with no queue the list starts [account]'s own
     * ([startListIn]). Answers how many tracks really went in or started, once the operation has run (0: none).
     */
    fun playNextTracks(tracks: List<Track>, account: AccountId): Deferred<Int> = queueOpResult {
        if (active == null) {
            val own = tracks.filter { fits(it, account.value) }.ifEmpty { return@queueOpResult 0 }
            if (startInFreeQueue(account, own)) own.size else 0
        } else {
            val fitting = fittingActive(tracks, account).ifEmpty { return@queueOpResult 0 }
            queueManager.insertAfterCursor(fitting)
            fitting.size
        }
    }

    /** The switcher's edits, each one a queue operation in call order; nothing to wait for. */
    /** [account]: the one chosen in "New queue" (D57); null = the active queue's account. */
    fun createQueue(name: String, account: String? = null) = queueOp { queueManager.create(name, account = account ?: accountForNew) }

    /** A new queue that at once gets [tracks] of [source] ("New queue" in the "Add to queue…" picker). */
    fun createQueueWith(name: String, tracks: List<Track>, source: AccountId, account: String? = null) = queueOp {
        val owner = account ?: accountForNew
        val fitting = tracks.filter { it.ref.fitsQueueOf(owner?.let(::AccountId), source) }.ifEmpty { return@queueOp }
        queueManager.appendTo(queueManager.create(name, account = owner).id, fitting)
    }

    fun renameQueue(queueId: Long, name: String) = queueOp { queueManager.rename(queueId, name) }

    /** Deleting the active queue: the next one becomes active, shown paused at its cursor (open question 5). */
    fun deleteQueue(queueId: Long) = playOp {
        val wasActive = active?.queue?.id == queueId
        if (wasActive) {
            currentPlayJob?.cancel()
            _isStarting.value = false
            playerRepository.stop()
            leaveStation()
        }
        queueManager.delete(queueId)
        if (wasActive) {
            val target = active ?: return@playOp
            restoredPositionMs.value = target.queue.positionMs
            followWaveStation(target)
        }
    }

    fun duplicateQueue(queueId: Long, name: String) = queueOp { queueManager.duplicate(queueId, name) }

    /** Clearing the active queue stops what plays from it; the queue stays, empty. */
    fun clearQueue(queueId: Long) = playOp {
        if (active?.queue?.id == queueId) {
            currentPlayJob?.cancel()
            _isStarting.value = false
            playerRepository.stop()
            restoredPositionMs.value = 0L
        }
        queueManager.clear(queueId)
    }

    fun reorderQueues(idsInOrder: List<Long>) = queueOp { queueManager.reorderQueues(idsInOrder) }

    fun removeEntry(entryId: Long) = queueOp { keepingStandby { queueManager.remove(entryId) } }

    /** Drag in the queue: [entryId] takes the place of [targetEntryId]. The current entry never moves. */
    fun moveEntry(entryId: Long, targetEntryId: Long) = queueOp {
        val cursorId = active?.cursorEntry?.entryId
        if (entryId == cursorId || targetEntryId == cursorId) return@queueOp
        keepingStandby { queueManager.move(entryId, targetEntryId) }
    }

    // endregion

    /**
     * Changes with every play, pause or stop the controller carries out. A resume after a focus loss (D66) only
     * happens while it still holds the value it had right after that loss's own pause: the user acted otherwise.
     */
    @Volatile
    var userIntentEpoch = 0L
        private set

    private val _listenerPauses = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * The listener paused (the app, the notification, a headset or the car): the end of a call or a fleeting focus
     * loss does not start the music again (R12).
     */
    val listenerPauses: SharedFlow<Unit> = _listenerPauses

    fun togglePlayPause() {
        // The start-up claim's silent clip "plays" for a moment and the screen shows Pause: a press then means Play
        if (isPlaying.value && !playerRepository.holdsClaimedSilence.value) pause() else play()
    }

    fun play() {
        // A Play in the offline mix, with the link back, returns to the queue it left (the banner's «Повторить»):
        // that check suspends, so only that case goes through the queue operation
        if (returnPoint != null) {
            queueOp {
                if (returnFromOfflineMixNow()) return@queueOp
                awaitGates()
                playNow()
            }
            return
        }
        // The developer option is read from preferences: a Play that comes before it waits for it (D101)
        if (!plusGate.isReady || !signInGate.isReady) {
            queueOp { awaitGates(); playNow() }
            return
        }
        playNow()
    }

    private fun playNow() {
        userIntentEpoch++
        val current = currentTrackNow()
        if (current == null) {
            // A queue with entries but no cursor starts from its first one. An empty queue of the user's own stays
            // the active one (D35: never touched by the app) and says so; no queue at all enters one (§3.3).
            val queue = active
            val first = queue?.entries?.firstOrNull()
            when {
                first != null -> playEntry(first.entryId)
                // No queue at all: a queue of a signed-in account is entered first and resumed (§3.3)
                queue == null -> queueOp { resumeWithoutQueueNow() }
                queue.queue.kind == QueueKind.STATIC -> showMessage(context.getString(R.string.msg_queue_empty, queue.queue.name))
                else -> playMyVibe()
            }
            return
        }
        if (refuses(gateAccount(), current.title) || signInRefuses(lockedFor(current), current.title)) return
        // A start is already in flight (e.g. a second Play from a headset): don't restart it
        if (_isStarting.value) return
        // The start-up claim's silent clip is what the player holds (the engine still names the old track): resuming it
        // would play silence. Play loads the real track, exactly as in a fresh process with a restored queue
        val claimed = playerRepository.holdsClaimedSilence.value
        if (claimed) {
            diagnosticLog.event("CLAIM", "play over claimed silence: loading the real track at ${restoredPositionMs.value / 1000} s")
        }
        // Play rises over the play/pause length (0: at once)
        if (!claimed && playerRepository.currentTrackId.value == current.idString) {
            // The head unit slept with the track paused: its link and sound output are gone, it opens afresh
            val rested = afterRest.staleFor()
            if (rested == null) {
                if (playerRepository.resumeSmoothly()) return
            } else {
                afterRest.onPlaying()
                journal.record(PlaybackJournal.Kind.REOPENED_AFTER_REST, title = current.title, valueMs = rested)
                playerRepository.riseOnNextStart()
                resolveAndPlay(current, crossfade = false, startPositionMs = progress.value)
                return
            }
        }
        // Nothing loaded (restored session or stopped player): start the current track where it was left. A user's
        // Play is the link check itself (2026-12-04): it tries the stream instead of taking a stale "offline".
        playerRepository.riseOnNextStart()
        resolveAndPlay(
            current, crossfade = false, startPositionMs = restoredPositionMs.value,
            pickAt = android.os.SystemClock.elapsedRealtime()
        )
    }

    /**
     * [smooth]: a pause the user asked for (the app, a media button) fades out over the play/pause length;
     * a focus loss, a call or "no data" pauses at once.
     */
    fun pause(reason: String = PAUSE_BY_USER, smooth: Boolean = reason == PAUSE_BY_USER) {
        userIntentEpoch++
        journal.onPaused(PlaybackJournal.Kind.PAUSE, currentTrackNow()?.title, reason)
        if (isListenerPause(reason)) _listenerPauses.tryEmit(Unit)
        waitingForConnection = false
        waitingForVolume = null
        // A start that hasn't produced sound yet is cancelled, also one still waiting for its queue operation
        askCounter++
        startRequestId++
        currentPlayJob?.cancel()
        _isStarting.value = false
        if (smooth) playerRepository.pauseSmoothly() else playerRepository.pause()
        persistNow()
    }

    /**
     * The headphones or the Bluetooth output came back within [PlaybackJournal.OUTPUT_BLIP_MS] of going away and
     * pausing the music (a car's Bluetooth drops for a second): it plays on. @return true if it does.
     */
    fun resumeAfterOutputBlip(): Boolean {
        if (!journal.isOutputBlip()) return false
        if (isPlaying.value || _currentTrack.value == null) return false
        play()
        return true
    }

    /** No data for a long while (D67): pause once, with the reason in the journal. Play continues the same load. */
    private fun pauseForNoData() {
        if (!playerRepository.isPlaying.value && !_isStarting.value) return
        pause(reason = "no data ${org.tegro.yamp.data.repository.PlayerRepositoryImpl.NO_DATA_TIMEOUT_MS / 1000} s")
    }

    fun seekTo(positionMs: Long) {
        // Nothing loaded, or only the claim's silent clip: the position waits for the next Play, the clip is not seeked
        if (playerRepository.currentTrackId.value == null || playerRepository.holdsClaimedSilence.value) {
            restoredPositionMs.value = positionMs
        } else if (playerRepository.seekLock.value != null) {
            refuseSeek()
        } else {
            playerRepository.seekSmoothly(positionMs)
        }
    }

    /**
     * A seek while the download is not complete: the position stays, a message says how much is loaded (rate-limited);
     * with nothing to estimate the share by yet, no percent (D91).
     */
    private fun refuseSeek() {
        val share = playerRepository.seekLock.value ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (seekRefusedAt != 0L && now - seekRefusedAt < SEEK_REFUSED_GAP_MS) return
        seekRefusedAt = now
        val percent = (share * 100).toInt()
        journal.record(PlaybackJournal.Kind.TAP, currentTrackNow()?.title, "seek refused: download $percent% on disk")
        showMessage(if (percent > 0) context.getString(R.string.seek_locked_message, percent) else context.getString(R.string.seek_locked_message_no_percent))
    }

    fun playNext(isAuto: Boolean = false) {
        val tapAt = android.os.SystemClock.elapsedRealtime()
        if (!isAuto) journal.record(PlaybackJournal.Kind.TAP, currentTrackNow()?.title, "next")
        if (!isAuto) _nextTrack.value.trackId?.let { dropFailedNextLink(it) }
        queueOp {
            try {
                playNextNow(isAuto, tapAt)
            } finally {
                userPickAt = 0L // not taken: nothing started
            }
        }
    }

    /**
     * A tap on a failed next track — Next, or its artwork in the car — is its retry (D81): the spent link goes,
     * so the skip resolves it afresh (still load-first, D67).
     */
    private fun dropFailedNextLink(trackId: String) {
        val failed = _nextTrack.value as? NextTrack.Failed ?: return
        if (failed.trackId != trackId) return
        streams.forAccount(playbackAccount).invalidate(refOf(trackId))
        journal.record(PlaybackJournal.Kind.NEXT, null, "retry after: ${failed.reason}")
    }

    fun playPrev() {
        journal.record(PlaybackJournal.Kind.TAP, currentTrackNow()?.title, "prev")
        queueOp { playPrevNow() }
    }

    /**
     * A swipe right on the cover (Phase 11-a, C): always the previous track, never the restart after three seconds the
     * Prev button has. Only [playPrevNow]'s "previous track" branch (same Plus gate, station stepping and skip rules);
     * on the first entry it restarts the track, as Prev does there.
     */
    fun playPreviousTrack() {
        journal.record(PlaybackJournal.Kind.TAP, currentTrackNow()?.title, "prev (swipe)")
        queueOp { playPrevNow(alwaysPrevious = true) }
    }

    fun loadMoreQueue() {
        when (active?.queue?.kind) {
            QueueKind.WAVE -> wave.fetchMore()
            QueueKind.RADIO -> fetchRadio()
            else -> Unit
        }
    }

    fun reorderQueue(from: Int, to: Int) = queueOp {
        val queue = active ?: return@queueOp
        val entry = queue.entries.getOrNull(from) ?: return@queueOp
        val target = queue.entries.getOrNull(to) ?: return@queueOp
        keepingStandby { queueManager.move(entry.entryId, target.entryId) }
    }

    /** Puts [track] of [source] right after the current one; with nothing (or a station) playing it just starts. */
    fun enqueueNext(track: Track, source: AccountId) = queueOp {
        // Never into another account's queue or the offline mix (D124); the menu hides "Play next" then
        if (active?.queue?.let { !queueAcceptsEdit(track.ref, source, it) } == true) return@queueOp
        val queue = active
        if (queue == null) {
            startInFreeQueue(source, listOf(track))
            return@queueOp
        }
        val current = currentTrackNow()
        if (current == null || current.isRadio) {
            queueManager.insertAfterCursor(listOf(track))
            active?.entries?.getOrNull(queue.cursorIndex + 1)?.let { startEntry(it.entryId, crossfade = true, startPositionMs = 0L) }
            return@queueOp
        }
        if (current.idString == track.idString) return@queueOp
        queueManager.insertAfterCursor(listOf(track))
    }

    /** Removes the first entry with [trackId] after the cursor, else any other than the cursor's. */
    fun removeFromQueue(trackId: String) = queueOp {
        val queue = active ?: return@queueOp
        val entry = queue.entries.drop(queue.cursorIndex + 1).firstOrNull { it.ref.id == trackId }
            ?: queue.entries.firstOrNull { it.ref.id == trackId && it.entryId != queue.cursorEntry?.entryId }
            ?: return@queueOp
        keepingStandby { queueManager.remove(entry.entryId) }
    }

    /** Drag in the queue: [trackId] takes the place of [targetId]. The current track never moves. */
    fun moveInQueue(trackId: String, targetId: String) = queueOp {
        val queue = active ?: return@queueOp
        val currentId = queue.cursorTrack?.idString
        if (trackId == currentId || targetId == currentId) return@queueOp
        val entry = queue.entries.firstOrNull { it.ref.id == trackId } ?: return@queueOp
        val target = queue.entries.firstOrNull { it.ref.id == targetId } ?: return@queueOp
        keepingStandby { queueManager.move(entry.entryId, target.entryId) }
    }

    /** Runs a queue change; when what follows the cursor changed, that entry's track is prepared instead. */
    private suspend fun keepingStandby(change: suspend () -> Unit) {
        val before = active
        change()
        val after = active ?: return
        if (liveStation.value != null || after.cursorTrack == null) return
        val nextBefore = before?.entries?.getOrNull(before.cursorIndex + 1)
        val nextAfter = after.entries.getOrNull(after.cursorIndex + 1) ?: return
        if (nextAfter.entryId != nextBefore?.entryId) prepareStandby(after.tracks[after.cursorIndex + 1])
    }

    /**
     * Dislike behaves like Yandex Music: the current track is skipped right away (the Next path) and leaves the queue.
     * The playing entry always leaves: with nothing to skip to the queue is left empty (it was the only entry) or the new last
     * entry shows as the current track, paused (it was the last, repeat off); playback stops either way.
     *
     * [playingOnly] is the rule of Jellyfin and This device (Phase 11-a, D119): only the playing entry goes, a copy added twice stays,
     * and the wave knows nothing of it. Yandex's (false) removes every copy and tells the wave. The result is settled once the
     * operation has run ([DislikeUndo.settled]); [DislikeUndo.removed] then says what really left.
     */
    fun onTrackDisliked(trackId: String, playingOnly: Boolean): DislikeUndo {
        val undo = DislikeUndo(trackId)
        if (!playingOnly) wave.remove(trackId)
        queueOp {
            try {
                dislikeNow(undo, trackId, playingOnly)
            } finally {
                undo.settled.complete(Unit)
            }
        }
        return undo
    }

    private suspend fun dislikeNow(undo: DislikeUndo, trackId: String, playingOnly: Boolean) {
        val before = active
        undo.queueId = before?.queue?.id
        val copies = before?.entries.orEmpty().withIndex()
            .filter { it.value.ref.id == trackId }
            .map { RemovedEntry(it.index, it.value) }
        val playing = before?.cursorEntry?.takeIf { cursor ->
            liveStation.value == null && currentTrackNow()?.idString == trackId && copies.any { it.entry.entryId == cursor.entryId }
        }
        val matching = if (playingOnly) copies.filter { it.entry.entryId == playing?.entryId } else copies
        undo.removed = matching
        if (playing != null) {
            undo.cursorEntryId = playing.entryId
            undo.positionMs = playerRepository.progress.value
        }
        // The other copies go first: what follows the playing one is then decided without them (a copy is never skipped to)
        keepingStandby { matching.filter { it.entry.entryId != playing?.entryId }.forEach { queueManager.remove(it.entry.entryId) } }
        if (playing != null) removePlayingNow(playing)
        // What really left, for Undo: a skip that did not happen (a refused one, a wave fetching more) leaves the entry in place
        val now = active?.takeIf { it.queue.id == undo.queueId } ?: return
        val left = now.entries.map { it.entryId }.toSet()
        undo.removed = matching.filter { it.entry.entryId !in left }
    }

    /** The playing [entry] leaves its queue: skipped with the Next path, or, with nothing to skip to, playback stops. */
    private suspend fun removePlayingNow(entry: org.tegro.yamp.domain.queue.QueueEntry) {
        val queue = active ?: return
        val advance = nextAdvance(queue, manual = true)
        val nothingToSkipTo = advance == Advance.End || (advance is Advance.To && advance.index == queue.cursorIndex)
        if (!nothingToSkipTo) {
            skipThenRemove(entry)
            return
        }
        // Nothing follows: the last of several shows as the current track, paused; the only one leaves an empty queue
        journal.record(PlaybackJournal.Kind.TAP, entry.title, "dislike: nothing to skip to")
        val shown = queue.entries.getOrNull(queue.cursorIndex - 1) ?: queue.entries.getOrNull(queue.cursorIndex + 1)
        currentPlayJob?.cancel()
        _isStarting.value = false
        playerRepository.stop()
        restoredPositionMs.value = 0L
        queueManager.removeTakingCursor(entry.entryId, shown?.entryId)
    }

    /** The Next path, then the entry goes; when the cursor is still on it (a refused skip, a wave fetching more) it stays. */
    private suspend fun skipThenRemove(entry: org.tegro.yamp.domain.queue.QueueEntry) {
        playNextNow(isAuto = false)
        if (active?.cursorEntry?.entryId == entry.entryId) return
        keepingStandby { queueManager.remove(entry.entryId) }
    }

    /**
     * Undo of a dislike: the entries come back where they were in their queue; if the disliked track was playing,
     * it plays again from where it was (the cursor goes back to it). The server side is the caller's.
     */
    fun undoDislike(undo: DislikeUndo) = queueOp {
        val queueId = undo.queueId
        val sorted = undo.removed.sortedBy { it.index }
        journal.record(PlaybackJournal.Kind.TAP, sorted.firstOrNull()?.entry?.title, "undo dislike: ${sorted.size} back")
        if (queueId == null || sorted.isEmpty()) return@queueOp
        var restored: List<org.tegro.yamp.domain.queue.QueueEntry> = emptyList()
        keepingStandby { restored = queueManager.restore(queueId, sorted) }
        val cursorAt = sorted.indexOfFirst { it.entry.entryId == undo.cursorEntryId }
        val back = restored.getOrNull(cursorAt) ?: return@queueOp
        if (active?.queue?.id != queueId) return@queueOp
        val position = undo.positionMs
        pickOp(back.title) { startEntry(back.entryId, crossfade = true, startPositionMs = position) }
    }

    /** Stops the engine; the queue stays, its position goes back to the start (nothing is deleted, D35). */
    fun stopAndClear() {
        userIntentEpoch++
        startRequestId++
        currentPlayJob?.cancel()
        _isStarting.value = false
        playerRepository.stop()
        restoredPositionMs.value = 0L
        waitingForConnection = false
        returnPoint = null
        leaveStation()
        queueOp { queueManager.savePosition(0L) }
    }

    private val _accountEntered = MutableSharedFlow<AccountId>(extraBufferCapacity = 4)

    /** The wave state moved to another signed-in Yandex account (a queue of it became active, or its wave was started): its lists are to be shown. */
    val accountEntered: SharedFlow<AccountId> = _accountEntered.asSharedFlow()

    /**
     * Takes the user into [account] (D56): its My Wave queue becomes active, paused — unless a queue of it already
     * is. The account switcher lands here, and a sign-in or a start with [onlyWhenNoQueue] — it never changes a queue that
     * is active; there is no switch of an account on its own.
     */
    fun enterAccount(account: AccountId, onlyWhenNoQueue: Boolean = false) = playOp {
        if (onlyWhenNoQueue && active != null) return@playOp
        enterAccountNow(account)
    }

    private suspend fun enterAccountNow(account: AccountId) {
        val waveId = queueManager.waveQueue(account.value, waveName).id
        if (active?.queue?.account == account.value) followQueueAccount(account.value) else switchQueueNow(waveId, play = false)
    }

    /**
     * A Jellyfin account's default queue exists from sign-in on (D83); an account with queues already keeps them.
     * With no active queue yet (the first account of a fresh install, or Jellyfin only), it becomes the active one.
     */
    fun ensureDefaultQueue(account: AccountId, name: String) = queueOp {
        val queue = queueManager.defaultQueue(account.value, name)
        if (active == null || !accountContext.signedInAnyProvider(active?.queue?.account)) {
            queueManager.switchTo(queue.id, null)
            restoredPositionMs.value = active?.queue?.positionMs ?: 0L
        }
    }

    /**
     * The server has named a signed-in Yandex account (a sign-in, or a start): its My Wave queue exists (D63) and, with no
     * queue active yet, the user is taken into it. A queue that is active — whatever plays — is never changed by a sign-in.
     */
    fun accountSignedIn(account: AccountId) {
        ensureWaveQueue(account)
        enterAccount(account, onlyWhenNoQueue = true)
    }

    /** The account's My Wave queue exists from sign-in on (D63); an existing one (same uid) is kept. */
    fun ensureWaveQueue(account: AccountId) = queueOp { queueManager.waveQueue(account.value, waveName) }

    /**
     * A queue of a signed-in Yandex account became active: the wave, what was heard lately and the tuning are that
     * account's now, loaded by id. No stored account is switched; playback is not touched. A Jellyfin or "This device" queue
     * changes nothing here (the wave keeps its owner). The cold start decides for the restored queue ([restoreSession]).
     */
    private fun followQueueAccount(account: String?) {
        val target = accountContext.signedIn(account) ?: return
        if (!sessionRestored.isCompleted) return
        if (!takeWaveOwner(target)) return
        queueOp {
            loadUserState(target)
            active?.let { followWaveStation(it) }
        }
    }

    /**
     * Makes [owner] the wave's account: what is held for the previous one (recently played, the wave and its seed, the
     * tuning) is reset, and [accountEntered] tells the screens. False when it already was. Memory only; [loadUserState]
     * reads what is saved for [owner].
     */
    private fun takeWaveOwner(owner: AccountId, announce: Boolean = true): Boolean {
        if (waveOwner == owner) return false
        waveOwner = owner
        waveStateLoaded = false
        resetWaveState()
        if (announce) _accountEntered.tryEmit(owner)
        return true
    }

    private fun resetWaveState() {
        recentPlayedTrackIds.clear()
        wave.switchTo(WaveQueue.MY_WAVE)
        setWaveSeed(null)
        _waveTuning.value = WaveTuning()
    }

    /**
     * The wave's owner is no longer a signed-in account (signed out while another service's queue played, or a provisional id
     * the server has just named): the wave moves to the last used Yandex account, or to none.
     */
    private fun releaseWaveOwnerIfGone() {
        val owner = waveOwner ?: return
        if (accountContext.signedIn(owner.value) != null) return
        queueOp {
            if (waveOwner != owner) return@queueOp
            waveOwner = null
            waveStateLoaded = false
            resetWaveState()
            settleWaveOwner(announce = true)
        }
    }

    /** [takeWaveOwner], then the state saved for [owner] is read (once). */
    private suspend fun adoptWaveOwner(owner: AccountId) {
        takeWaveOwner(owner)
        loadUserState(owner)
    }

    /**
     * The wave owner when none has been set by a queue: [AccountContext.lastUsedYandexIn] over the stored queues, without [without] (the
     * account that is signing out); the active Yandex queue's account first. Nothing when no Yandex account stays.
     */
    private suspend fun settleWaveOwner(without: AccountId? = null, announce: Boolean) {
        val owner = accountContext.signedIn(active?.queue?.account)?.takeIf { it != without }
            ?: accountContext.lastUsedYandexIn(queueManager.stored(), without)
            ?: return
        takeWaveOwner(owner, announce)
        loadUserState(owner)
    }

    /**
     * Sign-out of [account] (D62): its queues stay as they are — entries, track and position — hidden until the same
     * account signs in again; nothing of them plays. When the active queue is one of them, the engine stops and the
     * queue [SignOutPlan] names becomes active, paused; with no account left, none. A queue of another account
     * playing meanwhile is not touched.
     *
     * From this call on the account is gone for every start, so nothing brings its queue back while the sign-out
     * runs; the caller says [accountLeft] once it is over. The leave itself is a queue operation that a later Play or
     * pause does not drop; only when the playing queue is the leaving one are the starts under way given up.
     */
    fun leaveAccount(account: AccountId) {
        leavingAccounts += account.value
        if (_startQuestion.value?.request?.lists?.any { it.account == account } == true) _startQuestion.value = null
        if (active?.queue?.account == account.value) startRequestId++
        queueOp {
            signInGate.awaitReady()
            leaveQueueOf(account)
        }
    }

    /** The sign-out of [account] is over, done or failed: the account list says again whether it is signed in. */
    fun accountLeft(account: AccountId) {
        leavingAccounts -= account.value
    }

    private suspend fun leaveQueueOf(account: AccountId) {
        if (active?.queue?.account != account.value) return
        val position = progress.value.takeIf { liveStation.value == null }
        currentPlayJob?.cancel()
        _isStarting.value = false
        playerRepository.stop()
        waitingForConnection = false
        returnPoint = null
        leaveStation()
        // Its cached songs go with the sign-out (StreamCache.removeAccount, from the session that signs it out)
        // A later sign-in to this account loads its state again, even as the first account entered
        waveOwner = null
        waveStateLoaded = false
        resetWaveState()
        libraryTracksByAccount = libraryTracksByAccount - account.value
        enterFallback(account, position)
        // A staying Yandex account owns the wave now, whatever the queue that took over is
        if (waveOwner == null) settleWaveOwner(without = account, announce = true)
    }

    /**
     * Makes the queue [SignOutPlan] names, among the accounts staying when [leaving] goes, active and paused; with
     * no account, none. [position] is saved on the queue being left.
     */
    private suspend fun enterFallback(leaving: AccountId?, position: Long?) {
        val target = fallbackQueue(leaving)?.first
        if (target == null) {
            queueManager.leave(position)
            restoredPositionMs.value = 0L
            return
        }
        queueManager.switchTo(target, position)
        val now = active ?: return
        restoredPositionMs.value = now.queue.positionMs
        followWaveStation(now)
    }

    /**
     * What [SignOutPlan] names among the signed-in accounts but [leaving]: the most recently updated queue of any of them, else
     * the first account's default queue; with the account whose Plus it needs. Null: no account stays. Changes nothing.
     */
    private suspend fun fallbackPlan(leaving: AccountId?): Pair<SignOutPlan.Fallback, AccountId?>? {
        // A locked account is never chosen for the user (D126)
        val staying = signedInAccounts.current().map { it.id }
            .filter { it != leaving && !isLeaving(it.value) && !signInGate.locks(it) }
        val stored = queueManager.stored()
        val next = SignOutPlan.fallback(stored, staying) ?: return null
        return next to when (next) {
            is SignOutPlan.Fallback.Queue -> stored.firstOrNull { it.id == next.queueId }?.account?.let(::AccountId)
            is SignOutPlan.Fallback.DefaultQueue -> next.account
        }
    }

    /** [fallbackPlan] with the default queue made if need be: the queue's id and the account whose Plus it needs. */
    private suspend fun fallbackQueue(leaving: AccountId?): Pair<Long, AccountId?>? {
        val (next, account) = fallbackPlan(leaving) ?: return null
        return when (next) {
            is SignOutPlan.Fallback.Queue -> next.queueId to account
            is SignOutPlan.Fallback.DefaultQueue -> defaultQueueOf(next.account) to account
        }
    }

    /**
     * The account a Play now is for (§3.3): the active queue's; with none, the one the no-queue rule enters. Null: a station on
     * air with no queue, or no account. Android Auto gates its "play" on it before it starts anything.
     */
    suspend fun accountToResume(): AccountId? {
        active?.queue?.account?.let { return AccountId(it) }
        if (active != null || liveStation.value != null) return null
        return fallbackPlan(leaving = null)?.second ?: firstLocked()
    }

    /**
     * Play, a media button, a resumption or "next" with no active queue (§3.3): the most recently updated queue of a signed-in
     * account becomes active and resumes; with no queue, the first account in the user's order gets its default queue (a Yandex
     * account's is My Wave). Nothing starts for an account without Plus, nor with no account.
     */
    private suspend fun resumeWithoutQueueNow() {
        if (enterWithoutQueueNow()) playNow()
    }

    /** [resumeWithoutQueueNow] without the play: the queue is entered, paused at its saved place. False: none was (no account, or no Plus). */
    private suspend fun enterWithoutQueueNow(): Boolean {
        awaitGates()
        if (active != null) return true
        val (target, account) = fallbackQueue(leaving = null) ?: run {
            signInRefuses(firstLocked())
            return false
        }
        if (refuses(account)) return false
        queueManager.switchTo(target, null)
        val now = active ?: return false
        restoredPositionMs.value = now.queue.positionMs
        followWaveStation(now)
        return true
    }

    private fun firstLocked(): AccountId? = signedInAccounts.current().map { it.id }.firstOrNull(signInGate::locks)

    /** The wave's and a radio's last resort when nothing new comes: the liked tracks of the queue's own Yandex account. */
    private fun playAllLikedOfQueue() {
        yandexQueueAccount()?.let { playAllLikedTracks(it) }
    }

    /** [account]'s default queue, made if need be: a Yandex account's My Wave, else the queue of D83. */
    private suspend fun defaultQueueOf(account: AccountId): Long {
        val name = accountContext.otherAccounts().firstOrNull { it.first == account }?.second
        return (if (name != null) queueManager.defaultQueue(account.value, name) else queueManager.waveQueue(account.value, waveName)).id
    }

    /**
     * The restored active queue belongs to an account that is no longer signed in (D62: its queues wait hidden):
     * the same fallback as a sign-out, so a removed account's queue never comes back as the playing one.
     */
    private suspend fun leaveStrandedQueue() {
        val account = active?.queue?.account
        if (account == null) {
            // No active queue: with Jellyfin only nothing else makes one active (a Yandex sign-in enters My Wave)
            if (authRepository.getAllAccounts().isEmpty()) enterFallback(leaving = null, position = null)
            return
        }
        if (accountContext.signedInAnyProvider(account)) return
        enterFallback(leaving = null, position = null)
    }

    /** A queue as stored, without making it active: a removed account's queue looked at (D62). */
    suspend fun peekQueue(queueId: Long): ActiveQueue? = queueManager.peek(queueId)

    /**
     * After «Очистить кэш»: the wave's saved list goes, what was heard lately stays (the cache took its saved copy
     * along, it is written again): a cleared cache must not bring the same tracks back.
     */
    fun clearWaveKeepHistory() {
        wave.clear()
        wave.leave()
        // The cache took the saved copy of what was heard along with the wave: it is written again, so a cleared
        // cache does not bring the same tracks back
        val heard = recentPlayedTrackIds.snapshot()
        val owner = waveOwner ?: return
        if (heard.isNotEmpty()) scope.launch { cacheManager.saveRecentTrackIds(owner.value, heard) }
        queueOp { waveQueueId()?.let { queueManager.clear(it) } }
    }

    /** Silent My Wave refresh on launch: append fresh unplayed tracks and warm their URLs. After the restore, which names the wave's owner. */
    fun primeWave() = queueOp {
        wave.fetchMore()
        loadWaveTuning()
    }

    // region Wave tuning and a wave by a track

    private fun loadWaveTuning() {
        val station = wave.station
        val owner = waveOwner ?: return
        if (!hasToken(owner) || isOffline()) return
        scope.launch(Dispatchers.IO) {
            val settings = runCatching { clients.api(owner).getStationInfo(station).result?.firstOrNull()?.settings2 }
                .onFailure { Log.w(TAG, "Wave settings not loaded", it) }
                .getOrNull() ?: return@launch
            if (wave.station == station && waveOwner == owner) _waveTuning.value = WaveTuning.fromWire(settings.diversity, settings.moodEnergy, settings.language)
        }
    }

    /**
     * Saves the station's settings on the server, then the wave goes on with tracks that fit them: the
     * current track plays on, what comes after it is fetched anew.
     */
    fun setWaveTuning(tuning: WaveTuning) {
        val before = _waveTuning.value
        if (tuning == before) return
        val owner = waveOwner ?: return
        if (signInRefuses(owner)) return
        _waveTuning.value = tuning
        val station = wave.station
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    clients.api(owner).setStationSettings(
                        station,
                        kotlinx.serialization.json.buildJsonObject {
                            put("diversity", kotlinx.serialization.json.JsonPrimitive(tuning.diversity.wire))
                            put("moodEnergy", kotlinx.serialization.json.JsonPrimitive(tuning.mood.wire))
                            put("language", kotlinx.serialization.json.JsonPrimitive(tuning.language.wire))
                            put("type", kotlinx.serialization.json.JsonPrimitive("rotor"))
                        }
                    )
                }.onFailure { Log.w(TAG, "Wave settings not saved", it) }.isSuccess
            }
            if (!saved) {
                if (_waveTuning.value == tuning) _waveTuning.value = before
                showMessage(context.getString(R.string.wave_tuning_failed))
                return@launch
            }
            if (wave.station == station && waveOwner == owner) restartWaveAfterCurrent()
        }
    }

    /** The wave starts over after the current track: same station, fresh tracks. */
    private fun restartWaveAfterCurrent() {
        wave.switchTo(wave.station)
        queueOp {
            val queue = active
            if (queue?.queue?.kind == QueueKind.WAVE && liveStation.value == null) {
                queueManager.restartDynamic(queue.queue.id, queue.queue.seed, keepUpToCursor = true, tracks = emptyList())
                dropNext()
            }
            wave.fetchMore()
        }
    }

    /**
     * A wave by [track]: the track plays (on, if it already does) and similar ones follow, inside the WAVE
     * queue (D40). What played before is kept, so [undoTrackWave] can go back to it.
     */
    fun startTrackWave(track: Track) {
        if (track.isRadio || isOffline()) {
            if (isOffline()) showMessage(context.getString(R.string.msg_offline_no_downloads))
            return
        }
        returnPoint = null
        playOp { startTrackWaveNow(track) }
    }

    private suspend fun startTrackWaveNow(track: Track) {
        // The wave of the active Yandex queue's account, else the last used Yandex account, as My Wave's start
        val owner = yandexForNew ?: return
        adoptWaveOwner(owner)
        if (refuses(owner, track.title)) return
        val left = active
        val current = currentTrackNow()
        beforeTrackWave = BeforeTrackWave(left?.queue?.id, left?.cursorEntry?.entryId, progress.value, _waveSeed.value)
        wave.switchTo(WaveQueue.trackStation(track.idString))
        setWaveSeed(track)
        _waveTuning.value = WaveTuning()
        val waveId = waveQueueId() ?: return
        if (left?.queue?.id != waveId) queueManager.switchTo(waveId, progress.value.takeIf { left != null && liveStation.value == null })
        val playsOn = liveStation.value == null && current?.idString == track.idString
        // The wave queue keeps what it played up to its cursor; the seed track follows unless it is that cursor
        val seedIsCursor = playsOn && active?.cursorTrack?.idString == track.idString
        queueManager.restartDynamic(waveId, seed = track.idString, keepUpToCursor = true, tracks = if (seedIsCursor) emptyList() else listOf(track))
        val target = active?.entries?.lastOrNull() ?: return
        if (playsOn) {
            queueManager.moveCursor(target.entryId, progress.value)
            dropNext()
            wave.fetchMore()
        } else {
            startEntry(target.entryId, crossfade = true, startPositionMs = 0L)
        }
        loadWaveTuning()
        _trackWaveStarted.tryEmit(track)
    }

    /** The account's wave still follows a track (a "wave by track" left on): My Wave itself starts, without that seed. */
    private suspend fun resetSeededWaveNow() {
        val owner = waveOwner ?: return
        val waveQueue = queueManager.waveQueue(owner.value, waveName)
        if (waveQueue.seed == null && _waveSeed.value == null) return
        setWaveSeed(null)
        beforeTrackWave = null
        val saved = cacheManager.loadWaveQueue(owner.value)
        wave.switchTo(WaveQueue.MY_WAVE, saved)
        _waveTuning.value = WaveTuning()
        loadWaveTuning()
        queueManager.restartDynamic(waveQueue.id, seed = null, keepUpToCursor = true, tracks = saved.map { it.toTrack() })
    }

    /** Back to My Wave; the current track plays on. */
    fun returnToMyWave() {
        if (_waveSeed.value == null) return
        setWaveSeed(null)
        beforeTrackWave = null
        queueOp {
            val owner = waveOwner ?: return@queueOp
            val current = currentTrackNow()?.takeIf { !it.isRadio }
            val saved = cacheManager.loadWaveQueue(owner.value).filterNot { it.idString == current?.idString }
            wave.switchTo(WaveQueue.MY_WAVE, saved)
            _waveTuning.value = WaveTuning()
            loadWaveTuning()
            val waveId = waveQueueId() ?: return@queueOp
            queueManager.restartDynamic(waveId, seed = null, keepUpToCursor = true, tracks = saved.map { it.toTrack() })
            if (active?.queue?.id == waveId && liveStation.value == null) {
                dropNext()
                prepareNextTrackInQueue()
            }
            if (saved.size < 10) wave.fetchMore()
            persistSession()
        }
    }

    /** "Undo" right after a wave by a track started: what played before comes back. */
    fun undoTrackWave() {
        val before = beforeTrackWave ?: return
        beforeTrackWave = null
        if (before.seed != null) {
            // It was a wave by another track: go back to that one, with nothing further to undo
            startTrackWave(before.seed)
            queueOp { beforeTrackWave = null }
            return
        }
        setWaveSeed(null)
        playOp { undoTrackWaveNow(before) }
    }

    private suspend fun undoTrackWaveNow(before: BeforeTrackWave) {
        val owner = waveOwner ?: return
        val current = currentTrackNow()
        val waveId = waveQueueId() ?: return
        wave.switchTo(WaveQueue.MY_WAVE, cacheManager.loadWaveQueue(owner.value))
        _waveTuning.value = WaveTuning()
        loadWaveTuning()
        queueManager.restartDynamic(waveId, seed = null, keepUpToCursor = true, tracks = wave.tracks.value.map { it.toTrack() })
        val leftQueue = before.queueId
        if (leftQueue != null && leftQueue != waveId && active?.queue?.id == waveId) queueManager.switchTo(leftQueue, progress.value)
        val queue = active ?: return
        val previous = before.entryId?.let { id -> queue.entries.firstOrNull { it.entryId == id } }
        if (previous != null && previous.ref.id != current?.idString) {
            // Started from a menu on another track: the track that played before comes back where it was
            startEntry(previous.entryId, crossfade = true, startPositionMs = before.positionMs)
        } else {
            if (previous != null) queueManager.moveCursor(previous.entryId, progress.value)
            dropNext()
            prepareNextTrackInQueue()
            persistSession()
        }
    }

    /**
     * "Start radio" (D51), "New radio": [seed]'s radio in a new queue of [account], the picker's choice (D57), then played —
     * the seed track first (on, if it already sounds), for an album or artist seed the first fetched track.
     */
    fun startNewRadio(seed: RadioSeed, account: AccountId, keepHistory: Boolean, track: Track?) =
        startRadio(seed, RadioTarget.New, keepHistory, track, account)

    /** [startNewRadio] for the radio [queueId], re-seeded in place: it keeps its account (D61), and Plus is checked on it. */
    fun reseedRadio(queueId: Long, seed: RadioSeed, keepHistory: Boolean, track: Track?) =
        startRadio(seed, RadioTarget.Replace(queueId), keepHistory, track, account = null)

    private fun startRadio(seed: RadioSeed, target: RadioTarget, keepHistory: Boolean, track: Track?, account: AccountId?) {
        if (isOffline()) {
            showMessage(context.getString(R.string.msg_offline_no_downloads))
            return
        }
        returnPoint = null
        playOp { startRadioNow(seed, target, keepHistory, track?.takeIf { seed.ref.kind == MediaRef.KIND_TRACK && !it.isRadio }, account) }
    }

    private suspend fun startRadioNow(seed: RadioSeed, target: RadioTarget, keepHistory: Boolean, track: Track?, account: AccountId?) {
        val owner = when (target) {
            is RadioTarget.New -> account
            // A radio keeps its account (D61); one saved with none plays under the last used Yandex account, so that is whose Plus it needs
            is RadioTarget.Replace -> (queueManager.peek(target.queueId) ?: return).queue.account?.let(::AccountId) ?: accountContext.lastUsedYandex()
        }
        // A radio is Yandex's: it starts on a Yandex account or not at all, never on one put in its place (D84, D101)
        if (owner?.provider != org.tegro.yamp.domain.account.Provider.YANDEX) return
        if (refuses(owner, seed.title)) return
        val left = active
        val current = currentTrackNow()
        // The sounding track keeps its place only when its present source may play: a refused one that was paused is
        // started afresh by the radio's own account instead of resumed under it
        val playsOn = liveStation.value == null && track != null && current?.idString == track.idString && !plusGate.blocks(gateAccount())
        dropRadioSource()
        val name = context.getString(R.string.radio_queue_name, seed.title)
        val radioQueue = queueManager.startRadio(target, seed.ref.value, name, keepHistory, listOfNotNull(track), account = owner.value)
        if (left?.queue?.id != radioQueue.id) {
            queueManager.switchTo(radioQueue.id, progress.value.takeIf { left != null && liveStation.value == null })
        }
        showMessage(context.getString(R.string.radio_started, seed.title))
        val first = active?.entries?.firstOrNull()
        when {
            first != null && playsOn -> {
                queueManager.moveCursor(first.entryId, progress.value)
                dropNext()
                fetchRadio()
            }
            first != null -> startEntry(first.entryId, crossfade = true, startPositionMs = 0L)
            else -> awaitFirstRadioBatch(radioQueue.id)
        }
    }

    /** An album or artist radio starts empty: the loading state until its first batch, which then plays. */
    private fun awaitFirstRadioBatch(queueId: Long) {
        val request = ++startRequestId
        currentPlayJob?.cancel()
        playerRepository.stop()
        leaveStation()
        _isStarting.value = true
        fetchRadio { _ ->
            if (request != startRequestId) return@fetchRadio
            queueOp {
                if (request != startRequestId) return@queueOp
                val first = active?.takeIf { it.queue.id == queueId }?.entries?.firstOrNull()
                if (first != null) {
                    startEntry(first.entryId, crossfade = true, startPositionMs = 0L)
                } else {
                    _isStarting.value = false
                    showMessage(context.getString(R.string.msg_radio_load_failed))
                }
            }
        }
    }

    /** Keep on or off for a radio (D52): the flag only, the trim follows at the next refill. */
    fun setKeepHistory(queueId: Long, on: Boolean) = queueOp { queueManager.setKeepHistory(queueId, on) }

    // endregion

    fun setSleepTimer(minutes: Int) = sleep.start(minutes)

    fun setSleepAtEndOfTrack() {
        sleep.atEndOfTrack()
        // A next track already readied would play on (gapless, F4) before the timer stops: it goes
        dropNext()
    }

    fun cancelSleepTimer() = sleep.cancel()

    /** "Without explicit lyrics": such tracks are passed over on the way; a track the user picks still plays. */
    private fun skippedOnTheWay(track: Track): Boolean = skipExplicit.value && track.isExplicit || onAbsentVolume(track)

    /**
     * A local track whose volume is not mounted (D96): passed over during playback at once — no slowness wait, it is
     * not the network (docs/phase-4d-local-files.md §4).
     */
    private fun onAbsentVolume(track: Track): Boolean = track.ref.service == org.tegro.yamp.domain.account.Provider.LOCAL && !localPlayback.isAvailable(track.ref)

    /**
     * The entry the restored session's cursor is on, until another entry starts: if it is a local track on a volume
     * not mounted yet (a cold boot with the stick mounting late), Play waits for the volume instead of skipping (§4).
     */
    private var restoredEntryId: Long? = null

    /** The local track Play is waiting for: its volume mounts → it plays from the saved position. */
    private var waitingForVolume: TrackRef? = null

    /** Local tracks in a row that failed though their volume is there (no access, a broken file): no endless skips. */
    private var localFailuresInARow = 0

    private fun onTrackEnded() {
        // With crossfade the end is announced a few seconds early: the timer fades out over that tail
        if (sleep.takeEndOfTrack(org.tegro.yamp.data.repository.PlayerRepositoryImpl.CROSSFADE_DURATION_MS)) return
        playNext(isAuto = true)
    }

    fun persistNow() = queueOp { persistSession() }

    /**
     * Playback resumption (headset/Bluetooth Play or the system media card after the process died):
     * waits for the saved session, optionally starts it, and returns its metadata for the system UI.
     */
    suspend fun prepareResumption(startPlayback: Boolean): Pair<MediaItem, Long>? {
        sessionRestored.await()
        awaitGates()
        // No queue to resume (no station on air either): the most recent queue of a signed-in account is entered (§3.3)
        if (currentTrackNow() == null && active == null) {
            val entered = CompletableDeferred<Unit>()
            queueOp { try { enterWithoutQueueNow() } finally { entered.complete(Unit) } }
            entered.await()
        }
        val track = currentTrackNow() ?: return null
        // A headset, wheel, widget or Android Auto Play after power-on starts nothing for an account without Plus (D101)
        if (plusGate.blocks(gateAccount())) return null
        // ...nor for one that must sign in again, which the press is told (D126)
        if (signInRefuses(lockedFor(track), track.title)) return null
        if (startPlayback) {
            play()
            withTimeoutOrNull(RESUMPTION_START_TIMEOUT_MS) { playerRepository.isPlaying.first { it } }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artists.firstOrNull()?.name)
            .setArtworkUri(coverUrlFor(track)?.toUri())
            .build()
        val item = MediaItem.Builder()
            .setMediaId(track.idString)
            .setMediaMetadata(metadata)
            .build()
        return item to progress.value
    }

    // endregion

    // region Queue operations

    private fun queueOp(block: suspend () -> Unit) {
        queueOpResult(block)
    }

    /** [queueOp] that hands back what the operation answered, once it has run (after every one asked for before it). */
    private fun <T> queueOpResult(block: suspend () -> T): Deferred<T> {
        val previous = lastQueueOp
        val result = CompletableDeferred<T>()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            result.complete(block())
        }
        job.invokeOnCompletion { cause -> if (cause != null) result.completeExceptionally(cause) }
        lastQueueOp = job
        job.start()
        return result
    }

    /**
     * When the user picked the track the running operation starts (elapsedRealtime), or 0. A pick does not touch
     * the sounding track until the picked one is ready; then the old one fades out quickly and the pick starts at
     * once — no crossfade (2026-11-14: the automatic crossfade held the old track at full volume for seconds with
     * both players decoding, heard as a stutter on a slow head unit). Taken by the first start ([takePick]).
     */
    private var userPickAt = 0L

    /** The user's pick for the start about to happen, once; with nothing sounding there is nothing to keep. */
    private fun takePick(): Long = userPickAt.also { userPickAt = 0L }.takeIf { playerRepository.isPlaying.value } ?: 0L

    /** A start the user asked for by picking a track: see [userPickAt]. */
    private fun pickOp(title: String? = null, block: suspend () -> Unit) {
        val tapAt = android.os.SystemClock.elapsedRealtime()
        journal.record(PlaybackJournal.Kind.TAP, title, "pick")
        playOp {
            userPickAt = tapAt
            pickFromEntryId = active?.cursorEntry?.entryId
            try {
                block()
            } finally {
                userPickAt = 0L
            }
        }
    }

    /** The entry that played before a pick, to go back to if the pick never gets ready. */
    private var pickFromEntryId: Long? = null

    /** A pick failed in the engine, which plays the previous track on: the screen and the queue go back to it. */
    private suspend fun revertFailedPick() {
        val back = pickFromEntryId?.takeIf { id -> active?.entries?.any { it.entryId == id } == true }
        pickFromEntryId = null
        if (back != null) queueManager.moveCursor(back, progress.value)
        _isStarting.value = false
        showMessage(context.getString(R.string.msg_playback_failed))
    }

    /** A request to start something: a later one, or a pause, supersedes it before it runs. */
    private fun playOp(block: suspend () -> Unit) {
        askCounter++
        val request = ++startRequestId
        queueOp {
            // Returns at once unless an account's token is still being read
            signInGate.awaitReady()
            if (request == startRequestId) block()
        }
    }

    private fun isStillStreamed(track: Track, trackId: String?) =
        track.idString == trackId && !track.isRadio && streamingTrackId == trackId

    private fun isHeardStream(track: Track, trackId: String?) =
        streamingTrackId == trackId && !track.isRadio && heardTrack.isMidTrack(trackId)

    private fun currentTrackNow(): Track? = liveStation.value ?: active?.cursorTrack

    /** The track last, so whoever waits for it finds the source and the list already there. */
    private fun refreshDerivedState() {
        val queue = active
        val station = liveStation.value
        _currentSource.value = sourceOf(queue, station)
        _currentPlaylist.value = queue?.tracks.orEmpty()
        refreshPlayingAccount()
        _currentTrack.value = station ?: queue?.cursorTrack
    }

    private fun refreshPlayingAccount() {
        _playingAccount.value = playbackAccount
        _reactionTarget.value = reactionTargetNow()
    }

    private fun reactionTargetNow(): ReactionTarget? {
        liveStation.value?.let { return ReactionTarget(it.ref.value, it, playbackAccount) }
        val queue = active ?: return null
        val entry = queue.cursorEntry ?: return null
        val track = queue.cursorTrack ?: return null
        // Another entry, or the same track in another queue, is another target
        return ReactionTarget("${queue.queue.id}:${entry.entryId}:${track.ref.value}", track, playbackAccount)
    }

    private fun sourceOf(queue: ActiveQueue?, station: Track?): PlaylistSource {
        if (station != null) return PlaylistSource.RADIO
        if (queue == null || queue.cursorTrack == null) return PlaylistSource.NONE
        if (queue.queue.kind == QueueKind.WAVE) return PlaylistSource.VIBE
        // An own queue whose content did not come from one of the old sources (built with "Add to queue…") has
        // no source: the car lights no tile and shows the queue's name instead of "Liked"
        return PlaylistSource.entries.firstOrNull { it.name.equals(queue.queue.origin, ignoreCase = true) } ?: PlaylistSource.NONE
    }

    /** The wave owner's My Wave queue, created empty on first use; null while the wave has no owner (no Yandex account). */
    private suspend fun waveQueueId(): Long? = waveOwner?.let { queueManager.waveQueue(it.value, waveName).id }

    /** Replaces the active queue with [tracks] and plays [startId] (or the first); My Wave is never replaced. */
    private suspend fun playFromNow(tracks: List<Track>, origin: String?, startId: String?, crossfade: Boolean, startPositionMs: Long) {
        val left = active
        // Yandex tracks never go into a Jellyfin account's queue (D84): they go to the Yandex account's own queue ([yandexForNew])
        val foreign = jellyfinQueueAccount() != null && tracks.none { it.ref.provider.startsWith(JELLYFIN_PROVIDER) }
        val moves = left?.queue?.kind == QueueKind.WAVE || foreign
        // The Yandex account a moving list goes to: the wave's own, else the last used Yandex account's, never the
        // Jellyfin queue's account that [accountForNew] names
        val movesTo = yandexForNew?.value
        // Gate the queue that is about to be replaced, before anything is touched: when the list moves it goes to the
        // Yandex account's own queue (never another account's), otherwise it replaces the active queue
        val owner = (if (moves) movesTo else left?.queue?.account ?: accountForNew)?.let(::AccountId)
        // Sign-in covers every service; Plus is Yandex's alone
        if (signInRefuses(owner)) return
        if (tracks.firstOrNull()?.ref?.service == org.tegro.yamp.domain.account.Provider.YANDEX && refuses(owner)) return
        // The wave is not editable: the list goes to an empty own queue, or a new one; a queue with music is never taken
        val target = if (!moves) left?.queue?.id else movesTo?.let { emptyOwnQueue(AccountId(it)) }
        // Switch (or create), replace and cursor as one change (R2-13)
        val queue = queueManager.startList(
            target, tracks, origin, startId?.let { TrackRef.yandex(it) }, newName = mainName,
            account = if (moves) movesTo else accountForNew,
            leftPositionMs = progress.value.takeIf { liveStation.value == null }, shuffled = false, keepsCarMark = false
        )
        // As in [startListIn]
        followQueueAccount(queue.queue.account)
        val entry = queue.cursorEntry ?: return
        startEntry(entry.entryId, crossfade, startPositionMs)
    }

    /** Moves the cursor to [entryId] and starts its track: the one place a queue entry is played from. */
    private suspend fun startEntry(entryId: Long, crossfade: Boolean, startPositionMs: Long) {
        awaitGates()
        val request = ++startRequestId
        val pickAt = takePick()
        if (refuses(gateAccount(), active?.let { q -> q.tracks.getOrNull(q.indexOfEntry(entryId))?.title })) return
        waitingForConnection = false
        waitingForVolume = null
        if (entryId != restoredEntryId) restoredEntryId = null
        queueManager.moveCursor(entryId, startPositionMs)
        if (request != startRequestId) return // paused or superseded while the cursor was being written
        val queue = active ?: return
        val index = queue.indexOfEntry(entryId)
        val track = queue.tracks.getOrNull(index) ?: return
        leaveStation()
        restoredPositionMs.value = startPositionMs

        val trackId = track.idString
        recordTrackPlayed(track, queue.queue.account)
        noteInCache(track, played = true)
        // The next track is about to change: a write of another track stops; this one's may finish (D86)
        if (nextFetch.writingTrackId != trackId) nextFetch.cancel()
        setNext(NextTrack.None)

        val upcoming = queue.tracks.drop(index + 1).take(3).map { it.idString }
        // The Yandex link prefetch; a Jellyfin queue's links come from its own resolver (step 23)
        if (upcoming.isNotEmpty() && isYandex(playbackAccount)) preloadManager.preloadTracks(upcoming, playbackAccount)

        if (queue.queue.kind == QueueKind.WAVE) {
            // Continuous queue auto-refill: fewer than 20 tracks left in My Wave
            if (queue.size - index <= 20) wave.fetchMore()
            if (track.isStreamed) sendRotorFeedback(queue.queue.account, RotorFeedbackBody.TRACK_STARTED, track)
        } else {
            // The music went elsewhere: coming back to the wave starts its station again
            wave.leave()
        }
        if (queue.queue.kind == QueueKind.RADIO) {
            if (queue.size - index <= 20) fetchRadio()
            sendRadioFeedback("trackStarted", trackId)
        }

        resolveAndPlay(track, crossfade, startPositionMs, pickAt)
        queue.tracks.getOrNull(index + 1)?.let { prepareStandbyWhenSettled(it) }
    }

    private suspend fun playNextNow(isAuto: Boolean, tapAt: Long = 0L) {
        signInGate.awaitReady()
        // A refused skip changes nothing: no fade, no cleared player, no "loading"
        if (refuses(gateAccount(), currentTrackNow()?.title)) return
        val station = liveStation.value
        if (station != null) {
            if (!isAuto) playerRepository.fadeOutForSkip()
            stepRadioStation(station, +1)
            return
        }
        val queue = active
        if (queue == null) {
            resumeWithoutQueueNow()
            return
        }
        val current = queue.cursorTrack
        if (current == null) {
            val first = queue.entries.firstOrNull()
            when {
                first != null -> startEntry(first.entryId, crossfade = true, startPositionMs = 0L)
                queue.queue.kind == QueueKind.STATIC -> showMessage(context.getString(R.string.msg_queue_empty, queue.queue.name))
                else -> playAllLikedOfQueue()
            }
            return
        }
        // A manual skip to a warmed-up next track fades the old one out now and the next sounds at once (D36).
        // A next track still to load is a pick: the old one plays on until it is ready (2026-11-14), never
        // silence while it loads. Automatic transitions keep the user's crossfade.
        val pickAt = if (isAuto) 0L else (nextAdvance(queue, manual = true) as? Advance.To)
            ?.takeIf { playerRepository.isWarm(queue.tracks[it.index].idString) }
            ?.let { playerRepository.fadeOutForSkip(overlap = true); 0L } ?: tapAt
        if (pickAt > 0L) pickFromEntryId = queue.cursorEntry?.entryId
        userPickAt = pickAt
        if (returnFromOfflineMixNow()) return

        val currentId = current.idString
        if (queue.queue.kind == QueueKind.WAVE) {
            val playedSeconds = progress.value / 1000.0
            sendRotorFeedback(queue.queue.account, if (isAuto) RotorFeedbackBody.TRACK_FINISHED else RotorFeedbackBody.SKIP, current, playedSeconds)
        }
        if (queue.queue.kind == QueueKind.RADIO) sendRadioFeedback(if (isAuto) "trackFinished" else "skip", currentId, progress.value)

        when (val advance = nextAdvance(queue, manual = !isAuto)) {
            is Advance.To -> startEntry(queue.entries[advance.index].entryId, crossfade = true, startPositionMs = 0L)
            Advance.FetchMore -> {
                if (isOffline()) {
                    skipToNextOnDeviceNow(current)
                    return
                }
                // End of the wave or radio: fetch more instead of stopping; the batch joins the queue before this runs
                val request = ++startRequestId
                val afterFetch: (Boolean) -> Unit = afterFetch@{ _ ->
                    if (request != startRequestId) return@afterFetch
                    queueOp {
                        if (request != startRequestId) return@queueOp
                        val updated = active ?: return@queueOp
                        val following = nextAdvance(updated, manual = !isAuto) as? Advance.To
                        userPickAt = pickAt
                        if (queue.queue.kind == QueueKind.WAVE) {
                            // Nothing new came: the wave does not start over from its first track
                            when (val next = PlaybackQueue.afterWaveFetch(following?.index, updated.size)) {
                                is PlaybackQueue.AfterWaveFetch.Play ->
                                    startEntry(updated.entries[next.index].entryId, crossfade = true, startPositionMs = 0L)
                                PlaybackQueue.AfterWaveFetch.Stuck -> onWaveStuck()
                                PlaybackQueue.AfterWaveFetch.Nothing -> playAllLikedOfQueue()
                            }
                        } else {
                            // A radio keeps its entries: with nothing new it goes on from its first one
                            val index = following?.index ?: if (updated.entries.isEmpty()) null else 0
                            if (index != null) {
                                startEntry(updated.entries[index].entryId, crossfade = true, startPositionMs = 0L)
                            } else {
                                playAllLikedOfQueue()
                            }
                        }
                        userPickAt = 0L
                    }
                }
                if (queue.queue.kind == QueueKind.RADIO) fetchRadio(afterFetch) else wave.fetchMore(afterFetch)
            }
            Advance.End -> {
                // Repeat off: the queue ends here, the track stays on screen and Play starts it over
                _isStarting.value = false
                playerRepository.stop()
                restoredPositionMs.value = 0L
                // What is left is on a volume that is not connected (D96): say so rather than end in silence
                if (queue.tracks.drop(queue.cursorIndex + 1).any(::onAbsentVolume)) showMessage(context.getString(R.string.local_all_unavailable))
            }
        }
    }

    private fun nextAdvance(queue: ActiveQueue, manual: Boolean): Advance =
        QueuePolicy.next(queue.cursorIndex, queue.size, queue.queue.kind, queue.queue.repeat, manual) { skippedOnTheWay(queue.tracks[it]) }

    private suspend fun playPrevNow(alwaysPrevious: Boolean = false) {
        signInGate.awaitReady()
        if (refuses(gateAccount(), currentTrackNow()?.title)) return
        val station = liveStation.value
        if (station != null) {
            playerRepository.fadeOutForSkip()
            stepRadioStation(station, -1)
            return
        }
        val queue = active ?: return
        if (queue.cursorTrack == null) return
        // Apple Music behaviour: "previous" after three seconds of playback restarts the current track
        val prevIndex = if (!alwaysPrevious && progress.value > PlaybackQueue.RESTART_ON_PREV_THRESHOLD_MS) null
        else QueuePolicy.previous(queue.cursorIndex) { skippedOnTheWay(queue.tracks[it]) }
        if (prevIndex == null) {
            seekTo(0)
        } else {
            playerRepository.fadeOutForSkip(overlap = true)
            startEntry(queue.entries[prevIndex].entryId, crossfade = true, startPositionMs = 0L)
        }
    }

    /** My Wave = the account's WAVE queue: switched to, continued after its cursor, fetched when empty. */
    private suspend fun playMyVibeNow() {
        val owner = waveOwner ?: return
        if (refuses(owner, "My Wave")) return
        if (isOffline()) {
            playOfflineMixNow(ReturnPoint(null, null, wave = true))
            return
        }
        val waveId = waveQueueId() ?: return
        if (active?.queue?.id != waveId) {
            queueManager.switchTo(waveId, progress.value.takeIf { active != null && liveStation.value == null })
            active?.let { followWaveStation(it) }
        }
        var queue = active ?: return
        if (queue.entries.isEmpty() && wave.tracks.value.isNotEmpty()) {
            // The wave's saved list (the preview) becomes the queue's content
            queueManager.appendFetched(waveId, wave.tracks.value.map { it.toTrack() })
            queue = active ?: return
        }
        val after = queue.entries.drop(queue.cursorIndex + 1)
        val start = after.firstOrNull { it.ref.id !in recentPlayedTrackIds } ?: after.firstOrNull() ?: queue.cursorEntry
        if (start != null) {
            startEntry(start.entryId, crossfade = true, startPositionMs = 0L)
            if (queue.size - queue.indexOfEntry(start.entryId) < 30) wave.fetchMore()
            return
        }

        // Nothing cached yet (first launch): show the loading state and start once tracks arrive.
        val request = ++startRequestId
        _isStarting.value = true
        wave.fetchMore { _ ->
            if (request != startRequestId) return@fetchMore
            queueOp {
                if (request != startRequestId) return@queueOp
                val next = wave.firstUnheard()
                val first = active?.takeIf { it.queue.id == waveId }?.entries?.firstOrNull()
                when {
                    // Tracks there, all heard lately, and nothing new came: not the same ones again
                    next == null && wave.tracks.value.isNotEmpty() -> onWaveStuck()
                    first != null -> startEntry(first.entryId, crossfade = true, startPositionMs = 0L)
                    else -> {
                        _isStarting.value = false
                        showMessage(context.getString(R.string.msg_wave_load_failed))
                    }
                }
            }
        }
    }

    private suspend fun playWaveFromNow(trackId: String) {
        // The wave page shows the owner's wave: a tap on its shelf plays that one
        if (refuses(waveOwner ?: return, "My Wave")) return
        val waveId = waveQueueId() ?: return
        if (active?.queue?.id != waveId) {
            queueManager.switchTo(waveId, progress.value.takeIf { active != null && liveStation.value == null })
            active?.let { followWaveStation(it) }
        }
        var queue = active ?: return
        var entry = queue.entries.drop(queue.cursorIndex + 1).firstOrNull { it.ref.id == trackId }
        if (entry == null) {
            // The preview's tracks join the queue, so the one tapped is there to play
            queueManager.appendFetched(waveId, wave.tracks.value.map { it.toTrack() })
            queue = active ?: return
            entry = queue.entries.drop(queue.cursorIndex + 1).firstOrNull { it.ref.id == trackId }
                ?: queue.entries.firstOrNull { it.ref.id == trackId }
        }
        if (entry != null) startEntry(entry.entryId, crossfade = true, startPositionMs = 0L) else playMyVibeNow()
    }

    /** The wave's station follows a WAVE queue: with a seed it is a wave by that track, otherwise My Wave. */
    private suspend fun followWaveStation(queue: ActiveQueue) {
        if (queue.queue.kind != QueueKind.WAVE) return
        // A wave queue is its own account's (D57): that account owns the wave state from here, whether or not the queue
        // flow has been seen yet
        accountContext.signedIn(queue.queue.account)?.let { adoptWaveOwner(it) }
        val owner = waveOwner ?: return
        val seed = queue.queue.seed
        val station = if (seed != null) WaveQueue.trackStation(seed) else WaveQueue.MY_WAVE
        if (wave.station != station) {
            wave.switchTo(station, if (seed != null) queue.tracks.drop(queue.cursorIndex + 1).toYandexTracks() else cacheManager.loadWaveQueue(owner.value))
            _waveTuning.value = WaveTuning()
            loadWaveTuning()
        }
        setWaveSeed(seed?.let { id -> queue.tracks.firstOrNull { it.idString == id } })
    }

    private fun leaveStation() {
        if (liveStation.value == null) return
        liveStation.value = null
        scope.launch { cacheDao.deleteValue(CacheDatabase.SHARED, LIVE_STATION) }
    }

    // endregion

    private fun resolveAndPlay(track: Track, crossfade: Boolean, startPositionMs: Long, pickAt: Long = 0L) {
        if (refuses(gateAccount(), track.title) || signInRefuses(lockedFor(track), track.title)) return
        // What the previous provider's server answered says nothing about this one (2026-12-04)
        if (track.ref.provider != linkProvider) {
            linkProvider = track.ref.provider
            updateLink { onProviderChanged() }
        }
        currentPlayJob?.cancel()
        // Its first wait for data is its start, not a stop mid-track
        heardTrack.onStart()
        link.onStallForgotten()
        playerRepository.noteStartRequested()
        val trackId = track.idString
        val title = track.title
        val artist = track.artists.firstOrNull()?.name
        val coverUrl = coverUrlFor(track)
        // For the diagnostic log's START / TIMING lines: the account this track is resolved under (null: none)
        journal.trace.resolved(trackId, playbackAccount)
        _isStarting.value = true
        _streamQuality.value = null

        if (track.isRadio) {
            val station = stationFor(trackId)
            if (station == null) {
                _isStarting.value = false
                return
            }
            playerRepository.playTrack(trackId, ResolvedStream(station.streamUrl), title, artist, coverUrl, crossfade, 0L, pickAt)
            return
        }

        val ref = track.ref
        // A file on the device: no network, no copies, no road plan (docs/phase-4d-local-files.md §9)
        if (ref.service == org.tegro.yamp.domain.account.Provider.LOCAL) {
            playLocal(track, crossfade, startPositionMs, pickAt)
            return
        }
        // A download plays first, whatever the link: the resolver hands the file (a track is never cached and downloaded)
        if (preloadManager.hasPlayableCopy(trackId, playbackAccount)) {
            publishQuality(trackId)
            streamingTrackId = null
            streamingHost = null
            playingCopyId = null
            playingStreamKey = null
            // The resolver hands the copy (a disk check, off the main thread); a copy gone since (the card was
            // taken out) gives the stream instead of a failure (upstream Н2)
            currentPlayJob = scope.launch {
                val stream = streams.forAccount(playbackAccount).resolve(ref).getOrNull()
                playerRepository.playTrack(trackId, stream, title, artist, coverUrl, crossfade, startPositionMs, pickAt)
            }
            return
        }
        // Offline, or on a weak link that may not try the stream, a track whose bytes are all in the cache plays from there
        val origin = RoadPlan.originFor(currentLink(), link.mayTryStream(), fullyCached(track))
        // A user's Play or pick is the check itself (2026-12-04): with the phone online, a stale "server unreachable"
        // never sends the music to the offline mix — the request runs and tells (success → the provider is back).
        val userAsked = pickAt > 0L && networkMonitor.isCurrentlyConnected()
        when {
            origin == TrackOrigin.COPY -> {
                playFromCache(track, crossfade, startPositionMs, pickAt)
                return
            }
            origin == TrackOrigin.UNAVAILABLE && !userAsked -> {
                _isStarting.value = false
                queueOp { skipToNextOnDeviceNow(track) }
                return
            }
            else -> Unit
        }

        // Instant start when the URL is already resolved
        val account = playbackAccount
        val fast = streams.forAccount(account).cached(ref)
        if (fast != null) {
            playStreamOrEqualCopy(track, fast, crossfade, startPositionMs, pickAt)
            return
        }

        // The engine's standby already holds this track (the link cache may have dropped it since): no link to
        // fetch, it starts at once — a skip already faded the old track out for it (2026-11-15: "skip→request
        // 1257 ms" was this fetch, heard as silence)
        if (playerRepository.isWarm(trackId)) {
            onDiskTrackId.value = trackId.takeIf { it == lastOnDiskId }
            publishQuality(trackId)
            streamingTrackId = trackId
            // The warm standby's link is the engine's: its host is not known here
            streamingHost = null
            playingCopyId = null
            playingStreamKey = standbyStreamKey?.takeIf { it.first == trackId }?.second
            playerRepository.playTrack(trackId, null, title, artist, coverUrl, crossfade, startPositionMs, pickAt)
            return
        }

        currentPlayJob = scope.launch {
            val stream = streams.forAccount(account).resolve(ref).getOrNull()
                ?: run {
                    delay(URL_RETRY_DELAY_MS)
                    streams.forAccount(account).resolve(ref).getOrNull()
                }
            if (stream != null) {
                unresolved.onResolved()
                playStreamOrEqualCopy(track, stream, crossfade, startPositionMs, pickAt)
            } else {
                Log.e(TAG, "Failed to resolve mp3 URL for track ${org.tegro.yamp.data.diagnostics.logId(trackId)}")
                // The server answers and only this track has no link: the track's trouble, the link stays as it is;
                // several different tracks without a link in a row are the link's (R7)
                val markedUnavailable = !track.available
                val verdict = unresolved.onFailed(trackId, serverAnswersNow(), markedUnavailable)
                if (verdict == UnresolvedTracks.Verdict.LINK) reportTrouble(LinkReason.REQUEST_FAILED)
                if (currentTrackNow()?.idString != trackId) return@launch
                // Moved on, or the track already plays from its copy: this answer is late and changes nothing
                if (playingCopyId == trackId) return@launch
                // A pick whose link never came: the engine was not touched, the previous track plays on
                val reason = when {
                    pickAt > 0L && playerRepository.isPlaying.value -> PlaybackFailure.PICK_FAILED
                    verdict == UnresolvedTracks.Verdict.TRACK && markedUnavailable -> TRACK_UNAVAILABLE
                    else -> URL_RESOLVE
                }
                onPlaybackFailure(PlaybackFailure(trackId, startPositionMs, reason))
            }
        }
    }

    /** A local track: its file's uri at once when the index is in memory, else after one read of it. */
    private fun playLocal(track: Track, crossfade: Boolean, startPositionMs: Long, pickAt: Long) {
        val resolver = streams.forAccount(playbackAccount)
        resolver.cached(track.ref)?.let { stream ->
            localStarted(track)
            playStreamOrEqualCopy(track, stream, crossfade, startPositionMs, pickAt)
            return
        }
        val trackId = track.idString
        currentPlayJob = scope.launch {
            val result = resolver.resolve(track.ref)
            if (currentTrackNow()?.idString != trackId) return@launch
            when (result) {
                is org.tegro.yamp.domain.provider.Outcome.Ok -> {
                    localStarted(track)
                    playStreamOrEqualCopy(track, result.value, crossfade, startPositionMs, pickAt)
                }
                is org.tegro.yamp.domain.provider.Outcome.Err -> onLocalUnavailable(track, result.error, startPositionMs)
            }
        }
    }

    private fun localStarted(track: Track) {
        waitingForVolume = null
        if (active?.cursorEntry?.entryId == restoredEntryId) restoredEntryId = null
        if (localPlayback.isAvailable(track.ref)) localFailuresInARow = 0
    }

    /**
     * A local track can't play (§4): on a volume not mounted yet at restore, Play waits for it (cursor unchanged);
     * otherwise it is passed over at once — the next playable entry starts, or, with none, playback pauses with the
     * message (no skip loop).
     */
    private fun onLocalUnavailable(track: Track, error: org.tegro.yamp.domain.provider.ProviderError, positionMs: Long) {
        _isStarting.value = false
        val absent = (error as? org.tegro.yamp.domain.provider.ProviderError.Unavailable)?.reason == org.tegro.yamp.data.provider.local.LocalStreamResolver.REASON_VOLUME ||
            !localPlayback.isAvailable(track.ref)
        val volume = localPlayback.volumeName(track.ref).orEmpty()
        if (absent && restoredEntryId != null && active?.cursorEntry?.entryId == restoredEntryId) {
            waitingForVolume = track.ref
            restoredPositionMs.value = positionMs
            journal.record(PlaybackJournal.Kind.PAUSE, track.title, "waiting for the volume $volume")
            showMessage(context.getString(R.string.local_waiting_for, volume))
            return
        }
        val reason = (error as? org.tegro.yamp.domain.provider.ProviderError.Unavailable)?.reason ?: error.javaClass.simpleName
        journal.record(PlaybackJournal.Kind.ERROR, track.title, "local file unavailable ($reason${if (absent) ", $volume" else ""}) → skip")
        if (!absent) localFailuresInARow++
        queueOp { skipUnavailableLocalNow(track) }
    }

    /** The next entry that can play after [from]; none (or every one failing in turn) → pause with the message. */
    private suspend fun skipUnavailableLocalNow(from: Track) {
        val queue = active ?: return
        if (queue.cursorTrack?.ref != from.ref) return
        val next = nextAdvance(queue, manual = true) as? Advance.To
        if (next == null || next.index == queue.cursorIndex || localFailuresInARow >= queue.size) {
            localFailuresInARow = 0
            _isStarting.value = false
            playerRepository.pause()
            journal.record(PlaybackJournal.Kind.PAUSE, from.title, "no local track can play")
            showMessage(context.getString(R.string.local_all_unavailable))
            return
        }
        startEntry(queue.entries[next.index].entryId, crossfade = true, startPositionMs = 0L)
    }

    /** A volume came or went: the track Play waits for plays now that its volume is mounted. */
    private fun onVolumesChanged() {
        val waiting = waitingForVolume ?: return
        val current = currentTrackNow() ?: return
        if (current.ref != waiting) {
            waitingForVolume = null
            return
        }
        if (!localPlayback.isAvailable(waiting)) return
        waitingForVolume = null
        journal.record(PlaybackJournal.Kind.TAP, current.title, "volume mounted → play")
        playerRepository.riseOnNextStart()
        resolveAndPlay(current, crossfade = false, startPositionMs = restoredPositionMs.value)
    }

    /**
     * A sound choice changed, the global one or any account's. Links and the warmed-up next track came from the old mode. A
     * FLAC track playing in silence is the reason for the switch, so it goes on from the same second at once when the
     * **playing** account now gets compatible sound; anything else plays on, and the next tracks follow the new mode.
     */
    fun onSoundModeChanged() {
        val track = currentTrackNow()?.takeIf { !it.isRadio }
        val id = track?.idString
        val playingFlac = id != null && playingCopyId != id && if (streamingTrackId == id) {
            preloadManager.qualityOf(id, track?.let(::accountOf))?.isLossless == true
        } else {
            downloadManager.downloadedQuality(id)?.isLossless == true
        }
        preloadManager.clearCache()
        dropNext()
        if (track == null || !playingFlac || !soundCompatible(accountOf(track))) return
        if (isPlaying.value) {
            resolveAndPlay(track, crossfade = false, startPositionMs = progress.value)
        } else {
            // On pause: Play starts it again from here
            restoredPositionMs.value = progress.value
            playerRepository.stop()
        }
    }

    /**
     * [account]'s own sound choice changed (Settings → Accounts). Only the playing account's links and warmed-up next track came
     * from the old mode: another account's edit leaves them alone. The global switch calls [onSoundModeChanged] directly.
     */
    fun onAccountSoundChanged(account: AccountId) {
        if (account == playingAccount) onSoundModeChanged()
    }

    /**
     * The stream, unless the cache holds a complete copy of another key that is as good or better: then it starts from
     * there at once and costs no traffic. A complete copy of the stream's own key needs nothing: the player reads it from
     * disk (route 1 of [StreamCache]); a worse copy is no reason to skip the stream, which replaces it once complete.
     */
    private fun playStreamOrEqualCopy(track: Track, stream: ResolvedStream, crossfade: Boolean, startPositionMs: Long, pickAt: Long) {
        val trackId = track.idString
        val key = stream.cacheKey.takeIf { !stream.localFile }
        val parsed = key?.let(CacheQuality::parse)
        val copy = parsed?.let { playbackCache.bestComplete(it.account, it.trackId, it.quality, soundCompatible(accountOf(track))) }
        if (copy != null && copy.key != key) {
            playCached(track, copy, crossfade, startPositionMs, pickAt) { startStream(track, stream, crossfade, startPositionMs, pickAt) }
            return
        }
        startStream(track, stream, crossfade, startPositionMs, pickAt)
    }

    private fun startStream(track: Track, stream: ResolvedStream, crossfade: Boolean, startPositionMs: Long, pickAt: Long) {
        val trackId = track.idString
        onDiskTrackId.value = trackId.takeIf { stream.localFile || it == lastOnDiskId }
        publishQuality(trackId)
        // Another provider's stream says its own quality when it knows it (Jellyfin: never, the server picks per file)
        if (!isYandex(playbackAccount)) {
            _streamQuality.value = stream.quality?.let { context.getString(R.string.quality_stream, it.codec.uppercase(), it.bitrateKbps) }
        }
        streamingTrackId = trackId
        streamingHost = streamHostOf(stream.uri)
        playingCopyId = null
        playingStreamKey = stream.cacheKey.takeIf { !stream.localFile }
        playerRepository.playTrack(trackId, stream.copy(durationMs = track.durationMs), track.title, track.artists.firstOrNull()?.name, coverUrlFor(track), crossfade, startPositionMs, pickAt)
    }

    /** The host of a stream's link; null for a file on the device (a copy, a local track), which has no server. */
    private fun streamHostOf(uri: String): String? = uri.toUri().let {
        if (it.scheme == "http" || it.scheme == "https") it.host else null
    }

    /** [track] from its complete copy in the cache, whatever its quality; none (it went since) → the next track on the device. */
    private fun playFromCache(track: Track, crossfade: Boolean, startPositionMs: Long, pickAt: Long = 0L) {
        val account = accountOf(track)
        val copy = playbackCache.bestComplete(account?.value, track.idString, null, soundCompatible(account))
        if (copy == null) {
            _isStarting.value = false
            queueOp { skipToNextOnDeviceNow(track) }
            return
        }
        playCached(track, copy, crossfade, startPositionMs, pickAt)
    }

    /**
     * Plays [copy], the track's one complete entry, from the cache at [startPositionMs]: its own stream and key, so the
     * player reads only the disk and never the link kept with it. The stream is in memory in the same run; after a
     * restart it is read from the cache's database off the main thread, or rebuilt by the account's resolver (see
     * [streamOfCopy]). With no stream to go by the entry goes and [otherwise] runs (the
     * next track on the device, unless the caller has a stream of its own to fall back on).
     */
    private fun playCached(
        track: Track,
        copy: CachedTrack,
        crossfade: Boolean,
        startPositionMs: Long,
        pickAt: Long = 0L,
        otherwise: () -> Unit = {
            _isStarting.value = false
            queueOp { skipToNextOnDeviceNow(track) }
        }
    ) {
        currentPlayJob?.cancel()
        val remembered = playbackCache.rememberedStream(copy.key)
        if (remembered != null) {
            startCached(track, copy, remembered, crossfade, startPositionMs, pickAt)
            return
        }
        _isStarting.value = true
        currentPlayJob = scope.launch {
            val stored = streamOfCopy(track, copy)
            if (currentTrackNow()?.idString != track.idString) return@launch
            if (stored == null) {
                playbackCache.remove(copy.key)
                otherwise()
            } else {
                startCached(track, copy, stored, crossfade, startPositionMs, pickAt)
            }
        }
    }

    private fun startCached(track: Track, copy: CachedTrack, stream: ResolvedStream, crossfade: Boolean, startPositionMs: Long, pickAt: Long) {
        val trackId = track.idString
        onDiskTrackId.value = trackId
        _isStarting.value = true
        _streamQuality.value = stream.quality?.let {
            if (it.codec.startsWith("flac", ignoreCase = true)) "FLAC · LOSSLESS" else context.getString(R.string.quality_stream, it.codec.uppercase(), it.bitrateKbps)
        }
        streamingTrackId = null
        streamingHost = null
        playingCopyId = trackId
        playingCopyKey = copy.key
        playingStreamKey = copy.key
        if (isOffline()) journal.record(PlaybackJournal.Kind.CACHE, track.title, "offline start, track ${org.tegro.yamp.data.diagnostics.logId(trackId)}")
        playerRepository.playTrack(trackId, stream.copy(durationMs = track.durationMs), track.title, track.artists.firstOrNull()?.name, coverUrlFor(track), crossfade, startPositionMs, pickAt)
    }

    /** The music has stood still long enough to matter: go on from the copy if there is one, and find out why. */
    private fun onStreamStalled(track: Track) {
        // The wait before a track first sounds is its start, not a stop mid-track: a crossfade's hold or a
        // just-picked track must not make a good link look weak (upstream 1.14.9). The copy below is still worth it.
        if (heardTrack.isMidTrack(track.idString)) {
            // In its own job: the music coming back ends the watchdog, and the music must not wait for the check
            val host = streamingHost
            scope.launch { reportTrouble(LinkReason.STREAM_STALLED, host) }
        }
        // A converted stream only waits for its download (D91): a copy or a reopen would restart the track
        if (streams.forAccount(playbackAccount).cached(track.ref)?.progressive == true) return
        val trackId = track.idString
        val account = accountOf(track)
        val copy = playbackCache.bestComplete(account?.value, trackId, null, soundCompatible(account)) ?: return
        // The key it plays is complete: it reads from disk already, a reopen would only restart it (key not known: the same)
        if (copy.key == playingStreamKey || playingStreamKey == null) return
        val position = if (playerRepository.currentTrackId.value == trackId) progress.value else restoredPositionMs.value
        playCached(track, copy, crossfade = false, startPositionMs = position)
    }

    /**
     * Stops in the middle of a track tell an uneven link: one longer than [LinkTracker.LONG_STALL_MS], or two of at
     * least [LinkTracker.COUNTED_STALL_MS] within [LinkTracker.STALL_WINDOW_MS]. Shorter waits — a refill after a
     * pause or a seek — say nothing of the link, and neither does the wait before a track first sounds: counting
     * them marked a perfect Wi-Fi "uneven" and sent the music to the copies (upstream 1.14.10). Pure counting is in
     * [LinkTracker]; this only feeds it what the player does.
     */
    private fun watchTheStalls() {
        var stalledTrackId: String? = null
        playerRepository.isBuffering.onEach { buffering ->
            stallLastedJob?.cancel()
            if (buffering) {
                val track = currentTrackNow()
                val trackId = track?.idString
                // A copy, a local file or a station is not the link; a track not heard yet is starting, not stopping
                if (track == null || !isHeardStream(track, trackId)) {
                    stalledTrackId = null
                    link.onStallForgotten()
                    return@onEach
                }
                stalledTrackId = trackId
                link.onStall()
                stallLastedJob = scope.launch {
                    delay(LinkTracker.LONG_STALL_MS)
                    if (playerRepository.isBuffering.value && link.onStallLasted()) onUnevenLink()
                }
            } else {
                val stalled = stalledTrackId
                stalledTrackId = null
                if (stalled == null || currentTrackNow()?.idString != stalled) link.onStallForgotten()
                else link.onStallOver()
                if (link.unevenByLastStop) onUnevenLink()
            }
        }.launchIn(scope)
    }

    /** The music waited for data mid-track often enough to tell: the link is weak, and the copies follow it. */
    private fun onUnevenLink() {
        // In its own job: the music goes on meanwhile, and the check must not keep it waiting
        val host = streamingHost
        scope.launch { reportTrouble(LinkReason.STREAM_STALLED, host) }
    }

    /** Is the server there at all? A short check, with no data to speak of: it tells a weak link from no link. */
    private suspend fun reportTrouble(reason: LinkReason = LinkReason.STREAM_STALLED, streamHost: String? = null) {
        val reachable = serverAnswersNow()
        // The service answers and the server the streams come from does not: a network letting only some addresses
        // through. The music goes on from the device; this is not a plain weak link (upstream 1.14.12)
        val streamsBlocked = reachable && streamHost != null && !streamServerAnswers(streamHost)
        blockedStreamHost = streamHost.takeIf { streamsBlocked }
        when {
            streamsBlocked -> updateLink(LinkReason.STREAMS_BLOCKED) { onStreamsBlocked() }
            reachable -> updateLink(reason) { onTrouble(reachable) }
            else -> updateLink(LinkReason.SERVER_SILENT) { onTrouble(reachable = false) }
        }
    }

    /**
     * The server of the queue's own provider answers: Yandex's service, the Jellyfin server the streams came from, or
     * — for a local queue — nothing to ask. Asking Yandex about a Jellyfin queue is what kept the app "offline" for
     * hours on a network where only Yandex was unreachable (2026-12-04).
     */
    private suspend fun providerAnswers(timeoutMs: Int = SERVER_CHECK_TIMEOUT_MS): Boolean =
        when (playbackAccount?.provider) {
            org.tegro.yamp.domain.account.Provider.LOCAL -> true
            org.tegro.yamp.domain.account.Provider.JELLYFIN -> {
                val host = blockedStreamHost ?: streamingHost
                host == null || networkMonitor.isReachable(host, timeoutMs)
            }
            else -> networkMonitor.isYandexReachable(timeoutMs)
        }

    /** Connected, and the provider's server answers (a second try: one connection can fail on a slow, busy link). */
    private suspend fun serverAnswersNow(): Boolean = networkMonitor.isCurrentlyConnected() &&
        (providerAnswers() || providerAnswers())

    /** The link is back: connected, the provider's server answers, and a stream host found silent answers too. */
    private suspend fun serverAnswersAgain(): Boolean {
        val blocked = blockedStreamHost
        return networkMonitor.isCurrentlyConnected() && providerAnswers() &&
            (blocked == null || streamServerAnswers(blocked))
    }

    /** The server the streams come from answers at all (twice, as for the service). */
    private suspend fun streamServerAnswers(host: String): Boolean =
        networkMonitor.isReachable(host, SERVER_CHECK_TIMEOUT_MS) || networkMonitor.isReachable(host, SERVER_CHECK_TIMEOUT_MS)

    private fun updateLink(reason: LinkReason? = null, change: LinkTracker.() -> Unit) {
        val before = link.state
        link.change()
        _linkState.value = link.state
        journal.trace.link = link.state.name
        if (link.state != before) {
            val why = link.lastReason?.name
            diagnosticLog.event("LINK", "${before.name} → ${link.state.name}${why?.let { " ($it)" } ?: ""}")
            // A change with a reason in hand is worth the journal: a report can tell the link from the track
            if (reason != null) journal.record(PlaybackJournal.Kind.LINK, detail = "${before.name} → ${link.state.name}${why?.let { ": $it" } ?: ""}")
        }
    }

    /** The system's word on the network, the check of the server while it is out of reach, and coming back. */
    private fun watchTheLink() {
        networkMonitor.isConnectedFlow.onEach { present ->
            _networkPresent.value = present
            updateLink { onNetwork(present) }
        }.launchIn(scope)
        scope.launch {
            _linkState.collectLatest { state ->
                if (state == LinkState.GOOD && waitingForConnection) {
                    waitingForConnection = false
                    play()
                }
                while (state == LinkState.NONE) {
                    delay(SERVER_CHECK_INTERVAL_MS)
                    // A stream host found silent must answer too: the service alone is not the music
                    if (serverAnswersAgain()) {
                        blockedStreamHost = null
                        // Only the provider's reachability: presence has one owner, the connectivity monitor
                        updateLink(LinkReason.SERVER_ANSWERED) { onServerReachable() }
                    }
                }
            }
        }
    }

    /** The connection is good again: the music left for a mix of what is on the device goes back. */
    private suspend fun returnFromOfflineMixNow(): Boolean {
        val point = returnPoint ?: return false
        // A link that answers is not yet a stream that carries data, so a return is a trial — also on a weak link,
        // which only streamed audio clears: stuck in the mix otherwise. Not too soon after a failed return
        if (currentLink() == LinkState.NONE || !streamReturn.mayTry()) return false
        if (point.wave) {
            // Back to the wave only with something new in it; otherwise it is asked again and the mix plays on
            if (wave.firstUnheard() == null) {
                wave.fetchMore()
                return false
            }
            returnPoint = null
            playMyVibeNow()
            startReturnTrial(point)
            return true
        }
        returnPoint = null
        val queueId = point.queueId ?: return false
        if (queueManager.queues.value.none { it.queue.id == queueId }) return false // deleted meanwhile
        queueManager.switchTo(queueId, null)
        val queue = active ?: return false
        val index = point.leftEntryId?.let { queue.indexOfEntry(it) } ?: -1
        val next = queue.entries.getOrNull(index + 1) ?: queue.entries.firstOrNull() ?: return false
        startEntry(next.entryId, crossfade = true, startPositionMs = 0L)
        startReturnTrial(point)
        return true
    }

    /**
     * The music went back to the streams: one that does not sound within [StreamReturn.TRIAL_MS] sends it back to the
     * device at once, and the next try waits longer. A failed return is a refusal, never a skip loop.
     */
    private fun startReturnTrial(point: ReturnPoint) {
        journal.record(PlaybackJournal.Kind.RETURN_TRY)
        val target = currentTrackNow()?.idString
        returnTrialTarget = target
        returnTrial?.cancel()
        returnTrial = scope.launch {
            // The clock starts once the old track is out of the way (a long fade-out is not the stream's silence)
            var deadline: Long? = null
            while (true) {
                delay(TRIAL_POLL_MS)
                val current = currentTrackNow() ?: return@launch
                // Moved on, back on the device already (a failure got there first), or paused: nothing to judge
                if (current.idString != target || returnPoint != null) return@launch
                if (!(playerRepository.isPlaying.value || _isStarting.value)) return@launch
                // The first sound ends the trial: a later stall is the usual recovery's business
                if (playerRepository.isPlaying.value && !isBuffering.value && playerRepository.soundingTrackId.value == current.idString) return@launch
                if (!current.isStreamed || playingCopyId == current.idString) return@launch
                val now = android.os.SystemClock.elapsedRealtime()
                if (playerRepository.inHandover) {
                    deadline = null
                    continue
                }
                val due = deadline ?: (now + StreamReturn.TRIAL_MS).also { deadline = it }
                if (now >= due) {
                    streamReturn.onStreamsFailed()
                    journal.record(PlaybackJournal.Kind.RETURN_FAILED, current.title, valueMs = streamReturn.nextTryInMs())
                    queueOp { playOfflineMixNow(point) }
                    return@launch
                }
            }
        }
    }

    /** What [account]'s offline mix plays: a complete cached track of its own that is named, or a download of its own. Memory only. */
    private fun deviceHasMusic(account: AccountId? = mixOwner()): Boolean = account != null &&
        (cachedMixTracks(account).isNotEmpty() || offlineDownloads.idsOf(account).any { preloadManager.hasPlayableCopy(it, account) })

    /** The complete tracks of [account]'s own cache that can be shown (a snapshot names them). Memory only. */
    private fun cachedMixTracks(account: AccountId): List<CachedTrack> =
        playbackCache.completeTracks(account.value, soundCompatible(account)).filter { it.snapshot != null }

    /** The account whose mix plays for the queue that is playing: its own account (a Jellyfin or Yandex queue's), else the last used Yandex account. */
    private fun mixOwner(): AccountId? = jellyfinQueueAccount() ?: yandexQueueAccount() ?: accountContext.lastUsedYandex()

    private fun upcomingTracks(): List<Track> = active?.let { it.tracks.drop(it.cursorIndex + 1) }.orEmpty()

    /**
     * First failure of a track: retry it once with a fresh URL from the same position (expired links
     * after a long pause). Repeated failure: skip. Several broken tracks in a row: stop and tell the user.
     */
    private fun onPlaybackFailure(reported: PlaybackFailure) {
        if (reported.reason == PlaybackFailure.NO_DATA) {
            // A start that brought no data (D67): pause, never go back or skip — the user sees why it stopped.
            // The engine only reports it for the transition it still runs, so it is never stale.
            pauseForNoData()
            return
        }
        val current = currentTrackNow() ?: return
        if (reported.trackId != current.idString) return // stale event from a track we already left
        if (current.ref.service == org.tegro.yamp.domain.account.Provider.LOCAL && reported.reason != PlaybackFailure.PICK_FAILED) {
            // A local file that stops playing: its volume went (the stick pulled out) or the file is broken — passed
            // over at once, never retried as a link (§4)
            journal.record(PlaybackJournal.Kind.ERROR, current.title, "${reported.reason} at ${reported.positionMs / 1000} s (local)")
            onLocalUnavailable(current, org.tegro.yamp.domain.provider.ProviderError.Unavailable(reported.reason), reported.positionMs)
            return
        }
        if (reported.reason == PlaybackFailure.PICK_FAILED) {
            journal.record(PlaybackJournal.Kind.ERROR, current.title, "pick failed, back to the previous track")
            queueOp { revertFailedPick() }
            return
        }

        val resolver = streams.forAccount(playbackAccount)
        resolver.invalidate(refOf(reported.trackId))
        // The provider reads the server's answer: a link to renew, a track that is gone, or a session that is dead
        val midTrack = if (current.isRadio) MidTrackAction.RESTART else resolver.midTrackAction(refOf(reported.trackId), reported.httpCode)
        if (midTrack == MidTrackAction.FATAL) {
            journal.record(PlaybackJournal.Kind.ERROR, current.title, "${reported.reason} at ${reported.positionMs / 1000} s, HTTP ${reported.httpCode} → FATAL, stopped")
            consecutiveFailedTracks = 0
            retriedTrackId = null
            _isStarting.value = false
            playerRepository.stop()
            // Keep the track on screen: Play tries it again once the account is fixed
            restoredPositionMs.value = reported.positionMs
            showMessage(context.getString(R.string.msg_playback_refused))
            return
        }
        // A track the provider says is gone gets no retry and its copy no blame, as the service's own mark (R7)
        val failure = if (midTrack == MidTrackAction.UNAVAILABLE) reported.copy(reason = TRACK_UNAVAILABLE) else reported
        if (failure.reason == STUCK_OUTPUT) {
            // The output stood still once in this run: nothing is readied beside the playing track any more
            earlyStandbyOff = true
            playerRepository.dropStandby()
        }
        // A copy that does not play is no use to anyone. No link for the stream is never the copy's fault: taking the
        // copy away for it skipped a track that was playing from its copy
        val copyFailed = playingCopyId == failure.trackId && failure.reason != URL_RESOLVE && failure.reason != TRACK_UNAVAILABLE
        if (copyFailed) {
            playingCopyId = null
            playingCopyKey?.let(playbackCache::remove)
            playingCopyKey = null
        }
        // The link, not the track: a network error on a stream the app plays (never a Jellyfin or local one)
        val networkFailure = PlaybackQueue.isNetworkFailure(failure.reason) && !copyFailed && current.isStreamed
        val action = PlaybackQueue.recoveryFor(
            offline = isOffline(),
            isRadio = current.isRadio,
            isDownloaded = preloadManager.hasPlayableCopy(current.idString, accountOf(current)),
            // A track the service marks unavailable gets no link a second time either
            alreadyRetried = retriedTrackId == failure.trackId || failure.reason == TRACK_UNAVAILABLE,
            failedTracksInARow = consecutiveFailedTracks + 1,
            hasCopy = !copyFailed && fullyCached(current),
            weakLink = _linkState.value == LinkState.WEAK,
            slowness = PlaybackQueue.isSlowness(failure.reason),
            fromDownload = failure.download,
            networkFailure = networkFailure,
            deviceHasMusic = networkFailure && deviceHasMusic(),
            unavailable = failure.reason == TRACK_UNAVAILABLE
        )
        // The streams failed the music: the way back to them is a trial, and not at once
        if (networkFailure) streamReturn.onStreamsFailed()
        journal.record(PlaybackJournal.Kind.ERROR, current.title, "${failure.reason} at ${failure.positionMs / 1000} s → $action" + (if (action == Recovery.RETRY) " new link" else "") + (failure.httpCode?.let { " (HTTP $it, $midTrack)" } ?: ""),
            // The diagnostic log says which account the new link is for
            fileOnly = if (action == Recovery.RETRY) "account " + org.tegro.yamp.data.diagnostics.PlaybackTrace.tag(playbackAccount) else null
        )
        // A start the user never heard (Play's rise began, no sound came out of it) restarts with the same rise: the
        // restart would else take the short path and could sound at full level. A failure after the first sound
        // is a mid-track one and recovers as it always did
        val restarts = action == Recovery.RETRY || action == Recovery.RESUME_FROM_COPY || action == Recovery.CONTINUE_OFFLINE
        if (restarts && playerRepository.riseUnheard(failure.trackId)) {
            playerRepository.riseOnNextStart()
            journal.record(PlaybackJournal.Kind.FADE, current.title, "play rise again: the first start made no sound ($action)")
        }
        when (action) {
            Recovery.RESUME_FROM_COPY -> {
                retriedTrackId = null
                playFromCache(current, crossfade = false, startPositionMs = failure.positionMs)
            }
            Recovery.CONTINUE_OFFLINE -> {
                // The link dropped mid-track: not a broken track, continue with what is on the device
                retriedTrackId = null
                // A link that is there with no stream coming: the device's mix plays until a trial return proves the
                // streams again (the queue's next online track would hang the same way)
                if (networkFailure && !isOffline()) {
                    val queue = active
                    queueOp { playOfflineMixNow(ReturnPoint(queue?.queue?.id, queue?.cursorEntry?.entryId, wave = false)) }
                } else {
                    queueOp { skipToNextOnDeviceNow(current) }
                }
            }
            Recovery.RETRY -> {
                retriedTrackId = failure.trackId
                Log.w(TAG, "Retrying ${org.tegro.yamp.data.diagnostics.logId(failure.trackId)} from ${failure.positionMs} ms after ${failure.reason}")
                resolveAndPlay(current, crossfade = false, startPositionMs = failure.positionMs)
            }
            Recovery.STOP -> {
                consecutiveFailedTracks = 0
                retriedTrackId = null
                _isStarting.value = false
                playerRepository.stop()
                // A station that went silent with the connection comes back with it
                waitingForConnection = isOffline()
                // Keep the track on screen so Play retries it
                restoredPositionMs.value = failure.positionMs
                showMessage(context.getString(if (current.isRadio) R.string.msg_station_unavailable else R.string.msg_playback_failed))
            }
            Recovery.SKIP -> {
                consecutiveFailedTracks++
                retriedTrackId = null
                playNext()
            }
            Recovery.PAUSE -> {
                retriedTrackId = null
                pause(reason = "${failure.reason}, too slow")
            }
        }
    }

    /** What plays now and what the server offered, for the player's quality details. */
    data class QualityDetails(
        val playing: String?,
        val offered: String?,
        val hasPlus: Boolean? = null
    )

    fun qualityDetails(): QualityDetails? {
        val track = currentTrackNow()?.takeIf { !it.isRadio } ?: return null
        val id = track.idString
        // The account the track plays under; an account of another service has no Plus to speak of
        val account = accountOf(track)
        return QualityDetails(
            _streamQuality.value,
            preloadManager.offeredOf(id, account),
            hasPlus(account)
        )
    }

    private fun publishQuality(trackId: String) {
        // Of the playing entry, under the account it plays under (R2-15, R2-17)
        val account = playbackAccount
        _streamQuality.value = if (preloadManager.hasPlayableCopy(trackId, account)) {
            val q = downloadManager.downloadedQuality(trackId)
            if (q != null) {
                if (q.codec.startsWith("flac", ignoreCase = true)) "FLAC · ОФЛАЙН"
                else context.getString(R.string.quality_offline_known, q.codec.uppercase(), q.bitrateKbps)
            } else {
                context.getString(R.string.quality_offline)
            }
        } else {
            preloadManager.qualityOf(trackId, account)?.let {
                if (it.isLossless) "FLAC · LOSSLESS"
                else context.getString(R.string.quality_stream, it.codec.uppercase(), it.bitrateKbps)
            }
        }
    }

    private fun isOffline(): Boolean {
        val connected = networkMonitor.isCurrentlyConnected()
        // A missed connectivity callback must not keep the app offline while the phone is online: the system's own
        // answer heals the tracker here (2026-12-04: one false at start-up kept a Jellyfin queue from advancing).
        if (connected && !link.networkSeen) updateLink { onNetwork(true) }
        _networkPresent.value = connected
        return !connected || link.state == LinkState.NONE
    }

    private fun currentLink(): LinkState = if (isOffline()) LinkState.NONE else link.state

    private fun isOnDevice(track: Track): Boolean =
        preloadManager.hasPlayableCopy(track.idString, accountOf(track)) || fullyCached(track)

    /**
     * A complete copy of the track plays from the Playback cache (any provider, any quality, in sound the device can
     * decode): what the cache index says, from memory. It plays with no connection or on a link too weak to stream; a
     * Yandex copy needs no link either, the stream kept with the entry carries what it needs.
     */
    private fun fullyCached(track: Track): Boolean {
        val account = accountOf(track)
        return playbackCache.hasPlayable(account?.value, track.idString, soundCompatible(account))
    }

    /** The banner's «Скачанные»: the same mix the automatic fallback uses, of the current account, asked for explicitly. */
    fun playOfflineMix() = queueOp {
        playOfflineMixNow(ReturnPoint(active?.queue?.id, active?.cursorEntry?.entryId, wave = false), announce = false)
    }

    /**
     * A tap on [account]'s offline mix row in the queue list: its mix, filled with what is offline now, and nothing to return
     * to — the music stays in it until the user leaves it.
     */
    fun playOfflineMixOf(account: AccountId) = queueOp {
        playOfflineMixNow(null, owner = account, announce = false)
    }

    /**
     * No connection and the queue has nothing more on the device: the offline mix of the account of the queue that was playing
     * (docs/downloads.md, "The offline mix"): its own complete cached tracks (what has not been heard first), then its
     * downloads, shuffled, in the mix queue that account owns, so the queue the music left stays as it was. With nothing of the
     * account's own the music waits for the connection; no other account's music plays instead.
     *
     * [leaving] is the place to go back to once the connection is good (null: the mix was picked from the queue list and has
     * none); [owner] the account whose mix it is (default: the playing queue's, the wave's account for the wave); [announce]
     * says whose mix plays, for the automatic fallback.
     */
    private suspend fun playOfflineMixNow(
        leaving: ReturnPoint?,
        emptyMessage: Int = R.string.msg_offline_mix_empty,
        playingMessage: Int? = null,
        owner: AccountId? = if (leaving?.wave == true) waveOwner else mixOwner(),
        announce: Boolean = true
    ) {
        if (signInRefuses(owner) || isLeaving(owner?.value)) return
        val mix = if (owner == null) emptyList() else OfflineMix.mixOf(
            OfflineMix.playOrder(cachedMixTracks(owner)) { it in recentPlayedTrackIds }.mapNotNull { entry -> entry.snapshot?.let(OfflineMix::trackOf) },
            offlineDownloads.tracksOf(owner),
            { preloadManager.hasPlayableCopy(it, owner) }
        )
        if (owner == null || mix.isEmpty()) {
            _isStarting.value = false
            waitingForConnection = true
            playerRepository.pause()
            showMessage(context.getString(emptyMessage))
            return
        }
        playingMessage?.let { showMessage(context.getString(it)) }
        // Coming from a mix already, the place to go back to stays what it was; a mix picked from the list has none
        val point = leaving?.let { returnPoint ?: it }
        val mixId = OfflineMix.queueOf(queueManager.queues.value, owner.value)?.queue?.id
            ?: queueManager.create(context.getString(R.string.queue_offline_mix_name), account = owner.value).id
        if (announce && active?.queue?.id != mixId) showMessage(context.getString(R.string.msg_offline_mix_playing, accountContext.nameOf(owner) ?: owner.id))
        if (active?.queue?.id != mixId) queueManager.switchTo(mixId, progress.value.takeIf { active != null && liveStation.value == null })
        playFromNow(mix, OFFLINE_MIX_ORIGIN, mix.first().idString, crossfade = true, startPositionMs = 0L)
        returnPoint = point
    }

    /**
     * The wave got nothing new to play (no connection, or the station gave only what was just heard): it does not
     * start over. What is on the device plays meanwhile, and the wave comes back once it has unheard tracks; the
     * journal says why.
     */
    private suspend fun onWaveStuck() {
        _isStarting.value = false
        val why = if (isOffline()) WAVE_STUCK_OFFLINE else WAVE_STUCK_NOTHING_NEW
        journal.record(PlaybackJournal.Kind.WAVE, detail = "stuck ($why)")
        playOfflineMixNow(
            ReturnPoint(null, null, wave = true),
            emptyMessage = R.string.msg_wave_stuck_nothing_new,
            playingMessage = R.string.msg_wave_stuck_saved,
            announce = false
        )
    }

    /** The next track after [from] that is on the device, otherwise the mix of what is. */
    private suspend fun skipToNextOnDeviceNow(from: Track) {
        if (from.isRadio) {
            playerRepository.stop()
            waitingForConnection = true
            showMessage(context.getString(R.string.msg_station_unavailable))
            return
        }
        val queue = active
        if (queue != null) {
            val next = PlaybackQueue.nextMatching(queue.tracks, queue.cursorIndex) { isOnDevice(it) }
            if (next != null) {
                startEntry(queue.entries[next].entryId, crossfade = true, startPositionMs = 0L)
                return
            }
        }
        playOfflineMixNow(ReturnPoint(queue?.queue?.id, queue?.cursorEntry?.entryId, wave = false))
    }

    private fun prepareNextTrackInQueue() {
        if (liveStation.value != null) return
        val queue = active ?: return
        if (queue.cursorTrack == null) return

        // Proactively refill the wave while 10 tracks are still ahead: the "next up" shelf never runs dry
        if (queue.queue.kind == QueueKind.WAVE && queue.size - queue.cursorIndex <= 10) {
            wave.fetchMore()
        }
        if (queue.queue.kind == QueueKind.RADIO && queue.size - queue.cursorIndex <= 10) fetchRadio()

        val next = nextAdvance(queue, manual = false) as? Advance.To ?: return
        prepareStandby(queue.tracks[next.index])
    }

    private var standbyJob: Job? = null

    /**
     * The next track is readied once the current one has [RESERVE_HEADROOM_MS] in hand and no track change runs:
     * both loading at the start of a track split the line exactly when the new one needs all of it (upstream 1.14.3).
     */
    private fun prepareStandbyWhenSettled(track: Track) {
        standbyJob?.cancel()
        // A track already on disk (one just left by a skip back, one played before) is ready at once: Next doesn't
        // wait for the calm window and the 20 s buffer to say so (b85 checkpoint). The warm player still waits.
        nextReadyFromDisk(track)
        val current = currentTrackNow()?.idString
        standbyJob = scope.launch {
            // A burst of skips is not over until the engine is settled (F4): nothing is fetched for a passing track
            while (!playerRepository.settled || playerRepository.bufferedAheadMs < RESERVE_HEADROOM_MS || playerRepository.currentTrackId.value != current) {
                if (currentTrackNow()?.idString != current) return@launch
                delay(STANDBY_POLL_MS)
            }
            prepareStandby(track)
        }
    }

    private fun prepareStandby(track: Track) {
        // The output got stuck in this run: nothing is readied beside the playing track any more
        if (earlyStandbyOff || plusGate.blocks(gateAccount()) || lockedFor(track) != null) return
        // The sleep timer ends playback with this track: nothing to ready (a gapless next track would sound, F4)
        if (track.isRadio || sleep.endsWithTrack) return
        val nextId = track.idString
        nextTitle = track.title
        if (_nextTrack.value !is NextTrack.Ready || _nextTrack.value.trackId != nextId) setNext(NextTrack.Loading(nextId))
        noteInCache(track)
        scope.launch {
            val ref = track.ref
            val account = accountOf(track)
            journal.trace.resolved(nextId, account)
            val stream = when {
                // A local file: on the device whatever the link (§9)
                ref.service == org.tegro.yamp.domain.account.Provider.LOCAL -> streams.forAccount(account).resolve(ref).getOrNull()
                // The resolver hands the downloaded copy first
                preloadManager.hasPlayableCopy(nextId, account) -> streams.forAccount(account).resolve(ref).getOrNull()
                // Offline, or on a weak link: the complete copy in the cache, from the index
                RoadPlan.originFor(currentLink(), link.mayTryStream(), fullyCached(track)) == TrackOrigin.COPY -> copyStream(track)
                currentLink() == LinkState.NONE -> null
                else -> streams.forAccount(account).resolve(ref).getOrNull()?.let { stream ->
                    // As good a copy of another key plays instead of the stream; the stream's own key is read from disk anyway
                    val parsed = stream.cacheKey.takeIf { !stream.localFile }?.let(CacheQuality::parse)
                    val copy = parsed?.let { playbackCache.bestComplete(it.account, it.trackId, it.quality, soundCompatible(account)) }
                    if (copy != null && copy.key != stream.cacheKey) copyStream(track) ?: stream else stream
                }
            }
            standbyStreamKey = nextId to stream?.takeIf { !it.localFile }?.cacheKey
            if (stream == null) {
                if (_nextTrack.value.trackId == nextId) setNext(NextTrack.Failed(nextId, if (currentLink() == LinkState.NONE) "offline" else "no link"))
                return@launch
            }
            when {
                stream.localFile -> setNext(NextTrack.Ready(nextId, onDisk = true))
                nextFetch.isOnDisk(stream) -> setNext(NextTrack.Ready(nextId, onDisk = true))
                // The whole file goes to disk ahead of time; the warm player below needs only its first seconds (D86)
                else -> nextFetch.prefetch(nextId, stream)
            }
            playerRepository.prepareNextTrack(nextId, stream.copy(durationMs = track.durationMs), track.title, track.artists.firstOrNull()?.name, coverUrlFor(track))
        }
    }

    /**
     * [track]'s bytes on disk decide its Next state before anything is fetched: all of them in the cache → ready (on
     * disk); otherwise nothing changes here.
     */
    private fun nextReadyFromDisk(track: Track) {
        if (track.isRadio || sleep.endsWithTrack) return
        val nextId = track.idString
        // From the index (memory): the start of a partly cached track no longer shows it ready, the standby does once it is up
        if (!fullyCached(track)) return
        nextTitle = track.title
        setNext(NextTrack.Ready(nextId, onDisk = true))
    }

    /** The next track no longer holds (the queue changed): its warm player, its disk write and its state go. */
    private fun dropNext() {
        playerRepository.dropStandby()
        nextFetch.cancel()
        setNext(NextTrack.None)
    }

    /** The title of the track [nextTrack] is about, for the journal. */
    private var nextTitle: String? = null

    private fun setNext(state: NextTrack) {
        val before = _nextTrack.value
        if (before == state) return
        _nextTrack.value = state
        if (state is NextTrack.Ready && state.onDisk) lastOnDiskId = state.trackId
        val detail = when (state) {
            is NextTrack.None -> return
            is NextTrack.Loading -> "loading"
            is NextTrack.Ready -> if (state.onDisk) "ready (on disk)" else "ready (warm player)"
            is NextTrack.Failed -> "failed: ${state.reason}"
        }
        journal.record(PlaybackJournal.Kind.NEXT, nextTitle, detail)
    }

    /**
     * The next track's state follows the warm standby, the disk writes and their failures (D80); a failed one is
     * tried again by itself once the link comes back (D81).
     */
    private fun watchTheNextTrack() {
        playerRepository.warmTrackId.onEach { warm ->
            val next = _nextTrack.value
            val onDisk = (next as? NextTrack.Ready)?.onDisk == true
            if (warm != null && warm == next.trackId && !onDisk) setNext(NextTrack.Ready(warm, onDisk = false))
        }.launchIn(scope)
        nextFetch.results.onEach { result ->
            if (result.playing) {
                val isCurrent = playerRepository.currentTrackId.value == result.trackId
                journal.record(PlaybackJournal.Kind.CACHE, currentTrack.value?.title?.takeIf { isCurrent }, "playing track " + result.outcome.name.lowercase().replace('_', ' '))
                // All of it on disk now: the bar shows it loaded to the end
                val written = result.outcome == NextTrackFetch.Outcome.WRITTEN || result.outcome == NextTrackFetch.Outcome.ALREADY_ON_DISK
                if (isCurrent && written) onDiskTrackId.value = result.trackId
                return@onEach
            }
            journal.record(PlaybackJournal.Kind.CACHE, nextTitle.takeIf { _nextTrack.value.trackId == result.trackId }, result.outcome.name.lowercase().replace('_', ' '))
            if (_nextTrack.value.trackId != result.trackId) return@onEach
            when (result.outcome) {
                NextTrackFetch.Outcome.WRITTEN, NextTrackFetch.Outcome.ALREADY_ON_DISK -> setNext(NextTrack.Ready(result.trackId, onDisk = true))
                NextTrackFetch.Outcome.FAILED -> if (_nextTrack.value !is NextTrack.Ready) setNext(NextTrack.Failed(result.trackId, "disk write failed"))
                NextTrackFetch.Outcome.CANCELLED -> Unit
            }
        }.launchIn(scope)
        playerRepository.standbyFailedEvent.onEach { (trackId, reason) ->
            if (_nextTrack.value.trackId == trackId && !(_nextTrack.value as? NextTrack.Ready)?.onDisk.orFalse()) setNext(NextTrack.Failed(trackId, reason))
        }.launchIn(scope)
        _linkState.onEach { state ->
            // A converted stream's broken download restarts only with a link (D91)
            nextFetch.linkChanged(state != LinkState.NONE)
            if (state == LinkState.GOOD) retryFailedNext()
        }.launchIn(scope)
    }

    /** The next track failed and the link is back: it is fetched again, with a fresh link (D81). */
    private fun retryFailedNext() {
        val failed = _nextTrack.value as? NextTrack.Failed ?: return
        val queue = active ?: return
        val next = nextAdvance(queue, manual = false) as? Advance.To ?: return
        val track = queue.tracks[next.index]
        if (track.idString != failed.trackId) return
        streams.forAccount(playbackAccount).invalidate(track.ref)
        prepareStandby(track)
    }

    private fun Boolean?.orFalse(): Boolean = this == true

    /** The Yandex accounts the wave or a radio can fetch for (a token, not locked): with none there is nothing to fetch. */
    private val signedInYandex: kotlinx.coroutines.flow.Flow<List<String>>
        get() = combine(authRepository.allAccounts, signInGate.locked) { accounts, locked ->
            accounts.filter { it.token.isNotEmpty() && it.accountId().value !in locked }.map { it.uid }
        }.distinctUntilChanged()

    /** [account] is a signed-in Yandex account with a token: what its API calls need. */
    private fun hasToken(account: AccountId?): Boolean =
        account != null && !signInGate.locks(account) && authRepository.getAllAccounts().any { it.accountId() == account && it.token.isNotEmpty() }

    /** [account]'s Plus answer (null: unknown, or not a Yandex account of the list). */
    private fun hasPlus(account: AccountId?): Boolean? = authRepository.getAllAccounts().firstOrNull { it.accountId() == account }?.hasPlus

    /**
     * The wave page's "next up" shelf must never stay empty. Whenever it is short (first launch, a restored
     * paused wave with nothing after the current track, a failed request) more of the wave is fetched, again
     * after a growing pause if a request fails, and at once when the network comes back. Waits for the saved
     * session, so the first request does not race the restore.
     */
    private fun keepWaveShelfFilled() {
        scope.launch {
            sessionRestored.await()
            combine(
                queueManager.active,
                liveStation,
                wave.tracks,
                // Online and signed in: signed out there is nothing to fetch, and signing in checks again
                networkMonitor.isConnectedFlow.combine(signedInYandex) { online, usable -> online && usable.isNotEmpty() }
            ) { queue, station, wave, canFetch ->
                // The queue side counts by entry, so a track that is in the wave twice is two places
                val waveActive = station == null && queue?.queue?.kind == QueueKind.WAVE && queue.cursorTrack != null
                canFetch && !signInGate.locks(waveOwner) && PlaybackQueue.waveShelfIsShort(
                    waveActive = waveActive,
                    currentId = queue?.cursorEntry?.entryId?.toString(),
                    queue = queue?.entries?.map { it.entryId.toString() }.orEmpty(),
                    wave = wave.map { it.idString }
                )
            }.collectLatest { short ->
                if (!short) return@collectLatest
                var pause = WAVE_RETRY_START_MS
                // A successful request changes the lists, which re-checks the shelf from the top
                while (!wave.fetchMoreAwait()) {
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(WAVE_RETRY_MAX_MS)
                }
            }
        }
    }

    /** A radio's "next up" never stays empty either (§4): the wave's rule on the radio's own entries. */
    private fun keepRadioShelfFilled() {
        scope.launch {
            sessionRestored.await()
            combine(
                queueManager.active,
                liveStation,
                networkMonitor.isConnectedFlow.combine(signedInYandex) { online, usable -> online && usable.isNotEmpty() }
            ) { queue, station, canFetch ->
                val radioActive = station == null && queue?.queue?.kind == QueueKind.RADIO && queue.cursorTrack != null
                canFetch && radioActive && !signInGate.locks(queue?.queue?.account?.let(::AccountId)) && PlaybackQueue.waveShelfIsShort(
                    waveActive = true,
                    currentId = queue?.cursorEntry?.entryId?.toString(),
                    queue = queue?.entries?.map { it.entryId.toString() }.orEmpty(),
                    wave = emptyList()
                )
            }.distinctUntilChanged().collectLatest { short ->
                if (!short) return@collectLatest
                var pause = WAVE_RETRY_START_MS
                while (!fetchRadioAwait()) {
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(WAVE_RETRY_MAX_MS)
                }
            }
        }
    }

    /** The source of [queue] when it is a radio: the one held, or a new one for its seed's station. */
    private fun radioSourceOf(queue: ActiveQueue): RotorStationSource? {
        if (queue.queue.kind != QueueKind.RADIO) return null
        val seed = queue.queue.seed?.let { MediaRef.parse(it) } ?: return null
        val station = RotorStations.stationOf(seed)
        radio?.takeIf { radioQueueId == queue.queue.id && it.station == station }?.let { return it }
        dropRadioSource()
        // The radio's own account (D57): its batches and feedback, whatever account was in force before
        val account = radioAccountOf(queue)
        return RotorStationSource(
            station = station,
            apiOf = { clients.api(account) },
            heardAge = { recentPlayedTrackIds.age(it) },
            keep = { !(skipExplicit.value && it.isExplicit) }
        ).also {
            radio = it
            radioQueueId = queue.queue.id
        }
    }

    /** The account a radio queue speaks as: its own while signed in; a radio saved with none speaks as the last used Yandex account. */
    private fun radioAccountOf(queue: ActiveQueue): AccountId? = accountContext.signedIn(queue.queue.account) ?: accountContext.lastUsedYandex()

    private fun dropRadioSource() {
        radioFetch?.cancel()
        radioFetch = null
        radio = null
        radioQueueId = null
        radioFetching.value = false
    }

    /**
     * The next batch of the active radio; one fetch at a time. It lands only while that radio is still active
     * with the same source — nothing is appended to an inactive or re-seeded radio. True when tracks landed.
     */
    private fun radioFetchAsync(): Deferred<Boolean>? {
        if (liveStation.value != null || isOffline()) return null
        val queue = active ?: return null
        if (!hasToken(radioAccountOf(queue))) return null
        val source = radioSourceOf(queue) ?: return null
        radioFetch?.takeIf { it.isActive }?.let { return it }
        val queueId = queue.queue.id
        val queued = queue.entries.map { it.ref }
        radioFetching.value = true
        return scope.async {
            try {
                val batch = withContext(Dispatchers.IO) { source.fetchTracks(queued) }
                if (batch.isEmpty()) return@async false
                val landed = CompletableDeferred<Boolean>()
                queueOp {
                    val current = radio === source && active?.queue?.id == queueId
                    if (current) queueManager.appendFetched(queueId, batch)
                    landed.complete(current)
                }
                landed.await()
            } finally {
                if (radio === source) radioFetching.value = false
            }
        }.also { radioFetch = it }
    }

    private fun fetchRadio(onFetched: ((Boolean) -> Unit)? = null) {
        val fetch = radioFetchAsync()
        if (onFetched == null) return
        if (fetch == null) onFetched(false) else scope.launch { onFetched(fetch.await()) }
    }

    private suspend fun fetchRadioAwait(): Boolean = radioFetchAsync()?.await() ?: false

    /** Rotor feedback for the active radio's station (started / finished / skip), so the station learns. */
    private fun sendRadioFeedback(type: String, trackId: String, playedMs: Long = 0L) {
        val queue = active ?: return
        val source = radioSourceOf(queue) ?: return
        // The radio's own account, which the feedback goes under and whose Plus the journal line states
        val plus = hasPlus(radioAccountOf(queue))
        scope.launch(Dispatchers.IO) {
            try {
                source.feedback(TrackRef.yandex(trackId), type, playedMs)
                journal.record(PlaybackJournal.Kind.ROTOR, detail = RotorFeedbackLine.ok(type, plus))
            } catch (e: IOException) {
                Log.w(TAG, "Radio feedback $type not sent", e)
                journal.record(PlaybackJournal.Kind.ROTOR, detail = RotorFeedbackLine.of(type, e, plus))
            } catch (e: HttpException) {
                Log.w(TAG, "Radio feedback $type refused: ${e.code()}", e)
                journal.record(PlaybackJournal.Kind.ROTOR, detail = RotorFeedbackLine.of(type, e, plus))
            }
        }
    }

    /** The stream that plays [track]'s complete copy from the cache with its own key (no link); null when there is none. */
    private suspend fun copyStream(track: Track): ResolvedStream? {
        val account = accountOf(track)
        val copy = playbackCache.bestComplete(account?.value, track.idString, null, soundCompatible(account)) ?: return null
        return streamOfCopy(track, copy)
    }

    /**
     * The stream that plays [copy] from the cache: the one remembered in this run, else the one kept with the entry
     * (a Yandex one; a stream with headers, as every Jellyfin one has, is not kept), else what the account's resolver
     * rebuilds from the key on disk (offline it answers only for a complete key). Its key must be [copy]'s own, or
     * the player would read another file; null when none matches.
     */
    private suspend fun streamOfCopy(track: Track, copy: CachedTrack): ResolvedStream? =
        playbackCache.rememberedStream(copy.key)
            ?: withContext(Dispatchers.IO) { playbackCache.storedStream(copy.key) }
            ?: streams.forAccount(accountOf(track)).resolve(track.ref).getOrNull()?.takeIf { it.cacheKey == copy.key }

    /**
     * What the cache is told when a track starts or is readied as the next one (docs/playback-cache.md): what it is, so
     * the offline mix can name it, and (for the playing one) when it was played, which puts it first among those that
     * go. A track that is not complete yet gets both when it is.
     */
    private fun noteInCache(track: Track, played: Boolean = false) {
        if (track.isRadio || track.ref.service == org.tegro.yamp.domain.account.Provider.LOCAL) return
        val account = accountOf(track)?.value
        playbackCache.setSnapshot(account, track.idString, OfflineMix.snapshotOf(track))
        if (played) playbackCache.markPlayed(account, track.idString)
    }

    /**
     * The playing track and the ones after it are not given up by the cache: pushed whenever the cursor or the queue
     * changes ([UPCOMING_PROTECTED] tracks at most). A radio station or a file on the device is not in the cache.
     */
    private fun pushUpcoming(queue: ActiveQueue?) {
        val tracks = queue?.let { it.tracks.drop(it.cursorIndex).take(UPCOMING_PROTECTED) }.orEmpty()
        playbackCache.setUpcoming(
            tracks.filterNot { it.isRadio || it.ref.service == org.tegro.yamp.domain.account.Provider.LOCAL }
                .map { StreamCache.keyPrefix(accountOf(it)?.value, it.idString) }
        )
    }

    /**
     * What was heard lately is a Yandex account's list (it keeps its wave and hits from repeating): only a Yandex track of a
     * queue of that account is recorded, under that account. A Jellyfin or "This device" track is never put in it, and
     * nothing is recorded while the list in memory is another account's (the queue was just switched).
     */
    private fun recordTrackPlayed(track: Track, queueAccount: String?) {
        if (track.ref.service != org.tegro.yamp.domain.account.Provider.YANDEX) return
        val owner = accountContext.signedIn(queueAccount)?.takeIf { it == waveOwner } ?: return
        val snapshot = recentPlayedTrackIds.record(track.idString) ?: return
        scope.launch { cacheManager.saveRecentTrackIds(owner.value, snapshot) }
    }

    /**
     * Tells the wave's station what happened to [track]: the first track of a start of the station also tells it the
     * station started. Each goes with the batch the track came in (unknown for a saved list: none), as the account of
     * the wave queue it was heard in, [queueAccount] (D57).
     */
    private fun sendRotorFeedback(queueAccount: String?, type: String, track: Track, playedSeconds: Double? = null) {
        val account = accountContext.signedIn(queueAccount)?.takeIf(::hasToken) ?: return
        val station = wave.station
        val batchId = wave.batchOf(track.idString)
        val includeStart = type == RotorFeedbackBody.TRACK_STARTED && wave.takeStart()
        RotorFeedbackBody.plan(
            station = station,
            type = type,
            trackId = track.idString,
            albumId = track.album?.ref?.id,
            batchId = batchId,
            atMs = System.currentTimeMillis(),
            includeStart = includeStart,
            playedSeconds = playedSeconds
        ).forEach { rotorFeedback.trySend(account to it) }
    }

    private suspend fun deliverFeedback(account: AccountId?, item: RotorFeedbackBody) {
        val plus = hasPlus(account)
        try {
            clients.api(account).sendStationFeedback(item.station, item.body(), item.batchId)
            journal.record(PlaybackJournal.Kind.ROTOR, detail = RotorFeedbackLine.ok(item.type, plus))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error sending rotor feedback ${item.type}", e)
            journal.record(PlaybackJournal.Kind.ROTOR, detail = RotorFeedbackLine.of(item.type, e, plus))
        }
    }

    private fun stepRadioStation(current: Track, step: Int) {
        val stations = fmRadio.stations()
        if (stations.isEmpty()) return
        val index = stations.indexOfFirst { FmRadio.trackIdOf(it) == current.idString }
        if (index == -1) return
        playRadioStation(stations[(index + step + stations.size) % stations.size])
    }

    private fun stationFor(trackId: String): RadioStation? = fmRadio.station(trackId)

    private fun radioTrackFor(station: RadioStation): Track = fmRadio.trackOf(station)

    /** The position of the cursor track, written through to the queue (E3); a station on air has no position. */
    private suspend fun persistSession() {
        if (liveStation.value != null) return
        queueManager.savePosition(progress.value)
    }

    /**
     * What was heard lately and the saved wave of [owner], read by id (once per take of the owner, [waveStateLoaded]); nothing
     * when the wave moved to another account while this read.
     */
    private suspend fun loadUserState(owner: AccountId) {
        if (waveOwner != owner || waveStateLoaded) return
        val savedRecent = cacheManager.loadRecentTrackIds(owner.value)
        val cachedWave = cacheManager.loadWaveQueue(owner.value)
        if (waveOwner != owner) return // the wave moved to another account while loading

        recentPlayedTrackIds.restore(savedRecent)
        // Without what was just heard, so the wave starts with something fresh
        wave.restore(cachedWave)
        waveStateLoaded = true
    }

    /**
     * Restore is read-only (DPI rule 2): the active queue comes back paused at its saved position, a station
     * that was on air comes back paused too. The one write is the one-time import of the pre-queue session file.
     * The queue comes first; the wave state is then loaded for the account it names (a Yandex queue's own, else the
     * last used Yandex account, see [settleWaveOwner]).
     */
    private suspend fun restoreSession() {
        legacyImport.run(mainName = mainName, waveName = waveName)
        queueManager.load()
        leaveStrandedQueue()
        settleWaveOwner(announce = false)
        val queue = active
        if (queue != null) {
            // A wave by a track goes on from where it was, with its own upcoming tracks
            followWaveStation(queue)
            // Shown paused, like Apple Music: Play continues from the saved position.
            restoredPositionMs.value = queue.queue.positionMs
            restoredEntryId = queue.cursorEntry?.entryId
            // The previous run may have been closed by Android while this queue played (a head unit in the background):
            // its own word on why is the journal's KILLED line, and a saved mid-track position is the proof it played.
            if (queue.cursorEntry != null && queue.queue.positionMs > 0L) journal.checkProcessExit(queue.queue.updatedAt)
        }
        val stationId = cacheDao.getValue(CacheDatabase.SHARED, LIVE_STATION) ?: return
        val station = fmRadio.stationById(stationId) ?: return
        liveStation.value = radioTrackFor(station)
        restoredPositionMs.value = 0L
    }

    private fun coverUrlFor(track: Track): String? = track.coverUri?.let { uri ->
        if (uri.startsWith("android.resource")) uri else uri.toCoverUrl(org.tegro.yamp.utils.CoverSize.Medium)?.let { BrowseArtwork.storedUri(it) ?: it }
    }

    /** User-facing playback errors; the visible UI shows them as a Snackbar. */
    private val _messages = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: kotlinx.coroutines.flow.SharedFlow<String> = _messages

    private fun showMessage(text: String) {
        // No screen is collecting (app in background): fall back to a system toast
        if (_messages.subscriptionCount.value == 0) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        } else {
            _messages.tryEmit(text)
        }
    }

    companion object {
        /** A refused seek's message is not shown again sooner: about how long the message bar shows one. */
        const val SEEK_REFUSED_GAP_MS = 4_000L
        const val WAVE_RETRY_START_MS = 2_000L
        const val WAVE_RETRY_MAX_MS = 60_000L
        /** [PlaybackJournal.Kind.WAVE]'s detail: why the wave got nothing new. */
        const val WAVE_STUCK_OFFLINE = "offline"
        const val WAVE_STUCK_NOTHING_NEW = "nothing_new"
        /** Sound the playing track must have ahead before the next track is readied beside it. */
        const val RESERVE_HEADROOM_MS = 20_000L

        /** How many tracks from the cursor the cache is told not to give up. */
        private const val UPCOMING_PROTECTED = 100
        /** The first half-minute of a track: its own, not the keeper's. */
        private const val TRACK_SETTLE_MS = 30_000L
        private const val STANDBY_POLL_MS = 500L
        /** `cache_values` key (owner [CacheDatabase.SHARED]) of the FM station on air, for the restore. */
        const val LIVE_STATION = "live_station"
        /** The origin that marks the app-made queue of the offline mix. */
        const val OFFLINE_MIX_ORIGIN = "OFFLINE_MIX"
        /** The track's link did not come: the resolver gave no URL (its retry already made). */
        private const val URL_RESOLVE = "URL_RESOLVE"
        /** A track the service took out of its catalogue: skipped, the link is not to blame. */
        const val TRACK_UNAVAILABLE = "TRACK_UNAVAILABLE"
        /** media3 found the player stuck: playing, and the output took no sound for 10 s (see [earlyStandbyOff]). */
        const val STUCK_OUTPUT = "ERROR_CODE_TIMEOUT"

        /** A pause in the app itself. */
        const val PAUSE_BY_USER = "user"

        /** A pause from outside the app: the notification, the lock screen, a headset or car button. */
        const val PAUSE_BY_DEVICE = "media session (notification, headset, car)"

        /**
         * A pause from outside the app, saying who sent it ([origin]: media3's controller package — a headset, a car, the
         * lock screen, another app's command): the detail of the journal's PAUSE. Pure; unit-tested.
         */
        fun devicePauseReason(origin: String?): String =
            if (origin.isNullOrBlank()) PAUSE_BY_DEVICE else "$PAUSE_BY_DEVICE · $origin"

        /**
         * A pause the listener asked for (not a focus loss, a call or no data): a pending resume on the sound's
         * return is cleared, so the music does not start by itself afterwards (R12). Pure; unit-tested.
         */
        internal fun isListenerPause(reason: String): Boolean = reason == PAUSE_BY_USER || isDevicePause(reason)

        /** [PAUSE_BY_DEVICE], with the sender named or not. Pure; unit-tested. */
        internal fun isDevicePause(reason: String): Boolean =
            reason == PAUSE_BY_DEVICE || reason.startsWith("$PAUSE_BY_DEVICE · ")

        private const val TAG = "PlaybackController"
        /** About a day of listening: the wave does not bring these back. */
        private const val RECENT_LIMIT = 300
        private const val URL_RETRY_DELAY_MS = 700L
        private const val SNAPSHOT_INTERVAL_MS = 15_000L
        private const val RESUMPTION_START_TIMEOUT_MS = 4_000L
        /** How often a stalled load is checked for new data (D67). */
        private const val NO_DATA_CHECK_MS = 1_000L
        /** The player's buffer is empty and the music stands: the moment to look at the link. */
        private const val LINK_STALL_MS = 6_000L
        private const val SERVER_CHECK_INTERVAL_MS = 30_000L
        private const val TRIAL_POLL_MS = 200L
        /** Long enough for a slow link to answer: a weak link must not read as no link. */
        private const val SERVER_CHECK_TIMEOUT_MS = 4_000
    }
}

/** The provider key of Jellyfin refs (`jellyfin@<server>`); `org.tegro.yamp.provider.jellyfin.JellyfinRefs.PROVIDER`. */
private const val JELLYFIN_PROVIDER = org.tegro.yamp.provider.jellyfin.JellyfinRefs.PROVIDER

/**
 * What a dislike took away, so Undo can put it back: the entries with their places in [queueId], and — when the
 * disliked track was playing — its entry ([cursorEntryId]) and where it was ([positionMs]). Filled by the queue
 * operation [PlaybackController.onTrackDisliked] runs; [PlaybackController.undoDislike] runs after it.
 */
class DislikeUndo internal constructor(val trackId: String) {
    /** Completed when the queue operation has run (whatever it did): [removed] is final from then on. */
    internal val settled = CompletableDeferred<Unit>()
    internal var queueId: Long? = null
    internal var removed: List<RemovedEntry> = emptyList()
    internal var cursorEntryId: Long? = null
    internal var positionMs: Long = 0L
}
