package org.tegro.yamp.domain.repository

import org.tegro.yamp.domain.model.StartPage
import org.tegro.yamp.domain.model.StartMusic
import org.tegro.yamp.domain.model.AnimationMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

interface SettingsRepository {
    /**
     * Every stored setting as text (key → value), re-emitted on each change; the diagnostic log diffs it into
     * SETTINGS lines, so a change made anywhere is recorded in one place. Empty where nothing is stored.
     */
    val allSettings: Flow<Map<String, String>> get() = kotlinx.coroutines.flow.emptyFlow()

    val isDarkTheme: Flow<Boolean>
    val autoDownloadLikedTracks: Flow<Boolean>
    /** Crossfade between tracks in ms ([TRANSITION_STEP_MS] steps, up to [MAX_CROSSFADE_MS]); 0 turns it off. */
    val crossfadeMs: Flow<Int>
    /** Pause fades out and play rises over this long, ms (up to [MAX_PLAY_PAUSE_MS]); 0 is instant. */
    val playPauseMs: Flow<Int>
    /** A seek fades out and back in over this long in total, ms (up to [MAX_SEEK_MS]); 0 is instant. */
    val seekMs: Flow<Int>
    /**
     * Steering wheel side, for the car-mode landscape layout. True (left-hand drive) puts the
     * controls on the left (near the driver) and the cover on the right; false mirrors it.
     */
    val steeringWheelOnLeft: Flow<Boolean>
    /** Auto UI scale: the app picks the scale from the screen metrics instead of [uiScaleManual]. */
    val uiScaleAuto: Flow<Boolean>
    /** Manual UI-scale multiplier used when [uiScaleAuto] is off ([MIN_UI_SCALE]…[MAX_UI_SCALE]). */
    val uiScaleManual: Flow<Float>
    /** The update the user chose to skip ("1.9.3"); the launch check does not offer it again. */
    val skippedUpdateVersion: Flow<String?>

    /** The Music tab's «Недавно добавленные» block (Jellyfin and This device). */
    val showRecentlyAdded: Flow<Boolean>

    /** The Music library's list rows or grid cards (S4); [org.tegro.yamp.domain.model.ViewMode.LIST] by default. */
    val musicViewMode: Flow<org.tegro.yamp.domain.model.ViewMode>

    suspend fun setDarkTheme(enabled: Boolean)
    suspend fun setAutoDownloadLikedTracks(enabled: Boolean)
    suspend fun setCrossfadeMs(ms: Int)
    suspend fun setPlayPauseMs(ms: Int)
    suspend fun setSeekMs(ms: Int)
    suspend fun setSteeringWheelOnLeft(onLeft: Boolean)
    suspend fun setUiScaleAuto(enabled: Boolean)
    suspend fun setUiScaleManual(scale: Float)
    suspend fun setSkippedUpdateVersion(version: String?)
    suspend fun setShowRecentlyAdded(enabled: Boolean)
    suspend fun setMusicViewMode(value: org.tegro.yamp.domain.model.ViewMode)

    /**
     * The Playback cache in megabytes (D86, docs/playback-cache.md), one of [STREAM_CACHE_SIZES_MB]; 0 turns it off, [UNLIMITED_CACHE_MB]
     * grows until the storage runs out. A value stored by an older build is mapped on read ([cacheSizeFromStored]).
     */
    val streamCacheMb: Flow<Int>
    suspend fun setStreamCacheMb(megabytes: Int)

    /** True: only the ordinary stream, for a device that plays FLAC in silence. Null: nothing chosen yet. */
    val compatibleSound: Flow<Boolean?>
    suspend fun setCompatibleSound(enabled: Boolean)

    /**
     * Quality per account (Settings → Accounts → the account): "compatible" chosen for unmetered and for metered
     * networks, keyed by [accountQualityKey], and "economy" (a compatible choice capped at 128 kbps) keyed by
     * [accountEconomyKey]. An account without a choice uses [compatibleSound].
     */
    val accountQualities: Flow<Map<String, Boolean>> get() = kotlinx.coroutines.flow.flowOf(emptyMap())
    /** [economy] implies [compatible]; both are written at once. */
    suspend fun setAccountQuality(account: String, metered: Boolean, compatible: Boolean, economy: Boolean = false) {}

    /**
     * Auto-download of liked tracks (Jellyfin: favourites) per account (Settings → Accounts → the account), keyed by
     * [accountAutoDownloadKey]. An account without a choice keeps the former global [autoDownloadLikedTracks] value,
     * so every account starts where the single switch was.
     */
    val accountAutoDownloads: Flow<Map<String, Boolean>> get() = kotlinx.coroutines.flow.flowOf(emptyMap())
    suspend fun setAccountAutoDownload(account: String, enabled: Boolean) {}

    /** Whether [account]'s liked tracks download by themselves: its own choice, else the former global switch. */
    suspend fun autoDownloadFor(account: String): Boolean =
        accountAutoDownloads.first()[accountAutoDownloadKey(account)] ?: autoDownloadLikedTracks.first()

    /**
     * The favourites groups of the Albums / Artists / Playlists pages that are folded (5c-1), by [groupFoldKey] without the prefix
     * (`<account>|<kind>|<group>`); a group not in the set is expanded, which is the default. Kept across restarts.
     */
    val foldedGroups: Flow<Set<String>> get() = kotlinx.coroutines.flow.flowOf(emptySet())
    suspend fun setGroupFolded(account: String, kind: String, group: String, folded: Boolean) {}

    /** What plays by itself when the app starts. */
    val startMusic: Flow<StartMusic>
    suspend fun setStartMusic(value: StartMusic)

    /**
     * Head-unit start (`docs/hu-claim-probe.md`): a short silent start on a cold launch makes YAMP the unit's active
     * player, so the steering-wheel keys and its card come to it. Only with [startMusic] Off.
     */
    val claimMediaOnStart: Flow<Boolean>
    suspend fun setClaimMediaOnStart(enabled: Boolean)

    /** Which page the app opens on; [lastTab] is remembered for [StartPage.LAST]. */
    val startPage: Flow<StartPage>
    suspend fun setStartPage(value: StartPage)
    val lastTab: Flow<String?>
    suspend fun setLastTab(route: String)

    /** Open the full player when the user starts music from a list. */
    val expandPlayerOnPlay: Flow<Boolean>
    suspend fun setExpandPlayerOnPlay(enabled: Boolean)

    /** Swiping the mini-player away stops the music. */
    val swipeToCloseMiniPlayer: Flow<Boolean>
    suspend fun setSwipeToCloseMiniPlayer(enabled: Boolean)

    /** The clock and date in the car mode. */
    val carClock: Flow<Boolean>
    suspend fun setCarClock(enabled: Boolean)

    val animationMode: Flow<AnimationMode>
    suspend fun setAnimationMode(value: AnimationMode)

    /** Quiet the tracks louder than the target so all of them sound alike. */
    val normalizeVolume: Flow<Boolean>
    suspend fun setNormalizeVolume(enabled: Boolean)

    /** Start the music when the phone connects to a Bluetooth audio device (the car). */
    val bluetoothAutoplay: Flow<Boolean>
    suspend fun setBluetoothAutoplay(enabled: Boolean)

    /** Skip tracks the service marks as explicit in the wave and when moving on by itself. */
    val skipExplicit: Flow<Boolean>
    suspend fun setSkipExplicit(enabled: Boolean)

    /** Downloads on the removable SD card (encrypted) instead of the internal storage. */
    val downloadsOnSdCard: Flow<Boolean>
    suspend fun setDownloadsOnSdCard(enabled: Boolean)


    /**
     * Keep playing, quieter, while another app speaks (a navigator, a radar detector) even when it asks for the
     * sound to itself (a transient focus loss); a phone call still pauses. Default off since 2026-11-18 (the user
     * watches whether it is needed); a stored choice stays.
     */
    val duckForAnnouncements: Flow<Boolean>
    suspend fun setDuckForAnnouncements(enabled: Boolean)

    /**
     * After a permanent focus loss, play on a moment later when nothing else plays (D66) — only if YAMP was
     * playing at the loss; a paused or idle app never starts by itself. Default off since 2026-11-18: the cause (an
     * equalizer app taking the focus when a session closed) is fixed by one stable session (D70); a stored choice stays.
     */
    val resumeWhenQuiet: Flow<Boolean>
    suspend fun setResumeWhenQuiet(enabled: Boolean)

    /**
     * How one track hands over to the next, over the crossfade length X: false — "Crossfade", both at once
     * (equal-power); true — "Fade then rise": the old one fades out over X, then the new one rises over X (2X in
     * all), never both at once (works under Poweramp's DVC, one track decoded at a time).
     */
    val transitionFadeThenRise: Flow<Boolean>
    suspend fun setTransitionFadeThenRise(enabled: Boolean)

    /** Settings → Player → Layout: false — Phone, true — Car (bigger controls, the ring around Play). Never automatic. */
    val playerCarLayout: Flow<Boolean>
    suspend fun setPlayerCarLayout(enabled: Boolean)

    /** Settings → Player → Next tracks: false — one (tap opens the queue), true — three cards. */
    val playerNextThree: Flow<Boolean>
    suspend fun setPlayerNextThree(enabled: Boolean)

    /**
     * Settings → Player → Like by gestures: double tap on the cover = like, hold = dislike (with Undo); the like and
     * dislike buttons are hidden everywhere (player, car layout, Home).
     */
    val likeGestures: Flow<Boolean>
    suspend fun setLikeGestures(enabled: Boolean)

    /**
     * "Group" in Settings → Accounts (D64): with more than one account the queue lists show a section per account
     * (on) or one flat list with an account marker on every row (off). Default on; meaningless with one account.
     */
    val groupQueuesByAccount: Flow<Boolean>
    suspend fun setGroupQueuesByAccount(enabled: Boolean)

    /** The diagnostic log file (Settings → About). Default: on in debug builds, off in release. */
    val diagnosticLog: Flow<Boolean>
    suspend fun setDiagnosticLog(enabled: Boolean)

    /** Write the main thread's stack to the diagnostic log when it is blocked (Settings → Diagnostics). Default: on in debug builds, off in release. */
    val anrWatchdog: Flow<Boolean>
    suspend fun setAnrWatchdog(enabled: Boolean)

    /** Settings → Developer is shown (opened by 7 taps on the version; "Hide section" closes it). Plain preference, nothing secret. */
    val developerSection: Flow<Boolean>
    suspend fun setDeveloperSection(enabled: Boolean)

    /** Developer option: a Yandex account without Plus plays like any other (the Plus gate is off for every account, D101). */
    val allowYandexWithoutPlus: Flow<Boolean>
    suspend fun setAllowYandexWithoutPlus(enabled: Boolean)

    /** Record every track that sounded in Library → History (D46). Off: nothing is written; the list stays. */
    val listeningHistory: Flow<Boolean>
    suspend fun setListeningHistory(enabled: Boolean)

    companion object {
        /** The key of one per-account quality choice: the account id and the kind of network. */
        fun accountQualityKey(account: String, metered: Boolean) = "quality|$account|" + if (metered) "metered" else "unmetered"

        /** The key of one per-account "economy" flag, beside [accountQualityKey] (absent: not economy). */
        fun accountEconomyKey(account: String, metered: Boolean) = accountQualityKey(account, metered) + "|economy"

        /** The key of one folded group: the account, the page kind (`BrowseKind` name) and the group (`favourites` / `all`). */
        fun groupFoldKey(account: String, kind: String, group: String) = "$account|$kind|$group"

        /** The key of one account's auto-download choice. */
        fun accountAutoDownloadKey(account: String) = "autodl|$account"

        const val DEFAULT_CROSSFADE_MS = 3_000
        const val MAX_CROSSFADE_MS = 15_000
        const val DEFAULT_PLAY_PAUSE_MS = 1_000
        const val MAX_PLAY_PAUSE_MS = 5_000
        const val DEFAULT_SEEK_MS = 1_000
        const val MAX_SEEK_MS = 5_000
        /** The transition sliders move in half seconds. */
        const val TRANSITION_STEP_MS = 500
        /** Left-hand drive is the global majority, so it is the default. */
        const val DEFAULT_STEERING_WHEEL_ON_LEFT = true
        /** UI scale defaults to automatic so misreported head-unit screens are corrected out of the box. */
        const val DEFAULT_UI_SCALE_AUTO = true
        const val DEFAULT_UI_SCALE = 1.0f
        const val MIN_UI_SCALE = 0.5f
        const val MAX_UI_SCALE = 2.0f
        const val DEFAULT_STREAM_CACHE_MB = 5120
        /** The stream cache has no size limit (`StreamCache.bytesOf` turns it into `Long.MAX_VALUE`). */
        const val UNLIMITED_CACHE_MB = -1
        /** Off · 1 · 5 · 10 · 20 GB · Unlimited (docs/playback-cache.md). */
        val STREAM_CACHE_SIZES_MB = listOf(0, 1024, 5120, 10240, 20480, UNLIMITED_CACHE_MB)

        /**
         * The size an older build stored, as one of [STREAM_CACHE_SIZES_MB]: rounded up (250, 500 and 1024 → 1 GB, 2048 →
         * 5 GB), a value never set takes the 5 GB default, anything else is Off. The stored number is never rewritten,
         * so a downgrade still reads a value it knows.
         */
        fun cacheSizeFromStored(stored: Int?): Int = when {
            stored == null -> DEFAULT_STREAM_CACHE_MB
            stored in STREAM_CACHE_SIZES_MB -> stored
            stored == 250 || stored == 500 -> 1024
            stored == 2048 -> 5120
            else -> 0
        }
    }
}
