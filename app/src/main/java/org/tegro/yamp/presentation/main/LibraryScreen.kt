package org.tegro.yamp.presentation.main

import org.tegro.yamp.presentation.main.components.SettingsUiState
import org.tegro.yamp.presentation.main.components.SettingsSheet
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.presentation.main.components.SettingsActions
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
import androidx.compose.material.icons.rounded.FavoriteBorder
import org.tegro.yamp.presentation.hifi.hifiSoftShadow
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import org.tegro.yamp.R
import org.tegro.yamp.data.download.DownloadQueueState
import org.tegro.yamp.data.download.DownloadStatus
import org.tegro.yamp.presentation.main.components.DownloadBanner
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.presentation.hifi.GlassPillButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiMotion
import org.tegro.yamp.presentation.hifi.HiFiSectionHeader
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.IconPlaque
import org.tegro.yamp.presentation.hifi.MetalPillButton
import org.tegro.yamp.presentation.main.components.DownloadProgressModal

/** A page the Library draws itself; every account's lists are pages of the catalog stack (5a-5). */
enum class LibrarySection { HISTORY }

/**
 * The saved section: a name an earlier version wrote (the removed Liked, Downloaded and Playlists pages) is the root,
 * never a crash. Pure.
 */
internal fun librarySectionOf(name: String?): LibrarySection? = LibrarySection.entries.firstOrNull { it.name == name }

/** The list starts to show under the header; below it, nothing is cut by a hard line. */
private val LibraryFadeStart = 56.dp
private val LibraryFadeLength = 22.dp

/**
 * "Моя музыка": each account's section — its library rows (each opens a page of the catalog stack, 5a-5) and its own Play /
 * Shuffle (Phase 11 §3.6) — then History. With exactly one account there is no section header: the big Play / Shuffle and the
 * recently added covers of that account (D58). Settings — the only entry to the account — sit behind the button in the header.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    tracks: List<Track>,
    /** The wheel side (Settings → Interface): left-hand puts the header's settings button at the left edge. */
    controlsOnLeft: Boolean = false,
    /** The only section's likes are loading (a Yandex account alone); ignored with several sections. */
    isLoading: Boolean,
    loadFailed: Boolean = false,
    /** The audio downloads of every item and every account's likes (5c-1): the banner under the title; nothing when idle. */
    downloadStatus: DownloadStatus = DownloadStatus.Idle,
    /** A cover of the Recent grid (the only section's liked list, [tracks]). */
    onTrackClick: (String) -> Unit,
    /**
     * A section's Play / Shuffle, or the big pair of the only section: the account's liked / favourite tracks in its own queue.
     * No default: the caller names the account's player.
     */
    onPlayAccount: (org.tegro.yamp.domain.account.AccountId, Boolean) -> Unit,
    onDownloadAllClick: () -> Unit,
    /** The banner's Cancel, the notification's: every download stops after its file in progress. */
    onCancelDownload: () -> Unit,
    /** A failed run's banner is closed until the next run. */
    onDismissDownloadFailure: () -> Unit = {},
    /** Whether Settings is open: it lives above the tabs, so an add-account flow comes back to it (D117). */
    settingsWindow: SettingsWindow,
    /** The signed-in accounts: Settings' entry and its Accounts page. */
    accounts: org.tegro.yamp.presentation.account.AccountsUi,
    settings: SettingsUiState = SettingsUiState(),
    settingsActions: SettingsActions = SettingsActions(),
    onRefresh: () -> Unit = {},
    /** A refresh is in flight (the pull-to-refresh indicator). */
    isRefreshing: Boolean = false,
    hasActiveTrack: Boolean = false,
    /** Rows of the last seven days, on the "History" row. */
    historyCount: Int = 0,
    /** The History page (D46), given the page modifier, the bottom clearance and the way back. */
    historyPage: @Composable (modifier: Modifier, contentBottom: androidx.compose.ui.unit.Dp, onBack: () -> Unit) -> Unit = { _, _, _ -> },
    /** One section per signed-in account (gap (e), canvas `hj-lib`): its rows with its own counts. */
    sections: List<org.tegro.yamp.presentation.catalog.AccountLibrary> = emptyList(),
    /** The accounts' markers, for the section headers. */
    accountTags: List<org.tegro.yamp.presentation.account.AccountTag> = emptyList(),
    /** A row of a section that opens a page of the catalog stack: a browse list or the Folders root. */
    onOpenPage: (org.tegro.yamp.presentation.catalog.CatalogPage) -> Unit = {}
) {
    // Exactly one account: no headers, the big Play / Shuffle and its recent covers (D58). Two or more: a pair of buttons in each header.
    val onlyAccount = sections.singleOrNull()
    // A locked account (D126) has no Play buttons, rows or liked list: its section says "Sign in again"
    val signInAgain = org.tegro.yamp.presentation.account.LocalSignInAgain.current
    val onlyLocked = onlyAccount != null && signInAgain?.locks(onlyAccount.account) == true
    var showProgressModal by remember { mutableStateOf(false) }
    var sectionName by rememberSaveable { mutableStateOf<String?>(null) }
    val section = librarySectionOf(sectionName)
    val sectionStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val back = rememberPredictiveBack(enabled = section != null) { sectionName = null }

    val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val contentStart = 20.dp
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val contentBottom = if (isLandscape) DockClearance + navigationBar else (if (hasActiveTrack) 168.dp else 100.dp)
    val columns = if (isLandscape) landscapeColumns(org.tegro.yamp.utils.currentWindowSizeDp().widthDp) else 2

    AnimatedContent(
        targetState = section,
        transitionSpec = {
            (fadeIn(HiFiMotion.standard()) + slideInVertically(HiFiMotion.standard()) { it / 40 }) togetherWith fadeOut(HiFiMotion.quick())
        },
        label = "library_section"
    ) { shown ->
        sectionStates.SaveableStateProvider(if (shown != null) "section:" + shown.name else "root") {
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
                val bigButtons = onlyAccount != null && !isLandscape && !onlyLocked
                // The download banner is the list's first item, under the title and before Play / Shuffle (5c-1); nothing while idle
                if (downloadStatus !is DownloadStatus.Idle) {
                    item(key = "download_banner") {
                        DownloadBanner(
                            status = downloadStatus,
                            controlsOnLeft = controlsOnLeft,
                            landscape = isLandscape,
                            onOpen = {
                                // A failed run's «Retry» lives on the Storage page
                                if (downloadStatus is DownloadStatus.Failed) settingsWindow.open(SettingsPage.STORAGE)
                                else showProgressModal = true
                            },
                            onCancel = onCancelDownload,
                            onDismiss = onDismissDownloadFailure,
                            modifier = Modifier.padding(bottom = if (bigButtons) 14.dp else 10.dp)
                        )
                    }
                }
                if (bigButtons && onlyAccount != null) {
                    item(key = "buttons") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            MetalPillButton(stringResource(R.string.library_listen), { onPlayAccount(onlyAccount.account, false) }, Modifier.weight(1f), icon = Icons.Rounded.PlayArrow)
                            GlassPillButton(stringResource(R.string.library_shuffle), { onPlayAccount(onlyAccount.account, true) }, Modifier.weight(1f), icon = Icons.Rounded.Shuffle)
                        }
                    }
                }
                // A lone locked account is named too: the card alone would not say whose it is
                val headers = org.tegro.yamp.presentation.catalog.showsAccountHeaders(sections) || onlyLocked
                val openRow: (org.tegro.yamp.presentation.catalog.AccountLibrary, org.tegro.yamp.presentation.catalog.LibraryRow, String) -> Unit = { section, row, title ->
                    openLibraryRow(section.account, row, title, onOpenPage)
                }
                if (isLandscape && sections.size > 1) {
                    // Phone on its side (canvas `hj-lib-land`): the accounts side by side, one column each
                    item(key = "sections") {
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            sections.forEach { section ->
                                AccountLibrarySection(
                                    section, accountTags.firstOrNull { it.key == section.account.value }, headers,
                                    { shuffle -> onPlayAccount(section.account, shuffle) },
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
                                section, accountTags.firstOrNull { it.key == section.account.value }, headers,
                                { shuffle -> onPlayAccount(section.account, shuffle) },
                                Modifier.padding(top = if (index == 0) (if (bigButtons) 10.dp else 0.dp) else 14.dp),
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
                // The likes' states are a Yandex account's: with one Jellyfin or local account there are none to load or to miss
                if (onlyAccount?.account?.provider == org.tegro.yamp.domain.account.Provider.YANDEX && !onlyLocked) when (LoadState.of(tracks, tracks.isEmpty(), isLoading, loadFailed)) {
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
                val gear: @Composable () -> Unit = {
                    HiFiWellButton(onClick = { settingsWindow.open() }, contentDescription = stringResource(R.string.library_settings)) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, tint = Color.White.copy(alpha = 0.86f), modifier = Modifier.size(20.dp))
                    }
                }
                // Landscape (canvas `hj-lib-land`): Play / Shuffle sit in the title row
                val landButtons: @Composable () -> Unit = {
                    if (isLandscape && onlyAccount != null) {
                        val play: (Boolean) -> Unit = { shuffle -> onPlayAccount(onlyAccount.account, shuffle) }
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
                    Spacer(Modifier.width(12.dp))
                    title()
                } else {
                    title()
                    landButtons()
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
            LibrarySection.HISTORY -> historyPage(Modifier.predictiveBack(back), contentBottom) { sectionName = null }
        }
        }
    }

    if (settingsWindow.isOpen) {
        SettingsSheet(
            window = settingsWindow,
            state = settings,
            accounts = accounts,
            actions = settingsActions.copy(onDownloadAll = {
                onDownloadAllClick()
                showProgressModal = true
            })
        )
    }

    // The progress dialog of the banner (and of Settings' «Download all collection»): the same one the Library header's spinner opened
    val fetching = downloadStatus is DownloadStatus.Downloading || downloadStatus is DownloadStatus.Waiting
    if (showProgressModal && fetching) {
        DownloadProgressModal(
            state = if (downloadStatus is DownloadStatus.Downloading) DownloadQueueState.RUNNING else DownloadQueueState.WAITING,
            progressInfo = (downloadStatus as? DownloadStatus.Downloading)?.takeIf { it.total > 0 }
                ?.let { DownloadProgressInfo(it.done, it.total, it.title, "") },
            onDismiss = { showProgressModal = false },
            onCancel = {
                onCancelDownload()
                showProgressModal = false
            }
        )
    }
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

/** What a row of an account's section opens: a page of the catalog stack, the same for every account (5a-5). */
internal fun openLibraryRow(
    account: org.tegro.yamp.domain.account.AccountId,
    row: org.tegro.yamp.presentation.catalog.LibraryRow,
    title: String,
    onOpenPage: (org.tegro.yamp.presentation.catalog.CatalogPage) -> Unit
) {
    fun browse(kind: org.tegro.yamp.presentation.catalog.BrowseKind) = onOpenPage(org.tegro.yamp.presentation.catalog.CatalogPage.Browse(kind, title, account))
    when (row) {
        org.tegro.yamp.presentation.catalog.LibraryRow.LIKED -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.FAVOURITES)
        org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.PLAYLISTS)
        org.tegro.yamp.presentation.catalog.LibraryRow.ALBUMS -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.ALBUMS)
        org.tegro.yamp.presentation.catalog.LibraryRow.ARTISTS -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.ARTISTS)
        org.tegro.yamp.presentation.catalog.LibraryRow.GENRES -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.GENRES)
        org.tegro.yamp.presentation.catalog.LibraryRow.DOWNLOADED -> browse(org.tegro.yamp.presentation.catalog.BrowseKind.DOWNLOADED)
        org.tegro.yamp.presentation.catalog.LibraryRow.FOLDERS -> onOpenPage(org.tegro.yamp.presentation.folders.rootFolderPage(account, title))
    }
}

/**
 * One account's section (canvas `hj-lib`): marker, name and service over a hairline, and its own round Play and Shuffle
 * buttons at the right edge (Phase 11 §3.6) — all only with more than one account — then its rows with the section's own
 * counts. [onPlay] plays this account's liked / favourite tracks (true: shuffled).
 */
@Composable
internal fun AccountLibrarySection(
    section: org.tegro.yamp.presentation.catalog.AccountLibrary,
    tag: org.tegro.yamp.presentation.account.AccountTag?,
    header: Boolean,
    onPlay: (shuffle: Boolean) -> Unit,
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
    val signInAgain = org.tegro.yamp.presentation.account.LocalSignInAgain.current?.takeIf { it.locks(section.account) }
    Column(modifier) {
        if (header) {
            // The column's own width decides the header (a head unit at 150 % holds six columns of about 180 dp): 44 dp targets on the
            // phone, 56 dp on the head unit and wide screens (DESIGN_GUIDE §5, §6) while the name keeps its room, see [sectionHeaderPlan]
            val big = org.tegro.yamp.presentation.account.isHeadUnitWidth()
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val plan = sectionHeaderPlan(maxWidth, big)
                Row(Modifier.fillMaxWidth().height(plan.button), verticalAlignment = Alignment.CenterVertically) {
                    if (plan.mark) {
                        tag?.let { org.tegro.yamp.presentation.account.AccountMark(it, SectionMark) }
                        Spacer(Modifier.width(SectionMarkGap))
                    }
                    // The service is the Y / J badge, not "· Yandex" text: the name gets the room, and is cut first in a narrow column
                    // (canvas `ac-order-effect`)
                    SectionNameRule(Modifier.weight(1f)) {
                        Text(section.name, color = Color.White, fontSize = 17.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (plan.badge) org.tegro.yamp.presentation.common.ProviderBadge(section.account.provider ?: org.tegro.yamp.domain.account.Provider.YANDEX, size = 16.dp)
                        Box(Modifier.background(HiFi.Hairline))
                    }
                    if (signInAgain == null) {
                        Spacer(Modifier.width(plan.gap))
                        SectionPlayButtons(section.name, plan.button, plan.gap, section.hasMusicToPlay, onPlay)
                    }
                }
            }
        }
        if (signInAgain != null) {
            org.tegro.yamp.presentation.account.SignInAgainCard(section.account, signInAgain, Modifier.padding(top = 6.dp))
            return@Column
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
            SectionRow(icon, title, section.counts[row]) { onRow(row, title) }
        }
        org.tegro.yamp.presentation.common.CoversOf(section.account) {
            RecentBlock(section.recent, showRecent, recentShelf, recentColumns, recentRows, onOpenRecent)
        }
    }
}

/** The round buttons of a section header: [name]'s liked / favourite tracks, in order or shuffled; dimmed while there is nothing to play. */
@Composable
private fun SectionPlayButtons(name: String, size: Dp, gap: Dp, playable: Boolean, onPlay: (shuffle: Boolean) -> Unit) {
    val icon = (size.value / 2f).dp
    HiFiWellButton(
        onClick = { onPlay(false) }, contentDescription = stringResource(R.string.library_section_play, name), size = size, enabled = playable
    ) {
        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White.copy(alpha = 0.86f), modifier = Modifier.size(icon))
    }
    Spacer(Modifier.width(gap))
    HiFiWellButton(
        onClick = { onPlay(true) }, contentDescription = stringResource(R.string.library_section_shuffle, name), size = size, enabled = playable
    ) {
        Icon(Icons.Rounded.Shuffle, contentDescription = null, tint = Color.White.copy(alpha = 0.86f), modifier = Modifier.size(icon))
    }
}

/**
 * What a section header shows in a column [columnWidth] wide (Phase 11 §3.6). The account's name always keeps [SectionNameMin];
 * what gives way for it, in this order: the buttons shrink stepwise (56 → 48 → 40 dp on a wide screen, 44 → 40 dp on a phone,
 * never below 40), then the service badge goes, then the avatar mark and tighter gaps, and only then the name itself is cut.
 */
internal data class SectionHeaderPlan(val button: Dp, val badge: Boolean, val mark: Boolean, val gap: Dp)

internal fun sectionHeaderPlan(columnWidth: Dp, wide: Boolean): SectionHeaderPlan {
    val sizes = if (wide) listOf(SectionButtonBig, 48.dp, SectionButtonMin) else listOf(SectionButton, SectionButtonMin)
    // What the buttons and the mark take; the rest is the name's (plus the badge and the rule)
    fun rest(button: Dp, mark: Boolean, gap: Dp) = columnWidth - button * 2 - gap * 2 - if (mark) SectionMark + SectionMarkGap else 0.dp
    sizes.firstOrNull { rest(it, true, SectionGap) >= SectionNameMin + SectionBadgeSlot }
        ?.let { return SectionHeaderPlan(it, badge = true, mark = true, SectionGap) }
    val smallest = sizes.last()
    if (rest(smallest, true, SectionGap) >= SectionNameMin) return SectionHeaderPlan(smallest, badge = false, mark = true, SectionGap)
    return SectionHeaderPlan(smallest, badge = false, mark = false, SectionGapTight)
}

/** A section header's button on the phone (DESIGN_GUIDE §6) and on the head unit and wide screens (§5); the least it shrinks to. */
private val SectionButton = 44.dp
private val SectionButtonBig = 56.dp
private val SectionButtonMin = 40.dp

/** The avatar mark and its gap to the name; the gaps around the buttons (tight in a very narrow column). */
private val SectionMark = 22.dp
private val SectionMarkGap = 10.dp
private val SectionGap = 8.dp
private val SectionGapTight = 6.dp

/** The room the account's name keeps; the badge's slot is its 16 dp and the 6 dp gap before it. */
private val SectionNameMin = 72.dp
private val SectionBadgeSlot = 22.dp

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
 * An account section's header after the marker: the name (ellipsized), its service badge (when the column has room, see
 * [sectionHeaderPlan]) and a hairline to the end — the name takes all the room the badge leaves (a weighted pair would cap it
 * at half), the rule only what is left, and none when that is under a short stub.
 */
@Composable
private fun SectionNameRule(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content, modifier) { parts, constraints ->
        val gap = 6.dp.roundToPx()
        val ruleGap = 8.dp.roundToPx()
        val minRule = 16.dp.roundToPx()
        // Three parts: name, badge, rule; with no badge: name, rule
        val badge = if (parts.size > 2) parts[1].measure(androidx.compose.ui.unit.Constraints()) else null
        val badgeSpace = if (badge != null) badge.width + gap else 0
        val name = parts[0].measure(androidx.compose.ui.unit.Constraints(maxWidth = (constraints.maxWidth - badgeSpace).coerceAtLeast(0)))
        val ruleStart = name.width + badgeSpace + ruleGap
        val ruleWidth = (constraints.maxWidth - ruleStart).let { if (it < minRule) 0 else it }
        val rule = parts.last().measure(androidx.compose.ui.unit.Constraints.fixed(ruleWidth, 1.dp.roundToPx()))
        val height = maxOf(name.height, badge?.height ?: 0)
        layout(constraints.maxWidth, height) {
            name.placeRelative(0, (height - name.height) / 2)
            badge?.placeRelative(name.width + gap, (height - badge.height) / 2)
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
            model = ImageRequest.Builder(LocalContext.current).cover(album.cover?.key, CoverSize.Medium, org.tegro.yamp.presentation.common.LocalCoverOwner.current).crossfade(true).build(),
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
            model = ImageRequest.Builder(context).cover(track.coverUri, CoverSize.Medium, org.tegro.yamp.presentation.common.LocalCoverOwner.current).crossfade(true).build(),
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
