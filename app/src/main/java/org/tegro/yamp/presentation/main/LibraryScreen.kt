package org.tegro.yamp.presentation.main

import org.tegro.yamp.presentation.main.components.SettingsUiState
import org.tegro.yamp.presentation.main.components.SettingsSheet
import org.tegro.yamp.presentation.main.components.SettingsActions
import org.tegro.yamp.domain.model.ViewMode
import org.tegro.yamp.presentation.common.LibraryPageHeader
import org.tegro.yamp.presentation.common.ListColumns
import org.tegro.yamp.presentation.common.MediaCard
import org.tegro.yamp.presentation.common.MediaRow
import org.tegro.yamp.presentation.common.adaptiveGridLayout
import org.tegro.yamp.presentation.main.components.landscapeColumns
import org.tegro.yamp.presentation.main.components.DockClearance
import androidx.compose.foundation.layout.navigationBars
import org.tegro.yamp.presentation.hifi.rememberHeaderCollapse
import org.tegro.yamp.presentation.hifi.fadeUnderHeader
import org.tegro.yamp.presentation.hifi.HiFiWellButton
import org.tegro.yamp.presentation.hifi.HiFiCollapsingTitle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import org.tegro.yamp.utils.cover
import org.tegro.yamp.utils.CoverSize
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.rounded.FavoriteBorder
import org.tegro.yamp.presentation.hifi.hifiSoftShadow
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.hifi.appearOnce
import org.tegro.yamp.presentation.hifi.rememberAppearance
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.presentation.hifi.HiFiActivityIndicator
import org.tegro.yamp.presentation.hifi.HiFiEmptyState
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.LoadState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import org.tegro.yamp.R
import org.tegro.yamp.data.download.DownloadQueueState
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.GlassPillButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiLargeTitle
import org.tegro.yamp.presentation.hifi.HiFiMotion
import org.tegro.yamp.presentation.hifi.HiFiSectionHeader
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.IconPlaque
import org.tegro.yamp.presentation.hifi.MetalPillButton
import org.tegro.yamp.presentation.main.components.DownloadProgressModal
import org.tegro.yamp.presentation.main.components.PlaylistNameDialog
import org.tegro.yamp.presentation.main.components.TrackItem
import org.tegro.yamp.utils.russianQuantityString

enum class LibrarySection { LIKED, DOWNLOADED, HISTORY, PLAYLISTS }

/** The list starts to show under the header; below it, nothing is cut by a hard line. */
private val LibraryFadeStart = 56.dp
private val LibraryFadeLength = 22.dp

/**
 * "Моя музыка": play/shuffle, the three library sections (each opens its own page) and recently
 * added covers. Settings — the only entry to the account — sit behind the button in the header.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    tracks: List<Track>,
    /** The wheel side (Settings → Interface): left-hand puts the header's settings button at the left edge. */
    controlsOnLeft: Boolean = false,
    isLoading: Boolean,
    loadFailed: Boolean = false,
    downloadState: DownloadQueueState = DownloadQueueState.IDLE,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    downloadedTrackIds: Set<String>,
    downloadProgress: DownloadProgressInfo?,
    onTrackClick: (String) -> Unit,
    onPlayAllClick: () -> Unit,
    onShuffleClick: () -> Unit,
    onDownloadAllClick: () -> Unit,
    onCancelDownload: () -> Unit,
    settings: SettingsUiState = SettingsUiState(),
    settingsActions: SettingsActions = SettingsActions(),
    onToggleLike: (Track) -> Unit,
    onRefresh: () -> Unit = {},
    /** A refresh is in flight (the pull-to-refresh indicator). */
    isRefreshing: Boolean = false,
    hasActiveTrack: Boolean = false,
    playlists: List<Playlist> = emptyList(),
    openedPlaylist: OpenedPlaylist? = null,
    onOpenPlaylist: (Playlist) -> Unit = {},
    onClosePlaylist: () -> Unit = {},
    onPlayPlaylist: (shuffle: Boolean) -> Unit = {},
    onPlaylistTrackClick: (String) -> Unit = {},
    onCreatePlaylist: (String) -> Unit = {},
    onRenamePlaylist: (Playlist, String) -> Unit = { _, _ -> },
    onDeletePlaylist: (Playlist) -> Unit = {},
    onReorderPlaylist: (Playlist, List<String>, List<String>) -> Unit = { _, _, _ -> },
    onSetPlaylistPublic: (Playlist, Boolean) -> Unit = { _, _ -> },
    onAddToEnd: (List<Track>) -> Unit = {},
    /** What the context account's playlists support (`PlaylistEdit.supports`): the «+», the row menu, the opened playlist's ⋮. */
    playlistOps: Set<org.tegro.yamp.domain.provider.PlaylistOp> = org.tegro.yamp.domain.provider.PlaylistOp.entries.toSet(),
    /** Why [playlistOps] is empty (`PlaylistEdit.unavailableReason`): picks the Playlists page's hint. */
    playlistsReason: org.tegro.yamp.domain.provider.PlaylistUnavailableReason? = null,
    /** Rows of the last seven days, on the "History" row. */
    historyCount: Int = 0,
    /** The History page (D46), given the page modifier, the bottom clearance and the way back. */
    historyPage: @Composable (modifier: Modifier, contentBottom: androidx.compose.ui.unit.Dp, onBack: () -> Unit) -> Unit = { _, _, _ -> },
    /** Opens a section at start (the screenshots draw the pages); null = the Music root. */
    startSection: LibrarySection? = null,
    /**
     * One section per signed-in account (gap (e), canvas `hj-lib`): its rows with its own counts. The Yandex section's
     * likes, playlists and downloads of the
     * account in context are this screen's own lists; the rest come with the section.
     */
    sections: List<org.tegro.yamp.presentation.catalog.AccountLibrary> = emptyList(),
    /** The accounts' markers, for the section headers. */
    accountTags: List<org.tegro.yamp.presentation.account.AccountTag> = emptyList(),
    /** A Yandex account is signed in: Play / Shuffle play its likes (`wl-jf-library`: else a Jellyfin account's favourites). */
    yandex: Boolean = true,
    /** A row of a section that opens a page of the catalog stack: a browse list or the Folders root. */
    onOpenPage: (org.tegro.yamp.presentation.catalog.CatalogPage) -> Unit = {},
    /** Play / Shuffle without Yandex: the account's favourites. */
    onPlayFavourites: (org.tegro.yamp.domain.account.AccountId, Boolean) -> Unit = { _, _ -> }
) {
    // Before the accounts are known, a signed-in Yandex account's rows show at once (its likes are already here)
    @Suppress("NAME_SHADOWING")
    val sections = sections.ifEmpty {
        if (yandex) listOf(org.tegro.yamp.presentation.catalog.AccountLibrary(org.tegro.yamp.domain.account.AccountId.yandex(""), "", "Yandex", inContext = true))
        else emptyList()
    }
    // The account in context, named in the pages' headers (S4: one header for every provider)
    val contextAccount = sections.firstOrNull { it.inContext }?.name?.takeIf { it.isNotBlank() }
    var showSettings by remember { mutableStateOf(false) }
    var showProgressModal by remember { mutableStateOf(false) }
    var sectionName by rememberSaveable { mutableStateOf(startSection?.name) }
    val section = sectionName?.let { LibrarySection.valueOf(it) }
    val sectionStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val back = rememberPredictiveBack(enabled = section != null && openedPlaylist == null) { sectionName = null }

    val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val contentStart = 20.dp
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val contentBottom = if (isLandscape) DockClearance + navigationBar else (if (hasActiveTrack) 168.dp else 100.dp)
    val columns = if (isLandscape) landscapeColumns(org.tegro.yamp.utils.currentWindowSizeDp().widthDp) else 2
    val downloaded = remember(tracks, downloadedTrackIds) { tracks.filter { downloadedTrackIds.contains(it.id) } }

    if (openedPlaylist != null) {
        sectionStates.SaveableStateProvider("playlist:" + openedPlaylist.playlist.ref.value) {
        PlaylistScreen(
            opened = openedPlaylist,
            currentTrackId = currentTrackId,
            isPlaying = isPlaying,
            likedTrackIds = likedTrackIds,
            downloadedTrackIds = downloadedTrackIds,
            // The page keeps above the navigation bar itself
            contentBottom = if (isLandscape) DockClearance else contentBottom,
            onBack = onClosePlaylist,
            onPlay = onPlayPlaylist,
            onTrackClick = onPlaylistTrackClick,
            onToggleLike = onToggleLike,
            onRetry = { onOpenPlaylist(openedPlaylist.playlist) },
            onRename = { onRenamePlaylist(openedPlaylist.playlist, it) },
            onDelete = { onDeletePlaylist(openedPlaylist.playlist) },
            onReorder = { shown, new -> onReorderPlaylist(openedPlaylist.playlist, shown, new) },
            onSetPublic = { onSetPlaylistPublic(openedPlaylist.playlist, it) },
            onAddToEnd = onAddToEnd,
            ops = playlistOps
        )
        }
        return
    }

    AnimatedContent(
        targetState = section,
        transitionSpec = {
            (fadeIn(HiFiMotion.standard()) + slideInVertically(HiFiMotion.standard()) { it / 40 }) togetherWith fadeOut(HiFiMotion.quick())
        },
        label = "library_section"
    ) { shown ->
        sectionStates.SaveableStateProvider(if (shown != null) "section:" + shown.name else "root") {
        val listPadding = PaddingValues(start = contentStart, end = 20.dp, bottom = contentBottom)
        when (shown) {
            null -> Box(Modifier.fillMaxSize()) {
            val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val density = LocalDensity.current
            val list = rememberLazyListState()
            val collapse by rememberHeaderCollapse(list)
            val pull = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
            PullToRefreshBox(isRefreshing = isRefreshing, onRefresh = onRefresh, state = pull, indicator = {}) {
            LazyColumn(
                state = list,
                modifier = Modifier
                    .fillMaxSize()
                    .fadeUnderHeader({ with(density) { (statusBar + LibraryFadeStart).toPx() } }, with(density) { LibraryFadeLength.toPx() }),
                contentPadding = PaddingValues(start = contentStart, end = 20.dp, top = statusBar + LibraryFadeStart + LibraryFadeLength + 2.dp, bottom = contentBottom)
            ) {
                val firstJellyfin = sections.firstOrNull { it.account.provider != org.tegro.yamp.domain.account.Provider.YANDEX }
                val play: (Boolean) -> Unit = { shuffle ->
                    when {
                        yandex -> if (shuffle) onShuffleClick() else onPlayAllClick()
                        firstJellyfin != null -> onPlayFavourites(firstJellyfin.account, shuffle)
                    }
                }
                val hasMusic = yandex || firstJellyfin != null
                if (hasMusic && !isLandscape) {
                    item(key = "buttons") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            MetalPillButton(stringResource(R.string.library_listen), { play(false) }, Modifier.weight(1f), icon = Icons.Rounded.PlayArrow)
                            GlassPillButton(stringResource(R.string.library_shuffle), { play(true) }, Modifier.weight(1f), icon = Icons.Rounded.Shuffle)
                        }
                    }
                }
                val headers = org.tegro.yamp.presentation.catalog.showsAccountHeaders(sections)
                val openRow: (org.tegro.yamp.presentation.catalog.AccountLibrary, org.tegro.yamp.presentation.catalog.LibraryRow, String) -> Unit = { section, row, title ->
                    openLibraryRow(section, row, title, onOpenPage) { sectionName = it.name }
                }
                val ownCounts: (org.tegro.yamp.presentation.catalog.AccountLibrary) -> Map<org.tegro.yamp.presentation.catalog.LibraryRow, Int> = { section ->
                    if (!section.inContext) section.counts
                    else section.counts + mapOf(
                        org.tegro.yamp.presentation.catalog.LibraryRow.LIKED to tracks.size,
                        org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS to playlists.size,
                        org.tegro.yamp.presentation.catalog.LibraryRow.DOWNLOADED to downloaded.size
                    )
                }
                if (isLandscape && sections.size > 1) {
                    // Phone on its side (canvas `hj-lib-land`): the accounts side by side, one column each
                    item(key = "sections") {
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            sections.forEach { section ->
                                AccountLibrarySection(
                                    section, accountTags.firstOrNull { it.key == section.account.value }, headers, ownCounts(section),
                                    Modifier.weight(1f),
                                    showRecent = settings.showRecentlyAdded,
                                    recentShelf = false,
                                    recentColumns = 2,
                                    recentRows = 3,
                                    onOpenRecent = { album -> onOpenPage(org.tegro.yamp.presentation.catalog.CatalogPage.Album(album.ref.id, album.title, section.account)) }
                                ) { row, title -> openRow(section, row, title) }
                            }
                        }
                    }
                } else {
                    sections.forEachIndexed { index, section ->
                        item(key = "section:" + section.account.value) {
                            AccountLibrarySection(
                                section, accountTags.firstOrNull { it.key == section.account.value }, headers, ownCounts(section),
                                Modifier.padding(top = if (index == 0) (if (hasMusic && !isLandscape) 10.dp else 0.dp) else 14.dp),
                                showRecent = settings.showRecentlyAdded,
                                recentShelf = !isLandscape,
                                recentColumns = if (isLandscape) columns else 2,
                                recentRows = if (isLandscape) 2 else 3,
                                onOpenRecent = { album -> onOpenPage(org.tegro.yamp.presentation.catalog.CatalogPage.Album(album.ref.id, album.title, section.account)) }
                            ) { row, title -> openRow(section, row, title) }
                        }
                    }
                }
                item(key = "history") {
                    Column(Modifier.padding(top = if (sections.isEmpty()) 0.dp else 14.dp)) {
                        SectionRow(Icons.Rounded.History, stringResource(R.string.history_row), historyCount) { sectionName = LibrarySection.HISTORY.name }
                    }
                }
                // The likes' states are Yandex's: with Jellyfin only there are none to load or to miss
                if (yandex && sections.size <= 1) when (LoadState.of(tracks, tracks.isEmpty(), isLoading, loadFailed)) {
                    LoadState.Loading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(top = 28.dp), count = 4) }
                    LoadState.Failed -> item(key = "failed") { HiFiErrorState(onRetry = onRefresh) }
                    LoadState.Empty -> item(key = "empty") {
                        HiFiEmptyState(
                            icon = Icons.Rounded.FavoriteBorder,
                            title = stringResource(R.string.library_empty_title),
                            message = stringResource(R.string.library_empty_message),
                            actionLabel = stringResource(R.string.library_obnovit_mediateku),
                            onAction = onRefresh
                        )
                    }
                    is LoadState.Ready -> {
                        item(key = "recent_title") {
                            HiFiSectionHeader(stringResource(R.string.library_recent), Modifier.padding(top = 26.dp, bottom = 12.dp))
                        }
                        coverGrid(
                            tracks = tracks.take(if (isLandscape) columns * 2 else 6),
                            columns = columns,
                            onClick = { onTrackClick(it.id) }
                        )
                    }
                }
            }
            }
            // The settings button at the wheel side's edge: left-hand — the gear at the left, the title to the right
            Row(
                Modifier.fillMaxWidth().padding(start = contentStart, end = 20.dp, top = statusBar + 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val title: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
                    HiFiCollapsingTitle(stringResource(R.string.library_title), collapse = { collapse }, modifier = Modifier.weight(1f), alignEnd = controlsOnLeft)
                }
                val downloads: @Composable () -> Unit = {
                    if (downloadState == DownloadQueueState.RUNNING) {
                        HiFiWellButton(onClick = { showProgressModal = true }, contentDescription = stringResource(R.string.download_progress_modal_zagruzka_kollektsii)) {
                            HiFiActivityIndicator(size = 18.dp)
                        }
                    }
                }
                val gear: @Composable () -> Unit = {
                    HiFiWellButton(onClick = { showSettings = true }, contentDescription = stringResource(R.string.library_settings)) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, tint = Color.White.copy(alpha = 0.86f), modifier = Modifier.size(20.dp))
                    }
                }
                val running = downloadState == DownloadQueueState.RUNNING
                // Landscape (canvas `hj-lib-land`): Play / Shuffle sit in the title row
                val landButtons: @Composable () -> Unit = {
                    val firstJellyfin = sections.firstOrNull { it.account.provider != org.tegro.yamp.domain.account.Provider.YANDEX }
                    if (isLandscape && (yandex || firstJellyfin != null)) {
                        val play: (Boolean) -> Unit = { shuffle ->
                            if (yandex) { if (shuffle) onShuffleClick() else onPlayAllClick() } else firstJellyfin?.let { onPlayFavourites(it.account, shuffle) }
                        }
                        MetalPillButton(stringResource(R.string.library_listen), { play(false) }, Modifier.widthIn(min = 150.dp), icon = Icons.Rounded.PlayArrow, height = 44.dp)
                        Spacer(Modifier.width(10.dp))
                        // A narrow landscape (a fold's cover screen, ≈ 880 dp): Shuffle is the round icon button — its
                        // label was cut to «Перемеша»; Play keeps its label as the main action (canvas `ac-order-car-effect`)
                        if (org.tegro.yamp.utils.currentWindowSizeDp().widthDp < NARROW_LANDSCAPE_DP) {
                            val shuffle = stringResource(R.string.library_shuffle)
                            HiFiWellButton(onClick = { play(true) }, contentDescription = shuffle) {
                                Icon(Icons.Rounded.Shuffle, contentDescription = null, tint = Color.White.copy(alpha = 0.86f), modifier = Modifier.size(20.dp))
                            }
                        } else {
                            // At least 170 dp, wider when the device's font needs it (the unit cut it to «Перемешат»)
                            GlassPillButton(stringResource(R.string.library_shuffle), { play(true) }, Modifier.widthIn(min = 170.dp), icon = Icons.Rounded.Shuffle, height = 44.dp)
                        }
                        Spacer(Modifier.width(10.dp))
                    }
                }
                if (controlsOnLeft) {
                    gear()
                    Spacer(Modifier.width(10.dp))
                    landButtons()
                    if (running) { Spacer(Modifier.width(10.dp)); downloads() }
                    Spacer(Modifier.width(12.dp))
                    title()
                } else {
                    title()
                    landButtons()
                    if (running) { downloads(); Spacer(Modifier.width(10.dp)) }
                    gear()
                }
            }
            // The refresh indicator over the title (user, 2026-11-30): the default one is drawn under the
            // collapsing header and half hidden by it
            val pullVisible = isRefreshing || pull.distanceFraction > 0f || pull.isAnimating
            if (pullVisible) {
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    org.tegro.yamp.presentation.hifi.HiFiActivityIndicator(size = 22.dp)
                }
            }
            }
            LibrarySection.LIKED, LibrarySection.DOWNLOADED -> {
                val list = if (shown == LibrarySection.LIKED) tracks else downloaded
                val appearance = rememberAppearance(shown)
                // S4: Favourites in cards when the Music view mode is Grid; Downloads stay a list
                val gridMode = shown == LibrarySection.LIKED && settings.musicViewMode == ViewMode.GRID
                val widthDp = org.tegro.yamp.utils.currentWindowSizeDp().widthDp
                val grid = remember(widthDp, gridMode) { adaptiveGridLayout((widthDp - 40).dp, gap = 12.dp) }
                val listColumns = if (gridMode) 1 else ListColumns.of((widthDp - 32).dp)
                LazyColumn(modifier = Modifier.fillMaxSize().predictiveBack(back).statusBarsPadding(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = contentBottom)) {
                    item(key = "header") {
                        Column(Modifier.padding(horizontal = 8.dp)) {
                            val buttons: @Composable androidx.compose.foundation.layout.RowScope.(Boolean) -> Unit = { weighted ->
                                if (weighted) {
                                    MetalPillButton(stringResource(R.string.library_listen), onPlayAllClick, Modifier.weight(1f), icon = Icons.Rounded.PlayArrow)
                                    GlassPillButton(stringResource(R.string.library_shuffle), onShuffleClick, Modifier.weight(1f), icon = Icons.Rounded.Shuffle)
                                } else {
                                    MetalPillButton(stringResource(R.string.library_listen), onPlayAllClick, Modifier.widthIn(min = 150.dp), icon = Icons.Rounded.PlayArrow, height = 44.dp)
                                    GlassPillButton(stringResource(R.string.library_shuffle), onShuffleClick, Modifier.widthIn(min = 170.dp), icon = Icons.Rounded.Shuffle, height = 44.dp)
                                }
                            }
                            val showButtons = shown == LibrarySection.LIKED && list.isNotEmpty()
                            LibraryPageHeader(
                                horizontalPadding = 0.dp,
                                title = stringResource(if (shown == LibrarySection.LIKED) R.string.library_liked else R.string.library_downloaded),
                                subtitle = listOfNotNull(
                                    contextAccount,
                                    russianQuantityString(list.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
                                ).joinToString(" · "),
                                backLabel = stringResource(R.string.cd_nazad),
                                onBack = { sectionName = null },
                                // Landscape: the buttons sit on the title's row (canvas `lv-land-fav`)
                                inline = isLandscape,
                                actions = if (showButtons && isLandscape) {
                                    { buttons(false) }
                                } else null
                            )
                            if (showButtons && !isLandscape) {
                                Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    buttons(true)
                                }
                            }
                        }
                    }
                    if (list.isEmpty()) {
                        item(key = "empty") {
                            HiFiEmptyState(
                                icon = if (shown == LibrarySection.DOWNLOADED) Icons.Rounded.DownloadDone else Icons.Rounded.FavoriteBorder,
                                title = stringResource(if (shown == LibrarySection.DOWNLOADED) R.string.library_downloaded_empty else R.string.library_mne_nravitsya)
                            )
                        }
                    } else if (gridMode) {
                        itemsIndexed(list.chunked(grid.columns), key = { _, row -> row.joinToString("|") { it.id } }, contentType = { _, _ -> "track_card_row" }) { rowIndex, rowItems ->
                            Row(Modifier.fillMaxWidth().padding(top = if (rowIndex == 0) 12.dp else 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                rowItems.forEach { track ->
                                    MediaCard(
                                        title = track.title.ifEmpty { stringResource(R.string.bez_nazvaniya) },
                                        subtitle = track.artists.joinToString { it.name },
                                        cover = track.coverUri,
                                        placeholder = Icons.Rounded.Album,
                                        width = grid.cardWidth,
                                        playing = isPlaying && track.id == currentTrackId,
                                        onClick = { onTrackClick(track.id) }
                                    )
                                }
                            }
                        }
                    } else if (listColumns > 1) {
                        items(list.chunked(listColumns), key = { row -> row.joinToString("|") { it.id } }, contentType = { "track_row" }) { rowItems ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                rowItems.forEach { track ->
                                    Box(Modifier.weight(1f)) { LibraryTrack(track, currentTrackId, isPlaying, likedTrackIds, downloadedTrackIds, onToggleLike, onTrackClick) }
                                }
                                if (rowItems.size < listColumns) repeat(listColumns - rowItems.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    } else {
                        itemsIndexed(list, key = { _, t -> t.id }, contentType = { _, _ -> "track" }) { index, track ->
                            Box(Modifier.appearOnce(appearance, track.id, index)) {
                                LibraryTrack(track, currentTrackId, isPlaying, likedTrackIds, downloadedTrackIds, onToggleLike, onTrackClick)
                            }
                        }
                    }
                }
            }
            LibrarySection.HISTORY -> historyPage(Modifier.predictiveBack(back), contentBottom) { sectionName = null }
            LibrarySection.PLAYLISTS -> PlaylistsPage(
                modifier = Modifier.predictiveBack(back),
                playlists = playlists,
                columns = columns,
                viewMode = settings.musicViewMode,
                accountName = contextAccount,
                account = sections.firstOrNull { it.inContext }?.account,
                ops = playlistOps,
                reason = playlistsReason,
                contentPadding = listPadding,
                onBack = { sectionName = null },
                onOpen = onOpenPlaylist,
                onCreate = onCreatePlaylist
            )
        }
        }
    }

    if (showSettings) {
        SettingsSheet(
            state = settings,
            actions = settingsActions.copy(onDownloadAll = {
                onDownloadAllClick()
                showProgressModal = true
            }),
            onDismiss = { showSettings = false }
        )
    }

    if (showProgressModal && downloadState != DownloadQueueState.IDLE) {
        DownloadProgressModal(
            state = downloadState,
            progressInfo = downloadProgress,
            onDismiss = { showProgressModal = false },
            onCancel = {
                onCancelDownload()
                showProgressModal = false
            }
        )
    }
}

@Composable
private fun LibraryTrack(
    track: Track,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    downloadedTrackIds: Set<String>,
    onToggleLike: (Track) -> Unit,
    onTrackClick: (String) -> Unit
) {
    TrackItem(
        track = track,
        isPlaying = isPlaying && track.id == currentTrackId,
        isLiked = likedTrackIds.contains(track.id),
        isDownloaded = downloadedTrackIds.contains(track.id),
        onToggleLike = { onToggleLike(track) },
        onClick = { onTrackClick(track.id) }
    )
}

/** One library section row: metal plaque, title, count, chevron, hairline below. */
@Composable
private fun SectionRow(icon: ImageVector, title: String, count: Int?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .hifiPress(onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconPlaque(icon, size = 36.dp)
        Spacer(Modifier.width(14.dp))
        Text(
            title, style = HiFiType.RowTitle, modifier = Modifier.weight(1f),
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        count?.let { Text(it.toString(), color = HiFi.TextTertiary, fontSize = 15.sp) }
        Spacer(Modifier.width(4.dp))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = Color.White.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
    }
    Box(Modifier.fillMaxWidth().padding(start = 50.dp).height(1.dp).background(HiFi.Hairline))
}

/** What a row of an account's section opens: a page of the Library, or one of the catalog stack. */
private fun openLibraryRow(
    section: org.tegro.yamp.presentation.catalog.AccountLibrary,
    row: org.tegro.yamp.presentation.catalog.LibraryRow,
    title: String,
    onOpenPage: (org.tegro.yamp.presentation.catalog.CatalogPage) -> Unit,
    onSection: (LibrarySection) -> Unit
) {
    val account = section.account
    // Only the Yandex account in context has the Library's own pages; any other account's open on the catalog stack
    val onStack = !section.inContext
    fun browse(kind: org.tegro.yamp.presentation.catalog.BrowseKind) = onOpenPage(org.tegro.yamp.presentation.catalog.CatalogPage.Browse(kind, title, account))
    when (row) {
        org.tegro.yamp.presentation.catalog.LibraryRow.LIKED ->
            if (onStack) browse(org.tegro.yamp.presentation.catalog.BrowseKind.FAVOURITES) else onSection(LibrarySection.LIKED)
        org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS ->
            if (onStack) browse(org.tegro.yamp.presentation.catalog.BrowseKind.PLAYLISTS) else onSection(LibrarySection.PLAYLISTS)
        org.tegro.yamp.presentation.catalog.LibraryRow.ALBUMS -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.ALBUMS)
        org.tegro.yamp.presentation.catalog.LibraryRow.ARTISTS -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.ARTISTS)
        org.tegro.yamp.presentation.catalog.LibraryRow.GENRES -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.GENRES)
        org.tegro.yamp.presentation.catalog.LibraryRow.DOWNLOADED ->
            if (onStack) browse(org.tegro.yamp.presentation.catalog.BrowseKind.DOWNLOADED) else onSection(LibrarySection.DOWNLOADED)
        org.tegro.yamp.presentation.catalog.LibraryRow.FOLDERS -> onOpenPage(org.tegro.yamp.presentation.folders.rootFolderPage(account, title))
    }
}

/**
 * One account's section (canvas `hj-lib`): marker, name and service over a hairline — only with more than one
 * account — then its rows with their own counts.
 */
@Composable
internal fun AccountLibrarySection(
    section: org.tegro.yamp.presentation.catalog.AccountLibrary,
    tag: org.tegro.yamp.presentation.account.AccountTag?,
    header: Boolean,
    counts: Map<org.tegro.yamp.presentation.catalog.LibraryRow, Int>,
    modifier: Modifier = Modifier,
    /** The «Недавно добавленные» block under the rows (Jellyfin, This device), gated by the setting. */
    showRecent: Boolean = false,
    /** Portrait: a horizontal shelf; landscape: a grid of [recentColumns] × [recentRows]. */
    recentShelf: Boolean = true,
    recentColumns: Int = 2,
    recentRows: Int = 3,
    onOpenRecent: (org.tegro.yamp.domain.media.Album) -> Unit = {},
    onRow: (org.tegro.yamp.presentation.catalog.LibraryRow, String) -> Unit
) {
    val jellyfin = section.account.provider != org.tegro.yamp.domain.account.Provider.YANDEX
    Column(modifier) {
        if (header) {
            Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                tag?.let { org.tegro.yamp.presentation.account.AccountMark(it, 22.dp) }
                Spacer(Modifier.width(10.dp))
                // The service is the Y / J badge, not "· Yandex" text: the name gets the room (canvas `ac-order-effect`)
                SectionNameRule(Modifier.weight(1f)) {
                    Text(section.name, color = Color.White, fontSize = 17.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    org.tegro.yamp.presentation.common.ProviderBadge(section.account.provider ?: org.tegro.yamp.domain.account.Provider.YANDEX, size = 16.dp)
                    Box(Modifier.background(HiFi.Hairline))
                }
            }
        }
        // "This device": one status line — a scan in progress, a stick not connected (canvas `lo-lib`)
        section.local?.let { org.tegro.yamp.presentation.sources.LocalStatusLine(it) }
        section.rows.forEach { row ->
            val (icon, title) = when (row) {
                org.tegro.yamp.presentation.catalog.LibraryRow.LIKED ->
                    Icons.Rounded.Favorite to stringResource(if (jellyfin) R.string.library_row_favourites else R.string.library_row_liked)
                org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS -> Icons.AutoMirrored.Rounded.PlaylistPlay to stringResource(R.string.jellyfin_lib_playlists)
                org.tegro.yamp.presentation.catalog.LibraryRow.ALBUMS -> Icons.Rounded.Album to stringResource(R.string.jellyfin_lib_albums)
                org.tegro.yamp.presentation.catalog.LibraryRow.ARTISTS -> Icons.Rounded.Person to stringResource(R.string.jellyfin_lib_artists)
                org.tegro.yamp.presentation.catalog.LibraryRow.GENRES -> Icons.Rounded.Category to stringResource(R.string.jellyfin_lib_genres)
                org.tegro.yamp.presentation.catalog.LibraryRow.DOWNLOADED -> Icons.Rounded.DownloadDone to stringResource(R.string.library_row_downloaded)
                org.tegro.yamp.presentation.catalog.LibraryRow.FOLDERS -> Icons.Rounded.Folder to stringResource(R.string.library_row_folders)
            }
            SectionRow(icon, title, counts[row]) { onRow(row, title) }
        }
        RecentBlock(section.recent, showRecent, recentShelf, recentColumns, recentRows, onOpenRecent)
    }
}

/** The «Недавно добавленные» block of an account section: a shelf or a fixed grid. */
@Composable
private fun RecentBlock(
    recent: List<org.tegro.yamp.domain.media.Album>,
    visible: Boolean,
    shelf: Boolean,
    columns: Int,
    rows: Int,
    onOpen: (org.tegro.yamp.domain.media.Album) -> Unit
) {
    if (!visible || recent.isEmpty()) return
    Spacer(Modifier.height(10.dp))
    HiFiSectionHeader(stringResource(R.string.home_recently_added), Modifier.padding(top = 10.dp, bottom = 8.dp))
    if (shelf) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(recent, key = { it.ref.value }) { album ->
                RecentAlbumCard(album, Modifier.width(140.dp)) { onOpen(it) }
            }
        }
    } else {
        recent.take(columns * rows).chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { album -> Box(Modifier.weight(1f)) { RecentAlbumCard(album) { onOpen(it) } } }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * An account section's header after the marker: the name (ellipsized), its service badge and a hairline to the end —
 * the name takes all the room the badge and a short rule leave (a weighted pair would cap it at half).
 */
@Composable
private fun SectionNameRule(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content, modifier) { parts, constraints ->
        val gap = 6.dp.roundToPx()
        val ruleGap = 8.dp.roundToPx()
        val minRule = 16.dp.roundToPx()
        val badge = parts[1].measure(androidx.compose.ui.unit.Constraints())
        val nameMax = (constraints.maxWidth - badge.width - gap - ruleGap - minRule).coerceAtLeast(0)
        val name = parts[0].measure(androidx.compose.ui.unit.Constraints(maxWidth = nameMax))
        val ruleStart = name.width + gap + badge.width + ruleGap
        val rule = parts[2].measure(androidx.compose.ui.unit.Constraints.fixed((constraints.maxWidth - ruleStart).coerceAtLeast(0), 1.dp.roundToPx()))
        val height = maxOf(name.height, badge.height)
        layout(constraints.maxWidth, height) {
            name.placeRelative(0, (height - name.height) / 2)
            badge.placeRelative(name.width + gap, (height - badge.height) / 2)
            rule.placeRelative(ruleStart, (height - rule.height) / 2)
        }
    }
}

/** Narrower than this (dp), a landscape Library shows Shuffle as an icon only (the fold's cover screen). */
private const val NARROW_LANDSCAPE_DP = 960

/** An album card of the «Недавно добавленные» block: a shelf cell (width from [modifier]) or a grid cell. */
@Composable
private fun RecentAlbumCard(album: org.tegro.yamp.domain.media.Album, modifier: Modifier = Modifier, onClick: (org.tegro.yamp.domain.media.Album) -> Unit) {
    Column(modifier.hifiPress({ onClick(album) })) {
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).cover(album.cover?.key, CoverSize.Medium).crossfade(true).build(),
            contentDescription = album.title.ifEmpty { null },
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .hifiSoftShadow(RoundedCornerShape(16.dp), 18.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(HiFi.Placeholder)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
        )
        Spacer(Modifier.height(9.dp))
        Text(album.title, style = HiFiType.CardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(album.artists.joinToString { it.name }, style = HiFiType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Covers in rows of [columns]; each row is one lazy item so long grids stay cheap. */
private fun LazyListScope.coverGrid(tracks: List<Track>, columns: Int, onClick: (Track) -> Unit) {
    items(tracks.chunked(columns), key = { row -> "grid_" + row.joinToString("|") { it.id } }, contentType = { "cover_row" }) { row ->
        Row(Modifier.fillMaxWidth().padding(bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            row.forEach { track -> CoverCard(track, Modifier.weight(1f)) { onClick(track) } }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
internal fun CoverCard(track: Track, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val context = LocalContext.current
    Column(
        // Only the top corners are rounded: a fully rounded clip would shave the first letter off the caption
        modifier = modifier
            .hifiPress(onClick)
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context).cover(track.coverUri, CoverSize.Medium).crossfade(true).build(),
            contentDescription = track.title.ifEmpty { null },
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .hifiSoftShadow(RoundedCornerShape(16.dp), 18.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(HiFi.Placeholder)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
        )
        Spacer(Modifier.height(9.dp))
        Text(track.title.ifEmpty { stringResource(R.string.bez_nazvaniya) }, style = HiFiType.CardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(track.artists.joinToString { it.name }, style = HiFiType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PlaylistsPage(
    modifier: Modifier,
    playlists: List<Playlist>,
    columns: Int,
    viewMode: ViewMode,
    accountName: String?,
    account: org.tegro.yamp.domain.account.AccountId?,
    ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>,
    reason: org.tegro.yamp.domain.provider.PlaylistUnavailableReason?,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpen: (Playlist) -> Unit,
    onCreate: (String) -> Unit
) {
    var naming by remember { mutableStateOf(false) }
    if (naming) {
        PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            onConfirm = { onCreate(it); naming = false },
            onDismiss = { naming = false }
        )
    }
    val canCreate = org.tegro.yamp.domain.provider.PlaylistOp.CREATE in ops
    val hold = org.tegro.yamp.presentation.media.rememberPlaylistHold(account, ops)
    val wide = org.tegro.yamp.utils.currentWindowSizeDp().widthDp
    val grid = remember(wide) { adaptiveGridLayout((wide - 40).dp, gap = 12.dp) }
    val listColumns = remember(wide) { ListColumns.of((wide - 32).dp) }
    LazyColumn(modifier = modifier.fillMaxSize().statusBarsPadding(), contentPadding = contentPadding) {
        item(key = "header") {
            val landscape = wide > org.tegro.yamp.utils.currentWindowSizeDp().heightDp
            LibraryPageHeader(
                horizontalPadding = 0.dp,
                title = stringResource(R.string.library_playlists_row),
                subtitle = listOfNotNull(
                    accountName,
                    russianQuantityString(playlists.size, R.string.playlists_count_one, R.string.playlists_count_few, R.string.playlists_count_many)
                ).joinToString(" · "),
                backLabel = stringResource(R.string.cd_nazad),
                onBack = onBack,
                inline = landscape,
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                trailing = if (canCreate) { { org.tegro.yamp.presentation.common.NewPlaylistButton { naming = true } } } else null
            )
        }
        if (!canCreate) item(key = "note") {
            org.tegro.yamp.presentation.common.PlaylistsPageNote(stringResource(org.tegro.yamp.presentation.common.playlistReadonlyHint(reason)))
        }
        if (org.tegro.yamp.presentation.common.showsPlaylistsEmptyNote(playlists.isEmpty(), ops)) item(key = "empty") { org.tegro.yamp.presentation.common.PlaylistsEmptyNote() }
        if (viewMode == ViewMode.GRID) {
            itemsIndexed(playlists.chunked(grid.columns), key = { _, row -> "pl_" + row.joinToString("|") { it.ref.value } }, contentType = { _, _ -> "playlist_card_row" }) { rowIndex, row ->
                Row(Modifier.fillMaxWidth().padding(top = if (rowIndex == 0) 12.dp else 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { playlist ->
                        MediaCard(
                            title = playlist.title,
                            subtitle = russianQuantityString(playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
                            cover = playlist.coverUri,
                            placeholder = Icons.AutoMirrored.Rounded.PlaylistPlay,
                            width = grid.cardWidth,
                            onClick = { onOpen(playlist) },
                            onLongClick = hold(playlist)
                        )
                    }
                }
            }
        } else {
            items(playlists.chunked(listColumns), key = { row -> row.joinToString("|") { it.ref.value } }, contentType = { "playlist_row" }) { rowItems ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    rowItems.forEach { playlist ->
                        Box(Modifier.weight(1f)) {
                            MediaRow(
                                title = playlist.title,
                                subtitle = russianQuantityString(playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
                                cover = playlist.coverUri,
                                placeholder = Icons.AutoMirrored.Rounded.PlaylistPlay,
                                onClick = { onOpen(playlist) },
                                onLongClick = hold(playlist)
                            )
                        }
                    }
                    if (rowItems.size < listColumns) repeat(listColumns - rowItems.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
