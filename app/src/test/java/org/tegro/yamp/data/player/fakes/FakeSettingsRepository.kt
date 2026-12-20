package org.tegro.yamp.data.player.fakes

import kotlinx.coroutines.flow.MutableStateFlow
import org.tegro.yamp.domain.model.AnimationMode
import org.tegro.yamp.domain.model.StartMusic
import org.tegro.yamp.domain.model.StartPage
import org.tegro.yamp.domain.repository.SettingsRepository

/** Every setting as a state flow the test can change; defaults as in the app, except no log file. */
class FakeSettingsRepository : SettingsRepository {
    override val isDarkTheme = MutableStateFlow(true)
    override val autoDownloadLikedTracks = MutableStateFlow(false)
    override val crossfadeMs = MutableStateFlow(SettingsRepository.DEFAULT_CROSSFADE_MS)
    override val playPauseMs = MutableStateFlow(SettingsRepository.DEFAULT_PLAY_PAUSE_MS)
    override val seekMs = MutableStateFlow(SettingsRepository.DEFAULT_SEEK_MS)
    override val steeringWheelOnLeft = MutableStateFlow(SettingsRepository.DEFAULT_STEERING_WHEEL_ON_LEFT)
    override val uiScaleAuto = MutableStateFlow(SettingsRepository.DEFAULT_UI_SCALE_AUTO)
    override val uiScaleManual = MutableStateFlow(SettingsRepository.DEFAULT_UI_SCALE)
    override val skippedUpdateVersion = MutableStateFlow<String?>(null)
    override val streamCacheMb = MutableStateFlow(SettingsRepository.DEFAULT_STREAM_CACHE_MB)
    override val compatibleSound = MutableStateFlow<Boolean?>(null)
    override val startMusic = MutableStateFlow(StartMusic.OFF)
    override val claimMediaOnStart = MutableStateFlow(false)
    override val startPage = MutableStateFlow(StartPage.LAST)
    override val lastTab = MutableStateFlow<String?>(null)
    override val expandPlayerOnPlay = MutableStateFlow(false)
    override val swipeToCloseMiniPlayer = MutableStateFlow(false)
    override val carClock = MutableStateFlow(false)
    override val showRecentlyAdded = MutableStateFlow(true)
    override val musicViewMode = MutableStateFlow(org.tegro.yamp.domain.model.ViewMode.LIST)
    override val animationMode = MutableStateFlow(AnimationMode.AUTO)
    override val normalizeVolume = MutableStateFlow(false)
    override val bluetoothAutoplay = MutableStateFlow(false)
    override val skipExplicit = MutableStateFlow(false)
    override val downloadsOnSdCard = MutableStateFlow(false)
    override val diagnosticLog = MutableStateFlow(false)
    override val anrWatchdog = MutableStateFlow(false)
    override val duckForAnnouncements = MutableStateFlow(true)
    override val groupQueuesByAccount = MutableStateFlow(true)
    override val listeningHistory = MutableStateFlow(true)
    override val developerSection = MutableStateFlow(false)
    override val allowYandexWithoutPlus = MutableStateFlow(false)
    override suspend fun setDeveloperSection(enabled: Boolean) { developerSection.value = enabled }
    override suspend fun setAllowYandexWithoutPlus(enabled: Boolean) { allowYandexWithoutPlus.value = enabled }

    override suspend fun setDarkTheme(enabled: Boolean) { isDarkTheme.value = enabled }
    override suspend fun setAutoDownloadLikedTracks(enabled: Boolean) { autoDownloadLikedTracks.value = enabled }
    override suspend fun setCrossfadeMs(ms: Int) { crossfadeMs.value = ms }
    override suspend fun setPlayPauseMs(ms: Int) { playPauseMs.value = ms }
    override suspend fun setSeekMs(ms: Int) { seekMs.value = ms }
    override suspend fun setSteeringWheelOnLeft(onLeft: Boolean) { steeringWheelOnLeft.value = onLeft }
    override suspend fun setUiScaleAuto(enabled: Boolean) { uiScaleAuto.value = enabled }
    override suspend fun setUiScaleManual(scale: Float) { uiScaleManual.value = scale }
    override suspend fun setSkippedUpdateVersion(version: String?) { skippedUpdateVersion.value = version }
    override suspend fun setStreamCacheMb(megabytes: Int) { streamCacheMb.value = megabytes }
    override suspend fun setCompatibleSound(enabled: Boolean) { compatibleSound.value = enabled }
    override suspend fun setClaimMediaOnStart(enabled: Boolean) { claimMediaOnStart.value = enabled }
    override suspend fun setStartMusic(value: StartMusic) { startMusic.value = value }
    override suspend fun setStartPage(value: StartPage) { startPage.value = value }
    override suspend fun setLastTab(route: String) { lastTab.value = route }
    override suspend fun setExpandPlayerOnPlay(enabled: Boolean) { expandPlayerOnPlay.value = enabled }
    override suspend fun setSwipeToCloseMiniPlayer(enabled: Boolean) { swipeToCloseMiniPlayer.value = enabled }
    override suspend fun setCarClock(enabled: Boolean) { carClock.value = enabled }
    override suspend fun setShowRecentlyAdded(enabled: Boolean) { showRecentlyAdded.value = enabled }
    override suspend fun setMusicViewMode(value: org.tegro.yamp.domain.model.ViewMode) { musicViewMode.value = value }
    override suspend fun setAnimationMode(value: AnimationMode) { animationMode.value = value }
    override suspend fun setNormalizeVolume(enabled: Boolean) { normalizeVolume.value = enabled }
    override suspend fun setBluetoothAutoplay(enabled: Boolean) { bluetoothAutoplay.value = enabled }
    override suspend fun setSkipExplicit(enabled: Boolean) { skipExplicit.value = enabled }
    override suspend fun setDownloadsOnSdCard(enabled: Boolean) { downloadsOnSdCard.value = enabled }
    override suspend fun setDiagnosticLog(enabled: Boolean) { diagnosticLog.value = enabled }
    override suspend fun setAnrWatchdog(enabled: Boolean) { anrWatchdog.value = enabled }
    override suspend fun setDuckForAnnouncements(enabled: Boolean) { duckForAnnouncements.value = enabled }
    override val resumeWhenQuiet = MutableStateFlow(true)
    override suspend fun setResumeWhenQuiet(enabled: Boolean) { resumeWhenQuiet.value = enabled }
    override val transitionFadeThenRise = MutableStateFlow(false)
    override suspend fun setTransitionFadeThenRise(enabled: Boolean) { transitionFadeThenRise.value = enabled }
    override val playerCarLayout = MutableStateFlow(false)
    override suspend fun setPlayerCarLayout(enabled: Boolean) { playerCarLayout.value = enabled }
    override val playerNextThree = MutableStateFlow(false)
    override suspend fun setPlayerNextThree(enabled: Boolean) { playerNextThree.value = enabled }
    override val likeGestures = MutableStateFlow(false)
    override suspend fun setLikeGestures(enabled: Boolean) { likeGestures.value = enabled }
    override suspend fun setGroupQueuesByAccount(enabled: Boolean) { groupQueuesByAccount.value = enabled }
    override suspend fun setListeningHistory(enabled: Boolean) { listeningHistory.value = enabled }
    override val accountAutoDownloads = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    override suspend fun setAccountAutoDownload(account: String, enabled: Boolean) {
        accountAutoDownloads.value = accountAutoDownloads.value + (SettingsRepository.accountAutoDownloadKey(account) to enabled)
    }
    override val foldedGroups = MutableStateFlow<Set<String>>(emptySet())
    override suspend fun setGroupFolded(account: String, kind: String, group: String, folded: Boolean) {
        val key = SettingsRepository.groupFoldKey(account, kind, group)
        foldedGroups.value = if (folded) foldedGroups.value + key else foldedGroups.value - key
    }
}
