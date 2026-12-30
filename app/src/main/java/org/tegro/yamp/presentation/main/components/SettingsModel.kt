package org.tegro.yamp.presentation.main.components

import org.tegro.yamp.domain.repository.SettingsRepository
import org.tegro.yamp.data.download.StorageStatus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import org.tegro.yamp.domain.model.AnimationMode
import org.tegro.yamp.domain.model.StartMusic
import org.tegro.yamp.domain.model.StartPage
import org.tegro.yamp.data.player.PlaybackJournal

/** The pages of the settings: a short root list and one page per section. */
enum class SettingsPage { ACCOUNT, PLAYBACK, STORAGE, PLAYER, INTERFACE, ABOUT, DEVELOPER }

/**
 * Whether Settings is open, and on which page (null: the root list on the phone, the first section on a side). Saveable
 * and held by the screen above the tabs, so an add-account flow — the Yandex sign-in route included — comes back to
 * Settings → Accounts (D117).
 */
@Stable
class SettingsWindow(open: Boolean = false, page: SettingsPage? = null) {
    var isOpen by mutableStateOf(open)
        private set
    var page by mutableStateOf(page)

    fun open(page: SettingsPage? = null) {
        this.page = page
        isOpen = true
    }

    fun close() {
        isOpen = false
        page = null
    }

    companion object {
        val Saver: Saver<SettingsWindow, Any> = listSaver(
            save = { listOf(it.isOpen, it.page?.name.orEmpty()) },
            restore = { saved -> SettingsWindow(saved[0] as Boolean, SettingsPage.entries.firstOrNull { it.name == saved[1] }) }
        )
    }
}

@Composable
fun rememberSettingsWindow(): SettingsWindow = rememberSaveable(saver = SettingsWindow.Saver) { SettingsWindow() }

/** One song of an opened Settings → Downloads row: its size, and whether it failed (then «Retry») or is still waiting. */
@Immutable
data class DownloadTrackRow(
    val trackId: String,
    val title: String,
    val artist: String,
    val coverUrl: String?,
    val bytes: Long,
    val failed: Boolean,
    val waiting: Boolean
)

/** One row of Settings → Storage → Downloads: an item the user chose or an account's likes, with how far it is. */
@Immutable
data class DownloadRow(val item: org.tegro.yamp.data.download.ItemState, val accountName: String) {
    val id: Long get() = item.id
}

/** The Downloads section of Settings → Storage: the total, the rows (the hidden «Song» rows left out), what Remove all touches. */
@Immutable
data class DownloadsUi(
    val rows: List<DownloadRow> = emptyList(),
    /** Σ bytes of every downloaded file, those held by a like alone included. */
    val totalBytes: Long = 0L,
    /** Files on the SD card while it is not inserted: they do not play, and stay. */
    val cardOut: Int = 0,
    /** The accounts whose auto-download «Remove all» switches off: those with a likes / favourites row. */
    val autoOffNames: List<String> = emptyList()
)

/** Everything the settings show but the accounts ([org.tegro.yamp.presentation.account.AccountsUi]), in one value: the sheet draws it and calls [SettingsActions]. */
@Immutable
data class SettingsUiState(
    /** Settings → Developer is shown, and its option: Yandex accounts without Plus play (D101). */
    val developerSection: Boolean = false,
    val allowYandexWithoutPlus: Boolean = false,
    val groupQueues: Boolean = true,
    val updateStatus: String? = null,
    val crashReports: Int = 0,
    /** The last hour of music, for "Playback journal" in About. */
    val journal: PlaybackJournal.Snapshot = PlaybackJournal.Snapshot(),
    /** The diagnostic log file on the device (D48). */
    val diagnosticLog: Boolean = false,
    /** Main-thread watchdog: its blocked-thread lines go to the diagnostic log. */
    val anrWatchdog: Boolean = false,
    val compatibleSound: Boolean = false,
    /** Transition lengths in ms (0 = off): crossfade, play/pause, seek. */
    val crossfadeMs: Int = SettingsRepository.DEFAULT_CROSSFADE_MS,
    val playPauseMs: Int = SettingsRepository.DEFAULT_PLAY_PAUSE_MS,
    val seekMs: Int = SettingsRepository.DEFAULT_SEEK_MS,
    val normalizeVolume: Boolean = false,
    val duckForAnnouncements: Boolean = false,
    val resumeWhenQuiet: Boolean = false,
    /** "Fixed output format" (D69). */
    /** Transition at a track's end: false = crossfade, true = fade then rise. */
    val transitionFadeThenRise: Boolean = false,
    /** Settings → Player: the Car layout (false = Phone), three next tracks (false = one), likes by gestures. */
    val playerCarLayout: Boolean = false,
    val playerNextThree: Boolean = false,
    val likeGestures: Boolean = false,
    /** The Music tab's recently-added block (Jellyfin, This device). */
    val showRecentlyAdded: Boolean = true,
    /** The Music library's rows or cards (S4). */
    val musicViewMode: org.tegro.yamp.domain.model.ViewMode = org.tegro.yamp.domain.model.ViewMode.LIST,
    val equalizerAvailable: Boolean = false,
    /** Poweramp Equalizer is installed: Settings → Playback shows how to set it for a clean crossfade. */
    val powerampEqualizer: Boolean = false,
    /** MonJaro Audio Router is installed: Settings → Playback explains its effect on transitions. */
    val audioRouterInstalled: Boolean = false,
    /** …and a USB output is connected, so it may be routing: transitions are hard cuts now. */
    val audioRouterActive: Boolean = false,
    val startMusic: StartMusic = StartMusic.OFF,
    /** A Yandex account is signed in: only then is there a wave for "Music on launch" to start. */
    val hasYandex: Boolean = true,
    /** Head-unit start: a short silent start claims the unit's player (only with [startMusic] Off). */
    val claimMediaOnStart: Boolean = false,
    val bluetoothAutoplay: Boolean = false,
    val skipExplicit: Boolean = false,
    val listeningHistory: Boolean = true,
    val streamCacheMb: Int = SettingsRepository.DEFAULT_STREAM_CACHE_MB,
    val streamCacheUsedBytes: Long = 0L,
    val cacheSizeBytes: Long = 0L,
    val storage: StorageStatus = StorageStatus(),
    /** Settings → Storage → Downloads (5a-6); empty for a person with no downloads. */
    val downloads: DownloadsUi = DownloadsUi(),
    val startPage: StartPage = StartPage.WAVE,
    val expandPlayerOnPlay: Boolean = false,
    val swipeToCloseMiniPlayer: Boolean = true,
    val steeringWheelOnLeft: Boolean = true,
    val carClock: Boolean = true,
    val uiScaleAuto: Boolean = true,
    val uiScaleManual: Float = 1f,
    val language: org.tegro.yamp.AppLanguage = org.tegro.yamp.AppLanguage.SYSTEM,
    val animationMode: AnimationMode = AnimationMode.AUTO
)

/** What the settings can do. Every action has a harmless default, so previews and tests pass only what they need. */
data class SettingsActions(
    val onGroupQueuesChange: (Boolean) -> Unit = {},
    val onCheckForUpdates: () -> Unit = {},
    val onOpenCrashLog: () -> Unit = {},
    val onShareJournal: (String) -> Unit = {},
    val onClearJournal: () -> Unit = {},
    val onDiagnosticLogChange: (Boolean) -> Unit = {},
    val onAnrWatchdogChange: (Boolean) -> Unit = {},
    val onShareDiagnosticLog: () -> Unit = {},
    val onClearDiagnosticLog: () -> Unit = {},
    val onCompatibleSoundChange: (Boolean) -> Unit = {},
    val onCrossfadeChange: (Int) -> Unit = {},
    val onPlayPauseChange: (Int) -> Unit = {},
    val onSeekChange: (Int) -> Unit = {},
    val onNormalizeVolumeChange: (Boolean) -> Unit = {},
    val onDuckForAnnouncementsChange: (Boolean) -> Unit = {},
    val onResumeWhenQuietChange: (Boolean) -> Unit = {},
    val onTransitionFadeThenRiseChange: (Boolean) -> Unit = {},
    val onPlayerCarLayoutChange: (Boolean) -> Unit = {},
    val onPlayerNextThreeChange: (Boolean) -> Unit = {},
    val onLikeGesturesChange: (Boolean) -> Unit = {},
    val onShowRecentlyAddedChange: (Boolean) -> Unit = {},
    val onMusicViewModeChange: (org.tegro.yamp.domain.model.ViewMode) -> Unit = {},
    val onOpenEqualizer: () -> Unit = {},
    val onOpenPowerampEqualizer: () -> Unit = {},
    val onStartMusicChange: (StartMusic) -> Unit = {},
    val onClaimMediaOnStartChange: (Boolean) -> Unit = {},
    val onBluetoothAutoplayChange: (Boolean) -> Unit = {},
    val onSkipExplicitChange: (Boolean) -> Unit = {},
    val onListeningHistoryChange: (Boolean) -> Unit = {},
    val onStreamCacheChange: (Int) -> Unit = {},
    val onClearStreamCache: () -> Unit = {},
    val onDownloadAll: () -> Unit = {},
    val onUpgradeDownloads: () -> Unit = {},
    val onDownloadsOnCardChange: (Boolean) -> Unit = {},
    /** Settings → Developer: «Clear cached library lists». */
    val onClearLibraryLists: () -> Unit = {},
    /** The songs of an opened row, in its order. */
    val downloadTracks: suspend (Long) -> List<DownloadTrackRow> = { emptyList() },
    /** About how many bytes removing the row frees. */
    val downloadFreed: suspend (Long) -> Long = { 0L },
    val onRemoveDownload: (Long) -> Unit = {},
    val onRemoveAllDownloads: () -> Unit = {},
    val onRetryDownload: (String) -> Unit = {},
    val onStartPageChange: (StartPage) -> Unit = {},
    val onExpandPlayerChange: (Boolean) -> Unit = {},
    val onSwipeToCloseChange: (Boolean) -> Unit = {},
    val onSteeringWheelChange: (Boolean) -> Unit = {},
    val onCarClockChange: (Boolean) -> Unit = {},
    val onUiScaleAutoChange: (Boolean) -> Unit = {},
    val onUiScaleManualChange: (Float) -> Unit = {},
    val onLanguageChange: (org.tegro.yamp.AppLanguage) -> Unit = {},
    val onAnimationModeChange: (AnimationMode) -> Unit = {},
    val onDeveloperSectionChange: (Boolean) -> Unit = {},
    val onAllowYandexWithoutPlusChange: (Boolean) -> Unit = {},
    /** "Hide section": hides it and turns its option off. */
    val onHideDeveloper: () -> Unit = {}
)
