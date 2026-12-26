package org.tegro.yamp.presentation.main

import org.tegro.yamp.presentation.player.look
import org.tegro.yamp.presentation.player.CoverNeighbours
import org.tegro.yamp.presentation.player.coverNeighbours
import org.tegro.yamp.presentation.player.previousCoverTrack
import kotlinx.coroutines.launch
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import org.tegro.yamp.domain.model.AnimationMode
import org.tegro.yamp.presentation.main.components.DockScrim
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.presentation.main.components.rememberSettingsWindow
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import org.tegro.yamp.presentation.hifi.LocalLinkState
import org.tegro.yamp.utils.CoverSize
import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.presentation.account.AccountViewModel
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.presentation.crash.CrashLogViewModel
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.HiFiMotion
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.hifi.LocalHiFiLite
import org.tegro.yamp.presentation.hifi.TintMath
import org.tegro.yamp.presentation.hifi.rememberArtworkTint
import org.tegro.yamp.presentation.hifi.rememberHiFiLite
import org.tegro.yamp.presentation.main.components.FloatingGlassBottomBar
import org.tegro.yamp.presentation.main.components.DockBottomGap
import org.tegro.yamp.presentation.main.components.DockClearance
import org.tegro.yamp.presentation.main.components.FloatingGlassDock
import org.tegro.yamp.presentation.main.components.LocalTrackMenu
import org.tegro.yamp.presentation.player.QueueModes
import org.tegro.yamp.presentation.queues.LocalQueueSwitcher
import org.tegro.yamp.presentation.queues.QueueSwitcherHost
import org.tegro.yamp.presentation.queues.QueueSwitcherLauncher
import org.tegro.yamp.presentation.queues.QueueSwitcherViewModel
import org.tegro.yamp.presentation.main.components.MainTab
import org.tegro.yamp.presentation.main.components.LinkBannerOverlay
import org.tegro.yamp.presentation.main.components.MiniPlayer
import org.tegro.yamp.presentation.main.components.TrackMenuLauncher
import org.tegro.yamp.presentation.player.FullScreenPlayer
import org.tegro.yamp.presentation.player.QualityDetailsDialog
import org.tegro.yamp.presentation.player.playerSourceLabelRes
import org.tegro.yamp.presentation.radio.RadioViewModel
import org.tegro.yamp.presentation.update.UpdateViewModel
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.utils.LocalStreamQuality
import org.tegro.yamp.utils.toCoverUrl
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

private const val PLAYER_COVER_KEY = "player_cover"

/** How long a request to open the player waits for a restored session's track. */
private const val OPEN_PLAYER_WAIT_MS = 5_000L

/**
 * The app's frame: the tab content, the floating mini-player and tab bar, the full-screen player and
 * the dialogs. Only what all of them share is collected here (the playing track, play state, likes);
 * every tab collects its own state, so a change on one tab does not recompose the others.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onNavigateToAuth: () -> Unit = {},
    openPlayerSignal: Int = 0,
    /** This opening of the app (MainActivity): the music on launch is started once for it. */
    launch: Long = 0L,
    /** A home screen widget asks to start the music (the wave) / to open a tab; answered once, then handed back. */
    startAsk: Boolean = false,
    onStartAskHandled: () -> Unit = {},
    tabAsk: String? = null,
    onTabAskHandled: () -> Unit = {},
    accountVm: AccountViewModel = hiltViewModel(),
    searchVm: SearchViewModel = hiltViewModel(),
    playlistsVm: PlaylistsViewModel = hiltViewModel(),
    radioVm: RadioViewModel = hiltViewModel(),
    updateVm: UpdateViewModel = hiltViewModel(),
    catalogVm: CatalogViewModel = hiltViewModel(),
    crashVm: CrashLogViewModel = hiltViewModel(),
    queuesVm: QueueSwitcherViewModel = hiltViewModel(),
    downloadsVm: org.tegro.yamp.presentation.download.DownloadsViewModel = hiltViewModel()
) {
    val currentTrack by viewModel.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val isBuffering by viewModel.isBuffering.collectAsStateWithLifecycle()
    val currentSource by viewModel.currentSource.collectAsStateWithLifecycle()
    val likedByAccount by viewModel.likedIdsByAccount.collectAsStateWithLifecycle()
    // The hearts of a page or a row's menu are its account's (5a-5)
    val likedIn: (org.tegro.yamp.domain.account.AccountId) -> Set<String> = { account -> likedIdsIn(account, likedByAccount) }
    val favoriteStationIds by radioVm.favoriteStationIds.collectAsStateWithLifecycle()
    val streamQuality by viewModel.streamQuality.collectAsStateWithLifecycle()
    val linkState by viewModel.linkState.collectAsStateWithLifecycle()
    val linkBanner by viewModel.linkBanner.collectAsStateWithLifecycle()
    // The downloaded badge and the offline grey of every track row, from in-memory sets (5a-6)
    val marksVm: TrackMarksViewModel = hiltViewModel()
    val markedDownloads by marksVm.marks.downloaded.collectAsStateWithLifecycle()
    val cacheTick by marksVm.marks.cacheTick.collectAsStateWithLifecycle()
    val trackMarks = remember(markedDownloads, cacheTick, linkState) {
        org.tegro.yamp.presentation.main.components.TrackMarkState(
            markedDownloads, linkState == org.tegro.yamp.data.player.LinkState.NONE, cacheTick, marksVm.marks::inCache
        )
    }
    val catalogStack by catalogVm.stack.collectAsStateWithLifecycle()
    val catalogTab by catalogVm.stackTab.collectAsStateWithLifecycle()
    val parkedPages by catalogVm.parked.collectAsStateWithLifecycle()
    val musicViewMode by viewModel.musicViewMode.collectAsStateWithLifecycle()
    // A Yandex account is signed in: the first tab is My Wave, else a plain Home (Jellyfin only)
    val isAuthorizedYandex by viewModel.hasYandex.collectAsStateWithLifecycle()
    val radioStations by radioVm.stations.collectAsStateWithLifecycle()
    // Progress ticks 10× a second: the State is handed out as `{ progressState.value }` and read only where
    // it is drawn, so nothing here recomposes on a tick
    val progressState = viewModel.progress.collectAsStateWithLifecycle()
    val progress = remember(progressState) { { progressState.value } }
    // The next track's state and the loaded part: read only where a Next button or a progress bar draws them
    val bufferedState = viewModel.bufferedProgress.collectAsStateWithLifecycle()
    val nextTrackState = viewModel.nextTrack.collectAsStateWithLifecycle()
    val seekLockState = viewModel.seekLock.collectAsStateWithLifecycle()
    val playbackAux = remember(bufferedState, nextTrackState, seekLockState) {
        org.tegro.yamp.presentation.player.PlaybackAux(
            next = { nextTrackState.value.look() },
            buffered = { bufferedState.value },
            seekLock = { seekLockState.value }
        )
    }

    // The heart of the playing track is the playing entry's account's: what a press writes to
    val playingAccount by viewModel.playingAccount.collectAsStateWithLifecycle()
    val trackLiked = playingLiked(currentTrack, playingAccount, likedByAccount)
    val now = NowPlaying(currentTrack, isPlaying, isBuffering, currentSource, playingAccount, trackLiked)

    // The tab chosen in this session; before any choice, the one the settings open on
    var chosenTab by rememberSaveable { mutableStateOf<MainTab?>(null) }
    val startTab by viewModel.startTab.collectAsStateWithLifecycle()
    // "Player" is not a page (the car screen is retired): it opens the player over the first tab
    val currentTab = (chosenTab ?: startTab ?: MainTab.HOME).takeIf { it != MainTab.PLAYER } ?: MainTab.HOME
    val tabKnown = chosenTab != null || startTab != null
    LaunchedEffect(currentTab, tabKnown) { if (tabKnown) viewModel.rememberTab(currentTab) }
    LaunchedEffect(launch) { viewModel.applyStartMusic(launch) }
    val swipeToClose by viewModel.swipeToCloseMiniPlayer.collectAsStateWithLifecycle()
    val animationMode by viewModel.animationMode.collectAsStateWithLifecycle()
    // Saveable: a rotation recreates the screen and must not throw the user back out of the player
    var isPlayerExpanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // A tap on a widget or the notification may come before a restored session has a track: wait for it a while
    LaunchedEffect(openPlayerSignal) {
        if (openPlayerSignal <= 0) return@LaunchedEffect
        val hasTrack = viewModel.currentTrack.value != null ||
            withTimeoutOrNull(OPEN_PLAYER_WAIT_MS) { viewModel.currentTrack.first { it != null } } != null
        if (hasTrack) isPlayerExpanded = true
    }
    // "Open the player when the music starts": only for music the user started. Each start once, and only a fresh
    // one: a start made before this screen listened still counts, a previous opening's does not
    var handledStart by rememberSaveable { androidx.compose.runtime.mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        viewModel.musicStarts.collect { start ->
            if (start == null || start.id <= handledStart) return@collect
            handledStart = start.id
            val fresh = org.tegro.yamp.data.player.PlayRequests.isFresh(start, android.os.SystemClock.elapsedRealtime())
            if (fresh && viewModel.expandsOnPlay()) isPlayerExpanded = true
        }
    }
    // The "Player" tab (or "open on: Player"): the player opens as soon as there is something in it; with nothing
    // on, the active queue starts first
    var playerPending by rememberSaveable { mutableStateOf(false) }
    val openPlayerTab: () -> Unit = {
        if (viewModel.currentTrack.value != null) isPlayerExpanded = true
        else {
            playerPending = true
            viewModel.togglePlayPause()
        }
    }
    LaunchedEffect(startTab) { if (startTab == MainTab.PLAYER && chosenTab == null) openPlayerTab() }
    LaunchedEffect(currentTrack != null, playerPending) {
        if (playerPending && currentTrack != null) {
            playerPending = false
            isPlayerExpanded = true
        }
    }
    val navigate: (MainTab) -> Unit = { if (it == MainTab.PLAYER) openPlayerTab() else chosenTab = it }
    // The widget's empty state offers the wave only with a Yandex account; its start is the Home knob's own, and
    // like the knob it counts as switching music on (the player may open). Music already playing is left alone
    LaunchedEffect(startAsk) {
        if (!startAsk) return@LaunchedEffect
        onStartAskHandled()
        if (!viewModel.isPlaying.value) viewModel.homeKnob(wavePage = true, pagePlays = false)
    }
    LaunchedEffect(tabAsk) {
        if (tabAsk == null) return@LaunchedEffect
        onTabAskHandled()
        // An explicit tab wins over a player start that was still waiting for a track
        playerPending = false
        MainTab.ofRoute(tabAsk)?.let { tab ->
            if (tab != MainTab.PLAYER) isPlayerExpanded = false
            navigate(tab)
        }
    }
    // Nothing to show any more: a stale "expanded" would open an empty player with the next track. Only a track that
    // went away closes it — not the brief "no track yet" while a restored session loads after the app comes back
    // (the player was open, and it must stay open).
    var hadTrack by remember { mutableStateOf(false) }
    LaunchedEffect(currentTrack == null) {
        if (PlayerOpenRule.closesPlayer(hadTrack, hasTrack = currentTrack != null)) isPlayerExpanded = false
        if (currentTrack != null) hadTrack = true
    }
    // Settings and its page live above the tabs and are saved: an add-account flow comes back to Settings → Accounts (D117)
    val settingsWindow = rememberSettingsWindow()
    // "This device": its add flow or its Sources, while open
    var localFlow by remember { mutableStateOf<org.tegro.yamp.presentation.sources.LocalStart?>(null) }
    // "Add account" asks where the music is: Yandex or Jellyfin (Phase 4 step 21)
    var showAddAccount by remember { mutableStateOf(false) }
    var showCrashLog by remember { mutableStateOf(false) }
    var qualityDetails by remember { mutableStateOf<PlaybackController.QualityDetails?>(null) }
    // The wide player's ⋮ → quality: the playing account's quality sheet (account key, name, is Jellyfin)
    var accountQualityFor by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }
    var trackMenu by remember { mutableStateOf<TrackMenuRequest?>(null) }
    val trackMenuLauncher = remember {
        TrackMenuLauncher { track, playlist, account -> trackMenu = TrackMenuRequest(track, playlist, pickPlaylist = false, account = account) }
    }
    val queueSwitcherLauncher = remember(queuesVm) { QueueSwitcherLauncher { queuesVm.open(it) } }
    // Album / artist actions: a long press on one, or the ⋮ of its page
    var mediaMenu by remember { mutableStateOf<org.tegro.yamp.presentation.media.MediaTarget?>(null) }
    val mediaMenuLauncher = remember { org.tegro.yamp.presentation.media.MediaMenuLauncher { mediaMenu = it } }
    val mediaScope = androidx.compose.runtime.rememberCoroutineScope()
    val catalogActions = remember(catalogVm, viewModel, playlistsVm) {
        CatalogActions(
            // A page the player's ⋮ opened closes onto the player, not onto the screen the player came from
            onBack = {
                val fromPlayer = catalogVm.stack.value.lastOrNull()?.fromPlayer == true
                catalogVm.back()
                if (fromPlayer) isPlayerExpanded = true
            },
            onRetry = { catalogVm.retry() },
            onPlay = { tracks, trackId, shuffle -> catalogVm.play(tracks, trackId, shuffle) },
            onOpen = { catalogVm.open(it) },
            onLoadMore = { catalogVm.loadMore() },
            onToggleLike = { track, account -> viewModel.toggleLike(track, account) },
            onSetGroupFolded = { account, kind, group, folded -> viewModel.setGroupFolded(account.value, kind, group, folded) },
            onAddToEnd = viewModel::addToEnd,
            fitsActiveQueue = viewModel::fitsActiveQueue,
            playlistOps = playlistsVm::supports,
            playlistEditable = playlistsVm::canEdit,
            playlistReason = playlistsVm::unavailableReason,
            onCreatePlaylist = { account, title -> playlistsVm.create(title, account = account) },
            onDownloadLikes = downloadsVm::downloadLikes,
            onCancelDownload = downloadsVm::cancelLikes,
            onPlaySection = { tracks, trackId, shuffle -> catalogVm.playSection(tracks, trackId, shuffle) }
        )
    }
    val folderActions = remember(catalogVm) {
        org.tegro.yamp.presentation.folders.FolderActions(
            onPlay = catalogVm::playFolder,
            onOpen = { catalogVm.open(it) },
            onJump = catalogVm::jumpTo,
            onPlayTracks = { _, tracks, id -> catalogVm.play(tracks, id) }
        )
    }
    val folderPins by catalogVm.pins.collectAsStateWithLifecycle()
    val allAccountTags by viewModel.accountTags.collectAsStateWithLifecycle()
    val startQuestion by viewModel.startQuestion.collectAsStateWithLifecycle()
    // Another tab: the catalog pages belong to where they were opened; the Music tab keeps its list page (5a-5)
    LaunchedEffect(currentTab, tabKnown) { if (tabKnown) catalogVm.showTab(currentTab.route) }
    // Settings belongs to the Music tab: a widget or the notification leading elsewhere closes it
    LaunchedEffect(currentTab, tabKnown) { if (tabKnown && currentTab != MainTab.LIBRARY) settingsWindow.close() }
    InstallDownloadedUpdateOnResume(updateVm)
    PrefetchCovers(viewModel, currentTrack)

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    // One tint for the whole app: the playing cover, or the station's brand colours on air
    val autoLite = rememberHiFiLite()
    val lite = when (animationMode) {
        AnimationMode.FULL -> false
        AnimationMode.MINIMUM -> true
        else -> autoLite
    }
    val stationTint = remember(currentTrack?.id, radioStations) {
        val track = currentTrack
        if (track?.isRadio != true) null
        else radioStations.firstOrNull { it.id == track.id.removePrefix("radio_") }?.let {
            ArtworkTint(Color(TintMath.normalize(it.brandColorStart.toInt())), Color(TintMath.normalize(it.brandColorEnd.toInt())))
        }
    }
    val coverForTint = if (currentTrack?.isRadio == true) null else currentTrack?.coverUri.toCoverUrl(CoverSize.Small)
    val appTint = rememberArtworkTint(coverForTint, stationTint, playingAccount)
    val tabStates = rememberSaveableStateHolder()
    val pageStates = rememberSaveableStateHolder()
    val contentBottom = if (isLandscape) DockClearance else if (currentTrack != null) 168.dp else 100.dp
    // On a side a notch or a three-button bar sits next to the page, and the pages run edge to edge
    val sideInsets = WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)
    // The mini-player stays out of the way on the first tab while that page already shows what plays (D49)
    val activeQueue by viewModel.activeQueue.collectAsStateWithLifecycle()
    // Home with Jellyfin groups scrolled past its hero: the mini player comes back (canvas `hj-home-c-scroll`)
    var homeHeroHidden by remember { mutableStateOf(false) }
    // The mini-player stays out of the way on the first tab while that page already shows what plays (D49) — but a
    // catalog page over it is not that page, so the mini-player comes back there
    val showMini = currentTrack != null && (
        catalogStack.isNotEmpty() ||
            !(currentTab == MainTab.HOME && homePagePlays(homeModeOf(activeQueue), now) && !homeHeroHidden)
        )
    val snackbar = remember { SnackbarHostState() }
    val openPlayer = { isPlayerExpanded = true }
    // The Plus gate (D101): the active queue's account has no Plus — the player and the radio say so
    val plusBlocked by viewModel.plusBlocked.collectAsStateWithLifecycle()
    val noBrowser = stringResource(org.tegro.yamp.R.string.plus_no_browser)
    val plusBlock = rememberPlusBlock(
        blocked = plusBlocked, activeQueueAccount = activeQueue?.queue?.account, tags = allAccountTags,
        onQueues = { queuesVm.open(org.tegro.yamp.presentation.queues.QueueSwitcherRequest.Switch()) },
        onAddSource = { showAddAccount = true },
        onNoBrowser = { mediaScope.launch { snackbar.showSnackbar(noBrowser) } }
    )

    val absentVolumes by accountVm.absentVolumes.collectAsStateWithLifecycle()
    val signInAgain = rememberSignInAgain(viewModel, accountVm, onSignInYandex = onNavigateToAuth)
    CompositionLocalProvider(
        org.tegro.yamp.presentation.account.LocalSignInAgain provides signInAgain,
        // Covers are asked for with the playing account's token unless a page or a row names its own (R2-10)
        org.tegro.yamp.presentation.common.LocalCoverOwner provides playingAccount,
        org.tegro.yamp.presentation.sources.LocalAbsentVolumes provides absentVolumes,
        LocalStreamQuality provides streamQuality,
        LocalLinkState provides linkState,
        LocalTrackMenu provides trackMenuLauncher,
        org.tegro.yamp.presentation.main.components.LocalTrackHearts provides viewModel.trackHearts,
        org.tegro.yamp.presentation.media.LocalItemHearts provides viewModel.itemHearts,
        org.tegro.yamp.presentation.main.components.LocalTrackMarks provides trackMarks,
        LocalQueueSwitcher provides queueSwitcherLauncher,
        org.tegro.yamp.presentation.common.LocalPlusBlock provides plusBlock,
        org.tegro.yamp.presentation.main.components.LocalWaveTab provides isAuthorizedYandex,
        org.tegro.yamp.presentation.media.LocalMediaMenu provides mediaMenuLauncher,
        LocalHiFiLite provides lite,
        LocalArtworkTint provides appTint,
        org.tegro.yamp.presentation.player.LocalPlaybackAux provides playbackAux
    ) {
        SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
            val sharedScope = this
            Box(modifier = Modifier.fillMaxSize()) {
                // One living background under every tab: it does not blink when tabs change
                HiFiBackdrop(coverUrl = coverForTint, grain = false)
                // Nothing until the start tab is known: no other tab flashes on the way
                if (tabKnown) AnimatedContent(
                    targetState = currentTab,
                    transitionSpec = {
                        (fadeIn(HiFiMotion.standard()) + slideInVertically(HiFiMotion.standard()) { it / 100 }) togetherWith
                            fadeOut(HiFiMotion.quick())
                    },
                    label = "tabs",
                    modifier = Modifier.fillMaxSize()
                ) { tab ->
                    tabStates.SaveableStateProvider(tab.route) {
                        // An artist or album page covers the tab until Back (or another tab) closes it. Pages
                        // slide in from the right as they open and back out to the right on Back.
                        val pages = org.tegro.yamp.presentation.catalog.catalogPagesFor(tab.route, catalogTab, catalogStack, parkedPages)
                        val depth = pages.size
                        AnimatedContent(
                            targetState = depth to pages.lastOrNull(),
                            contentKey = { (_, page) -> page?.page },
                            transitionSpec = { catalogTransition(forward = targetState.first > initialState.first, lite = lite) },
                            label = "catalog_page",
                            modifier = if (isLandscape) Modifier.windowInsetsPadding(sideInsets) else Modifier
                        ) { (depthNow, catalogTop) ->
                        pageStates.SaveableStateProvider("${tab.route}:" + (if (catalogTop != null) "page:${depthNow - 1}:${catalogTop.page}" else "root")) {
                        if (catalogTop != null) CompositionLocalProvider(
                            org.tegro.yamp.presentation.common.LocalCoverOwner provides catalogTop.page.account
                        ) {
                            // Read here: a file saved recomposes the page, not the whole app
                            val downloadedIds by catalogVm.downloadedIds.collectAsStateWithLifecycle()
                            // The badge set stays a State (the rows read it) and the folded groups are read here too: only the page redraws
                            val downloadedItems = catalogVm.downloadedItems.collectAsStateWithLifecycle()
                            val foldedGroups by viewModel.foldedGroups.collectAsStateWithLifecycle()
                            val pageScreen: @Composable () -> Unit = {
                                CatalogPageScreen(
                                    state = catalogTop,
                                    currentTrackId = now.trackId,
                                    isPlaying = isPlaying,
                                    likedTrackIds = likedIn(catalogTop.page.account),
                                    contentBottom = contentBottom,
                                    actions = catalogActions,
                                    downloadedItems = downloadedItems,
                                    foldedGroups = foldedGroups,
                                    folderPins = folderPins,
                                    accountTags = allAccountTags,
                                    folderActions = folderActions,
                                    viewMode = musicViewMode,
                                    downloadedTrackIds = downloadedIds
                                )
                            }
                            // A playlist of any account is edited from the same screen (5a-4), by what its account supports
                            if (catalogTop.page is CatalogPage.Playlist) {
                                CatalogPlaylistPage(
                                    state = catalogTop,
                                    playlistsVm = playlistsVm,
                                    actions = catalogActions,
                                    currentTrackId = now.trackId,
                                    isPlaying = isPlaying,
                                    likedTrackIds = likedIn(catalogTop.page.account),
                                    downloadedTrackIds = downloadedIds,
                                    contentBottom = contentBottom,
                                    accountName = allAccountTags.firstOrNull { it.key == catalogTop.page.account.value }?.name,
                                    fallback = pageScreen
                                )
                            } else pageScreen()
                        } else when (tab) {
                            MainTab.HOME -> HomeTab(
                                viewModel, now, progress, isLandscape, contentBottom,
                                clearBottomEdge = !showMini,
                                onOpenPlayer = if (currentTrack != null) openPlayer else null,
                                onOpenTab = navigate,
                                onOpenPage = { catalogVm.open(it) },
                                onPlayFolder = catalogVm::playFolder,
                                onHeroHidden = { homeHeroHidden = it },
                                onMessage = { text -> mediaScope.launch { snackbar.showSnackbar(text) } }
                            )
                            MainTab.SEARCH -> SearchTab(viewModel, searchVm, catalogVm, now)
                            MainTab.LIBRARY -> LibraryTab(
                                viewModel, accountVm, updateVm, crashVm, now,
                                settingsWindow = settingsWindow,
                                onOpenCrashLog = { showCrashLog = true },
                                onAddAccount = { showAddAccount = true },
                                onOpenLocal = { localFlow = org.tegro.yamp.presentation.sources.LocalStart.SOURCES },
                                onOpenPage = { catalogVm.open(it) },
                                onMessage = { text -> mediaScope.launch { snackbar.showSnackbar(text) } }
                            )
                            MainTab.RADIO -> RadioTab(viewModel, radioVm, now)
                            MainTab.PLAYER -> Unit
                        }
                        }
                        }
                    }
                }

                // Floating navigation and mini-player
                run {
                    val mini: @Composable () -> Unit = {
                        val track = currentTrack
                        if (showMini && track != null) {
                            AnimatedVisibility(
                                visible = !isPlayerExpanded,
                                enter = fadeIn(HiFiMotion.standard()),
                                exit = fadeOut(HiFiMotion.quick())
                            ) {
                                MiniPlayer(
                                    track = track,
                                    isPlaying = isPlaying,
                                    isLoading = isBuffering,
                                    progress = progress,
                                    onPlayPauseClick = { viewModel.togglePlayPause() },
                                    onNextClick = { viewModel.playNext() },
                                    onClick = openPlayer,
                                    onDismiss = { viewModel.stopAndClearPlayer() },
                                    swipeToDismiss = swipeToClose,
                                    coverModifier = Modifier.sharedCover(sharedScope, this, enabled = !lite && !track.isRadio)
                                )
                            }
                        }
                    }
                    // The Music tab's dot while files are fetched or wait (5c-1): a Boolean, so the page does not redraw with the progress
                    val downloadDot by viewModel.downloadDot.collectAsStateWithLifecycle()
                    if (isLandscape) {
                        DockScrim(Modifier.align(Alignment.BottomStart), tabsOnly = !showMini)
                        FloatingGlassDock(
                            currentRoute = currentTab.route,
                            onNavigate = navigate,
                            downloadDot = downloadDot,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .windowInsetsPadding(sideInsets)
                                .navigationBarsPadding()
                                .padding(start = 16.dp, end = 16.dp, bottom = DockBottomGap),
                            player = mini
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                                .fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (showMini) {
                                mini()
                                Spacer(modifier = Modifier.height(10.dp))
                            }
                            FloatingGlassBottomBar(currentRoute = currentTab.route, onNavigate = navigate, downloadDot = downloadDot)
                        }
                    }
                }

                AnimatedVisibility(
                    visible = isPlayerExpanded,
                    enter = fadeIn(HiFiMotion.large()) + slideInVertically(HiFiMotion.large()) { it / 6 },
                    exit = fadeOut(HiFiMotion.standard()) + slideOutVertically(HiFiMotion.standard()) { it / 6 },
                    modifier = Modifier.fillMaxSize()
                ) {
                    val track = currentTrack
                    if (track != null) {
                        PlayerHost(
                            track = track,
                            now = now,
                            favoriteStationIds = favoriteStationIds,
                            progress = progress,
                            viewModel = viewModel,
                            radioVm = radioVm,
                            onCollapse = { isPlayerExpanded = false },
                            onSearch = {
                                isPlayerExpanded = false
                                chosenTab = MainTab.SEARCH
                            },
                            // The playing entry's account (D115): an offline mix entry's can differ from the queue's
                            onAddToPlaylist = { now.account?.let { trackMenu = TrackMenuRequest(track, null, pickPlaylist = true, account = it) } },
                            // The ⋮ menu's "Add to playlist": whenever that account can take it (This device too)
                            canAddToPlaylist = now.account?.let { playlistsVm.canAddToPlaylist(track, it) } == true,
                            onQualityClick = { qualityDetails = viewModel.qualityDetails() },
                            onAccountQuality = { accountQualityFor = it },
                            coverModifier = Modifier.sharedCover(sharedScope, this, enabled = !lite && !track.isRadio),
                            onOpenAlbum = {
                                val depth = catalogVm.stack.value.size
                                // The playing entry's account (two users on one server share refs)
                                now.account?.let { catalogVm.openTrackAlbum(track, it) }
                                // Only a page that really opened takes the player's place
                                if (catalogVm.stack.value.size > depth) isPlayerExpanded = false
                            },
                            onOpenArtist = {
                                val depth = catalogVm.stack.value.size
                                now.account?.let { catalogVm.openTrackArtist(track, it) }
                                if (catalogVm.stack.value.size > depth) isPlayerExpanded = false
                            },
                            shown = transition.targetState == androidx.compose.animation.EnterExitState.Visible
                        )
                    }
                }

                // A queue that cannot go on without a link (the playing or the next track is not available offline, or its server is
                // silent): a sticky banner, bottom while the player is closed, top while it is open; the ✕ closes it for this queue
                LinkBannerOverlay(
                    state = linkBanner,
                    playerOpen = isPlayerExpanded,
                    onRetry = { viewModel.retryPlay() },
                    onOffline = { viewModel.playOfflineMix() },
                    onDismiss = { viewModel.dismissLinkBanner() }
                )

                // Playback and playlist errors ("no connection", "station unavailable"), above the mini-player
                val lifecycleOwner = LocalLifecycleOwner.current
                val refusalTexts = mapOf(
                    org.tegro.yamp.R.string.playlist_msg_unavailable to stringResource(org.tegro.yamp.R.string.playlist_msg_unavailable),
                    org.tegro.yamp.R.string.fav_msg_forbidden to stringResource(org.tegro.yamp.R.string.fav_msg_forbidden),
                    org.tegro.yamp.R.string.fav_msg_unsupported to stringResource(org.tegro.yamp.R.string.fav_msg_unsupported),
                    org.tegro.yamp.R.string.fav_msg_failed to stringResource(org.tegro.yamp.R.string.fav_msg_failed)
                )
                LaunchedEffect(lifecycleOwner) {
                    // Collected only while visible, so a message raised in the background falls back to a toast
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        // A favourite the service refuses (no Plus, not allowed, not supported, failed) puts the heart back and says why
                        val refusals = viewModel.likeRefusals.map { refusalTexts.getValue(favouriteRefusalMessage(it)) }
                        merge(viewModel.playbackMessages, playlistsVm.messages, refusals).collect { snackbar.showSnackbar(it) }
                    }
                }
                // A wave by a track has started: say so, and offer to undo it
                val resources = androidx.compose.ui.platform.LocalResources.current
                val undoLabel = stringResource(org.tegro.yamp.R.string.action_undo)
                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        viewModel.trackWaveStarted.collect { seed ->
                            launch {
                                val result = snackbar.showSnackbar(
                                    message = resources.getString(org.tegro.yamp.R.string.wave_by_track_started, seed.title.orEmpty()),
                                    actionLabel = undoLabel,
                                    duration = SnackbarDuration.Long
                                )
                                if (result == SnackbarResult.ActionPerformed) viewModel.undoTrackWave()
                            }
                        }
                    }
                }
                // A track was disliked (a button, the cover gesture, the notification or the car): offer to undo it
                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        viewModel.dislikes.collect { dislike ->
                            // The latest dislike's Undo comes at once, not after the earlier ones' snackbars
                            snackbar.currentSnackbarData?.dismiss()
                            launch {
                                // A Yandex dislike says it will not play again; the others only left the queue (their Undo is the same)
                                val result = snackbar.showSnackbar(
                                    message = resources.getString(
                                        if (dislike.queueOnly) org.tegro.yamp.R.string.player_removed_from_queue
                                        else org.tegro.yamp.R.string.player_disliked_gesture
                                    ),
                                    actionLabel = undoLabel,
                                    duration = SnackbarDuration.Long
                                )
                                if (result == SnackbarResult.ActionPerformed) viewModel.undoDislike(dislike)
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxSize()) {
                val snackBottom = when {
                    isLandscape -> DockClearance
                    currentTrack != null -> 160.dp
                    else -> 90.dp
                }
                SnackbarHost(
                    hostState = snackbar,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = snackBottom)
                ) { data ->
                    org.tegro.yamp.presentation.hifi.HiFiSnackbar(
                        message = data.visuals.message,
                        actionLabel = data.visuals.actionLabel,
                        onAction = { data.performAction() }
                    )
                }
                }

                if (showCrashLog) CrashLogHost(crashVm) { showCrashLog = false }
                qualityDetails?.let { details -> QualityDetailsDialog(details) { qualityDetails = null } }
                trackMenu?.let { request ->
                    TrackMenuHost(
                        request, viewModel, playlistsVm, catalogVm, likedIn(request.account), viewModel.markOf(allAccountTags, request.account.value), snackbar,
                        onDismiss = { trackMenu = null },
                        onLeavePlayer = { isPlayerExpanded = false }
                    )
                }
                mediaMenu?.let { target ->
                    org.tegro.yamp.presentation.media.MediaMenuHost(
                        target, snackbar, mediaScope, accountTag = viewModel.markOf(allAccountTags, target.account.value), onDismiss = { mediaMenu = null },
                        onOpenArtist = { ref, name, account -> catalogVm.openArtist(ref, name, account) }
                    )
                }
                QueueSwitcherHost(queuesVm, snackbar)
                // "Ask before playing" (D125): whatever was tapped, the question is the controller's and drawn here
                startQuestion?.let { question ->
                    StartQuestionSheet(
                        question, allAccountTags,
                        onAccount = viewModel::chooseStartAccount, onChoose = viewModel::chooseStart, onCancel = viewModel::cancelStart
                    )
                }
                org.tegro.yamp.presentation.download.DownloadHost(downloadsVm, snackbar)
                PlusHost(viewModel, plusBlock, snackbar)
                UpdateHost(updateVm)
                AccountHost(
                    accountVm,
                    onAddAccount = onNavigateToAuth,
                    showChooser = showAddAccount,
                    onChooser = { showAddAccount = it },
                    qualitySheet = accountQualityFor,
                    onCloseQualitySheet = { accountQualityFor = null },
                    wheelLeft = viewModel.steeringWheelOnLeft.collectAsStateWithLifecycle().value,
                    localFlow = localFlow,
                    onLocalFlow = { localFlow = it },
                    onShowAccounts = {
                        // Started outside Settings (the Plus notice's "Add source"): Settings sits on the Music tab's own root
                        if (!settingsWindow.isOpen) {
                            isPlayerExpanded = false
                            chosenTab = MainTab.LIBRARY
                            catalogVm.showTab(MainTab.LIBRARY.route)
                            catalogVm.closeAll()
                        }
                        settingsWindow.open(SettingsPage.ACCOUNT)
                    }
                )
            }
        }
    }
}

/**
 * The quality sheet the player's ⋮ opens: the playing entry's account (key, name, is Jellyfin). Null where there is no stream
 * quality to choose — no account, a station, a local file — and the quality details show instead. Pure; unit-tested.
 */
internal fun playerQualitySheet(
    account: org.tegro.yamp.domain.account.AccountId?,
    radio: Boolean,
    tags: List<org.tegro.yamp.presentation.account.AccountTag>
): Triple<String, String, Boolean>? {
    if (account == null || radio || account.provider == org.tegro.yamp.domain.account.Provider.LOCAL) return null
    val name = tags.firstOrNull { it.key == account.value }?.name ?: account.id
    return Triple(account.value, name, account.provider == org.tegro.yamp.domain.account.Provider.JELLYFIN)
}

/** A catalog page slides a fifth of the way in from the right and fades in; Back mirrors it. */
private fun catalogTransition(forward: Boolean, lite: Boolean): androidx.compose.animation.ContentTransform =
    if (lite) {
        fadeIn(HiFiMotion.quick()) togetherWith fadeOut(HiFiMotion.quick())
    } else {
        val dir = if (forward) 1 else -1
        (androidx.compose.animation.slideInHorizontally(HiFiMotion.large()) { it * dir / 5 } + fadeIn(HiFiMotion.standard())) togetherWith
            (androidx.compose.animation.slideOutHorizontally(HiFiMotion.standard()) { -it * dir / 5 } + fadeOut(HiFiMotion.quick()))
    }

/** The full-screen player wired to the view models. */
// coverModifier is the shared cover transition handed through to the player's cover
@Suppress("ModifierParameter")
@Composable
private fun PlayerHost(
    track: Track,
    now: NowPlaying,
    favoriteStationIds: Set<String>,
    progress: () -> Long,
    viewModel: MainViewModel,
    radioVm: RadioViewModel,
    onCollapse: () -> Unit,
    onSearch: () -> Unit,
    onAddToPlaylist: () -> Unit,
    canAddToPlaylist: Boolean,
    onQualityClick: () -> Unit,
    onAccountQuality: (Triple<String, String, Boolean>) -> Unit,
    coverModifier: Modifier,
    /** ⋮ → the playing track's album page; the host collapses the player and opens the page. */
    onOpenAlbum: () -> Unit = {},
    /** ⋮ → the playing track's artist page. */
    onOpenArtist: () -> Unit = {},
    /** False while the exit animation runs (see [FullScreenPlayer]'s `shown`). */
    shown: Boolean = true
) {
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val activeQueue by viewModel.activeQueue.collectAsStateWithLifecycle()
    val accountTags by viewModel.accountTags.collectAsStateWithLifecycle()
    val isFetchingMoreQueue by viewModel.isFetchingMoreQueue.collectAsStateWithLifecycle()
    val waveActive by viewModel.waveActive.collectAsStateWithLifecycle()
    val queueSwitcher = LocalQueueSwitcher.current
    val sleepTimer by viewModel.sleepTimer.collectAsStateWithLifecycle()
    val stationId = track.id.removePrefix("radio_")
    // The sheet's rows are the queue's entries (a track twice = two rows) while a queue is what plays
    val entries = activeQueue?.takeIf { !track.isRadio && it.isShownAs(queue) }
    val queueModes = remember(entries?.queue?.shuffle, entries?.queue?.repeat, entries != null) {
        QueueModes(
            shuffle = entries?.queue?.shuffle == true,
            repeat = entries?.queue?.repeat ?: org.tegro.yamp.domain.queue.RepeatMode.ALL,
            shown = entries != null,
            onShuffle = viewModel::setShuffle,
            onRepeat = viewModel::setRepeat
        )
    }
    // The queue rows' hearts: the liked sets are read only inside the sheet's rows (the State is not read here), so a like
    // recomposes the toggled row and not the player
    val likedIdsState = viewModel.likedIdsByAccount.collectAsStateWithLifecycle()
    val queueAccountKey = activeQueue?.queue?.account
    val signedInKeys = remember(accountTags) { accountTags.map { it.key } }
    // «Не нравится»: the playing entry's account decides (a Yandex dislike, or the removal from a Jellyfin / This device queue); the
    // signed-in accounts are a key, so signing out the account of a stranded queue takes the button away
    val canDislike = remember(track.ref, now.account, signedInKeys) { viewModel.dislikeOffered(track, now.account) }
    val queueHearts = remember(queueAccountKey, signedInKeys, now.account) {
        queueHeartsOf(
            queueAccount = queueAccountKey, signedIn = signedInKeys, playingAccount = now.account,
            liked = { account -> likedIdsIn(account, likedIdsState.value) },
            onToggle = { track, account -> viewModel.toggleLike(track, account) }
        )
    }
    val steeringWheelOnLeft by viewModel.steeringWheelOnLeft.collectAsStateWithLifecycle()
    val carLayout by viewModel.playerCarLayout.collectAsStateWithLifecycle()
    val nextThree by viewModel.playerNextThree.collectAsStateWithLifecycle()
    val likeGestures by viewModel.likeGestures.collectAsStateWithLifecycle()
    val showClock by viewModel.carClock.collectAsStateWithLifecycle()
    val waveTuning by viewModel.waveTuning.collectAsStateWithLifecycle()
    val waveSeed by viewModel.waveSeed.collectAsStateWithLifecycle()
    val skipExplicit by viewModel.skipExplicit.collectAsStateWithLifecycle()
    // What will really play next, by the player's own rule (explicit passed over, a playlist goes on from its start)
    val upcoming = remember(queue, now.trackId, now.source, skipExplicit, track.isRadio) {
        if (track.isRadio) emptyList()
        else org.tegro.yamp.data.player.PlaybackQueue.upcoming(queue, queue.indexOfFirst { it.id == now.trackId }, now.source, 3) { skipExplicit && it.explicit }
    }
    // The swipe's neighbours: from the queue the sheet shows, as the engine would move (a station and a non-queue have none)
    val swipeNeighbours = remember(entries, skipExplicit, track.isRadio) {
        entries?.coverNeighbours(isRadio = track.isRadio, skipExplicit = skipExplicit) ?: CoverNeighbours.NONE
    }
    val caption = entries?.let { stringResource(org.tegro.yamp.R.string.player_queue_position, it.cursorIndex + 1, it.entries.size) }
        ?: playerSourceLabelRes(now.source, track.isRadio)?.let { stringResource(it) }.orEmpty()
    FullScreenPlayer(
        track = track,
        isPlaying = now.isPlaying,
        isLoading = now.isBuffering,
        controlsOnLeft = steeringWheelOnLeft,
        isLiked = if (track.isRadio) stationId in favoriteStationIds else now.trackLiked,
        progress = progress,
        queue = queue,
        sourceLabel = playerSourceLabelRes(now.source, track.isRadio)?.let { stringResource(it) }.orEmpty(),
        queueAccount = viewModel.markOf(accountTags, activeQueue?.queue?.account),
        onPlayPauseClick = { viewModel.togglePlayPause() },
        onToggleLike = { viewModel.togglePlayingLike(track, now.account) },
        onNextClick = { viewModel.playNext() },
        onPrevClick = { viewModel.playPrev() },
        coverNeighbours = swipeNeighbours,
        onSwipePrevious = { viewModel.playPreviousTrack() },
        onSeekTo = { viewModel.seekTo(it) },
        onTrackSelect = { id -> viewModel.playTrack(id) },
        account = now.account,
        onRemoveFromQueue = { viewModel.removeFromQueue(it) },
        onRemoveEntry = viewModel::removeEntry,
        onMoveInQueue = { id, target -> viewModel.moveInQueue(id, target) },
        onCollapse = onCollapse,
        onCloseAndClear = {
            onCollapse()
            viewModel.stopAndClearPlayer()
        },
        onDislikeClick = { viewModel.dislikePlaying(track, now.account) },
        canDislike = canDislike,
        onTrackWave = {
            viewModel.waveOrRadio(track) {
                now.account?.let { queueSwitcher?.open(org.tegro.yamp.presentation.queues.QueueSwitcherRequest.StartRadio.of(track, it)) }
            }
        },
        waveActive = waveActive,
        onLoadMoreQueue = { viewModel.loadMoreQueue() },
        isFetchingMoreQueue = isFetchingMoreQueue,
        sleepTimer = sleepTimer,
        onSleepTimer = { viewModel.setSleepTimer(it) },
        onSleepAtEndOfTrack = { viewModel.setSleepAtEndOfTrack() },
        onCancelSleepTimer = { viewModel.cancelSleepTimer() },
        onAddToPlaylist = onAddToPlaylist,
        canAddToPlaylist = canAddToPlaylist,
        onQualityClick = onQualityClick,
        onAccountQuality = {
            val sheet = playerQualitySheet(now.account, track.isRadio, accountTags)
            if (sheet == null) onQualityClick() else onAccountQuality(sheet)
        },
        coverModifier = coverModifier,
        queueEntryIds = entries?.entries?.map { it.entryId }.orEmpty(),
        queueCursorIndex = entries?.cursorIndex ?: -1,
        queueModes = queueModes,
        queueHearts = queueHearts,
        onEntrySelect = viewModel::playEntry,
        carLayout = carLayout,
        nextThree = nextThree,
        likeGestures = likeGestures,
        upcoming = upcoming,
        upcomingLoading = now.source == org.tegro.yamp.data.player.PlaylistSource.VIBE && !track.isRadio && upcoming.isEmpty(),
        onUpcomingClick = { viewModel.playTrack(it.id, now.source, byUser = false) },
        caption = caption,
        queueName = activeQueue?.queue?.name ?: stringResource(org.tegro.yamp.R.string.queue_switcher_title),
        onQueues = {
            queueSwitcher?.open(
                org.tegro.yamp.presentation.queues.QueueSwitcherRequest.Switch(
                    side = if (steeringWheelOnLeft) org.tegro.yamp.presentation.hifi.PanelSide.LEFT else org.tegro.yamp.presentation.hifi.PanelSide.RIGHT
                )
            )
        },
        onSearch = onSearch,
        showClock = showClock,
        waveTuning = waveTuning,
        trackWaveSeed = waveSeed,
        onWaveTuningChange = viewModel::setWaveTuning,
        onBackToMyWave = viewModel::returnToMyWave,
        onOpenAlbum = onOpenAlbum,
        onOpenArtist = onOpenArtist,
        shown = shown
    )
}

/** The cover shared between the mini-player and the full player (off in lite mode and for radio). */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun Modifier.sharedCover(scope: SharedTransitionScope, visibility: AnimatedVisibilityScope, enabled: Boolean): Modifier =
    if (!enabled) this else with(scope) {
        this@sharedCover.sharedElement(rememberSharedContentState(PLAYER_COVER_KEY), visibility)
    }

/**
 * Covers are fetched before they are needed: the playing track, the next two and the previous one (the swipe's
 * neighbour; player and small size), and the wave's "next up" cards — opening the player or moving on finds them ready.
 */
@Composable
private fun PrefetchCovers(viewModel: MainViewModel, track: Track?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val wavePreview by viewModel.wavePreview.collectAsStateWithLifecycle()
    val active by viewModel.activeQueue.collectAsStateWithLifecycle()
    val playingAccount by viewModel.playingAccount.collectAsStateWithLifecycle()
    val skipExplicit by viewModel.skipExplicit.collectAsStateWithLifecycle()
    val ahead = remember(queue, track?.id, active, skipExplicit) {
        listOfNotNull(track) + upcomingOf(queue, track?.id, limit = 2) + listOfNotNull(previousCoverTrack(active, track, skipExplicit))
    }
    LaunchedEffect(ahead, playingAccount) {
        org.tegro.yamp.utils.prefetchCovers(context, ahead, listOf(CoverSize.Large, CoverSize.Small), playingAccount)
    }
    LaunchedEffect(wavePreview) {
        org.tegro.yamp.utils.prefetchCovers(context, wavePreview.take(5), listOf(CoverSize.Medium), owner = null)
    }
}

/** Back from the system installer's permission screen: continue the update that was waiting for it. */
@Composable
private fun InstallDownloadedUpdateOnResume(updateVm: UpdateViewModel) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                updateVm.onAppResumed()
                if (updateVm.downloadProgress.value >= 2f && updateVm.canRequestPackageInstalls) {
                    updateVm.installDownloaded()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/** When the open player closes by itself. */
internal object PlayerOpenRule {
    /**
     * Only when a track that was on screen went away (the queue ran empty). "No track yet" — a restored session still
     * loading after the app comes back from the background or process death — leaves the player open.
     */
    fun closesPlayer(hadTrack: Boolean, hasTrack: Boolean): Boolean = hadTrack && !hasTrack
}
