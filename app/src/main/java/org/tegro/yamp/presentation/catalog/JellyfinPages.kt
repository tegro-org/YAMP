package org.tegro.yamp.presentation.catalog

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.presentation.common.LibraryPageHeader
import org.tegro.yamp.presentation.common.NewPlaylistButton
import org.tegro.yamp.presentation.common.PlaylistsEmptyNote
import org.tegro.yamp.presentation.common.PlaylistsPageNote
import org.tegro.yamp.presentation.common.playlistReadonlyHint
import org.tegro.yamp.presentation.common.showsPlaylistsEmptyNote
import org.tegro.yamp.domain.provider.PlaylistOp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.tegro.yamp.presentation.common.ListColumns
import org.tegro.yamp.presentation.common.MediaCard
import org.tegro.yamp.presentation.common.MediaRow
import androidx.compose.ui.graphics.vector.ImageVector
import org.tegro.yamp.presentation.common.adaptiveGridLayout
import org.tegro.yamp.domain.model.ViewMode
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.media.itemCardOverlay
import org.tegro.yamp.presentation.media.itemDownloaded
import org.tegro.yamp.presentation.media.itemRowTrailing
import org.tegro.yamp.domain.repository.SettingsRepository
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiActivityIndicator
import org.tegro.yamp.presentation.hifi.HiFiEmptyState
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.HiFiSectionHeader
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.hifi.appearOnce
import org.tegro.yamp.presentation.hifi.rememberAppearance
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.utils.russianQuantityString

/**
 * A library list page of any account (S4; one page per section, 5a-5): one header, rows in List or cards in Grid — the
 * mode comes from Settings → Interface → Music — and pages load as the end comes into view; while a server is away the
 * last visit shows under the banner (canvas `jf-unreachable`). Liked / Favourites and Downloaded are track lists with
 * the account's hearts and the downloaded badge; Liked / Favourites also has the account's download button (canvas
 * `p5-one-*`).
 */
@Composable
fun BrowsePageScreen(
    state: CatalogPageState,
    contentBottom: Dp,
    actions: CatalogActions,
    currentTrackId: String? = null,
    isPlaying: Boolean = false,
    viewMode: ViewMode = ViewMode.LIST,
    /** The account's name for the header ("Home Media", "Anna"): the page's own server name wins. */
    accountName: String? = null,
    /** The account's marker in the header, with more than one account (D58). */
    accountTag: org.tegro.yamp.presentation.account.AccountTag? = null,
    /** The liked ids of the page's account. */
    likedTrackIds: Set<String> = emptySet(),
    downloadedTrackIds: Set<String> = emptySet(),
    /** The folded favourites groups, `<account>|<kind>|<group>` (5c-1): a group not in it is expanded. Required: no default hides an unwired page. */
    foldedGroups: Set<String>
) {
    val page = state.page as CatalogPage.Browse
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val list = rememberLazyListState()
    val tracks = state.tracks.orEmpty()
    val items = state.browse?.items.orEmpty()
    val isTracks = page.kind == BrowseKind.FAVOURITES || page.kind.isDownloaded
    // Downloads are a working set: a list in both modes. Genres have no art worth a card.
    val grid = viewMode == ViewMode.GRID && !page.kind.isDownloaded && page.kind != BrowseKind.GENRES
    val backLabel = stringResource(R.string.cd_nazad)
    // The Playlists page (5a-4): what the page's account can do decides the «+», the row menu and the old-server hint
    val playlistsPage = page.kind == BrowseKind.PLAYLISTS
    // One subtitle for every provider (S4): the account (or the server), then the count once the list is known
    val complete = state.browse?.next == null
    val count = when {
        isTracks -> state.tracks?.let { russianQuantityString(it.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many) }
        playlistsPage -> items.size.takeIf { state.browse != null && complete }
            ?.let { russianQuantityString(it, R.string.playlists_count_one, R.string.playlists_count_few, R.string.playlists_count_many) }
        complete && items.isNotEmpty() -> items.size.toString()
        else -> null
    }
    val subtitle = listOfNotNull(state.accountLabel ?: state.serverName ?: accountName, count).joinToString(" · ").ifEmpty { null }
    val mark: (@Composable () -> Unit)? = accountTag?.takeIf { isTracks || playlistsPage }
        ?.let { tag -> { org.tegro.yamp.presentation.account.AccountMark(tag, 16.dp) } }
    // "This device": everything is on it, so nothing there says anything about downloads
    val badges = page.account.provider != org.tegro.yamp.domain.account.Provider.LOCAL
    val download = state.download?.takeIf {
        page.kind == BrowseKind.FAVOURITES && tracks.isNotEmpty() && !state.isLoading && !state.noPlus
    }
    var showProgress by androidx.compose.runtime.saveable.rememberSaveable(page) { mutableStateOf(false) }
    LaunchedEffect(state.download?.state) {
        if (state.download?.state == org.tegro.yamp.data.download.DownloadQueueState.IDLE) showProgress = false
    }
    if (showProgress && download != null && download.state != org.tegro.yamp.data.download.DownloadQueueState.IDLE) {
        org.tegro.yamp.presentation.main.components.DownloadProgressModal(
            state = download.state,
            progressInfo = download.progress,
            onDismiss = { showProgress = false },
            onCancel = {
                actions.onCancelDownload(page.account)
                showProgress = false
            },
            waitingForTurn = download.waitingForTurn
        )
    }
    val appearance = rememberAppearance(page)
    // Track rows reach the page's edges (TrackItem pads itself), so their covers line up with the back button
    val side = if (isTracks) 0.dp else 16.dp
    val inset = 16.dp - side
    val ops = remember(page.account, state.browse) { if (playlistsPage) actions.playlistOps(page.account) else emptySet() }
    val canCreate = PlaylistOp.CREATE in ops
    var naming by remember(page) { mutableStateOf(false) }
    if (naming) {
        org.tegro.yamp.presentation.main.components.PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            onConfirm = { actions.onCreatePlaylist(page.account, it); naming = false },
            onDismiss = { naming = false }
        )
    }
    // A playlist of another user that the account liked (Yandex) has no rename / delete in its menu
    val holdPlaylist = org.tegro.yamp.presentation.media.rememberPlaylistHold(page.account, ops) { actions.playlistEditable(page.account, it.ref) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cards = remember(maxWidth) { adaptiveGridLayout(maxWidth - 32.dp, gap = 12.dp) }
        // List mode: as many columns of rows as the width takes (S4, ListColumns)
        val rowColumns = if (grid) 1 else ListColumns.of(maxWidth - 32.dp)
        val perRow = if (grid) cards.columns else rowColumns
        // «Favourites · N» / «All · N» (5b step 6a): headers between row groups; a page without favourites has none
        val groups = state.browse?.groups
        val itemHearts = org.tegro.yamp.presentation.media.LocalItemHearts.current
        val favouritesText = groups?.let { stringResource(R.string.browse_group_favourites, it.favourites) }
        val allText = groups?.let { stringResource(if (it.own) R.string.browse_group_own else R.string.browse_group_all, it.all) }
        // A folded group shows its header and none of its rows (5c-1); a page without groups has nothing to fold
        val foldedFavourites = groups != null && SettingsRepository.groupFoldKey(page.account.value, page.kind.name, GROUP_FAVOURITES) in foldedGroups
        val foldedAll = groups != null && SettingsRepository.groupFoldKey(page.account.value, page.kind.name, GROUP_ALL) in foldedGroups
        val rows = remember(items, groups, perRow, grid, favouritesText, allText, foldedFavourites, foldedAll) {
            browseEntries(items, groups, perRow, grid, favouritesText.orEmpty(), allText.orEmpty(), foldedFavourites, foldedAll)
        }
        val nearEnd by remember(rows) {
            derivedStateOf { (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= list.layoutInfo.totalItemsCount - 3 }
        }
        // «All» folded: its rows are not on screen, so the end of the list is not near; the page does not read the rest of a hidden group
        LaunchedEffect(nearEnd, state.browse?.next, foldedAll) { if (nearEnd && !foldedAll && state.browse?.next != null) actions.onLoadMore() }

        LazyColumn(
            state = list,
            contentPadding = PaddingValues(start = side, end = side, bottom = contentBottom),
            modifier = Modifier.fillMaxSize().predictiveBack(back).navigationBarsPadding()
        ) {
            item(key = "header") {
                Column(Modifier.statusBarsPadding().padding(horizontal = inset, vertical = 8.dp)) {
                    val playButtons: @Composable androidx.compose.foundation.layout.RowScope.(Boolean) -> Unit = { weighted ->
                        val playModifier = if (weighted) Modifier.weight(1f) else Modifier.widthIn(min = 150.dp)
                        val shuffleModifier = if (weighted) Modifier.weight(1f) else Modifier.widthIn(min = 170.dp)
                        org.tegro.yamp.presentation.hifi.MetalPillButton(
                            stringResource(R.string.library_listen), { actions.onPlay(page, tracks, null, false) }, playModifier,
                            icon = Icons.Rounded.PlayArrow, height = if (weighted) 48.dp else 44.dp
                        )
                        org.tegro.yamp.presentation.hifi.GlassPillButton(
                            stringResource(R.string.library_shuffle), { actions.onPlay(page, tracks, null, true) }, shuffleModifier,
                            icon = Icons.Rounded.Shuffle, height = if (weighted) 48.dp else 44.dp
                        )
                    }
                    LibraryPageHeader(
                        title = page.title,
                        subtitle = subtitle,
                        backLabel = backLabel,
                        onBack = actions.onBack,
                        inline = landscape,
                        horizontalPadding = 0.dp,
                        account = mark,
                        actions = if (isTracks && tracks.isNotEmpty() && landscape) { { playButtons(false) } } else null,
                        trailing = when {
                            playlistsPage && canCreate -> { { NewPlaylistButton { naming = true } } }
                            download != null -> { {
                                // Landscape: Play / Shuffle stand just before it
                                if (landscape) Spacer(Modifier.width(12.dp))
                                DownloadLikesButton(download, { actions.onDownloadLikes(page.account) }) { showProgress = true }
                            } }
                            else -> null
                        }
                    )
                    if (playlistsPage && !canCreate && !state.isLoading) {
                        PlaylistsPageNote(stringResource(playlistReadonlyHint(actions.playlistReason(page.account))))
                    }
                    if (state.noPlus && page.kind == BrowseKind.FAVOURITES && !state.isLoading) {
                        PlaylistsPageNote(stringResource(R.string.library_likes_no_plus))
                    }
                    if (isTracks && tracks.isNotEmpty() && !landscape) {
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            playButtons(true)
                        }
                    }
                }
            }
            if (state.offline) item(key = "offline") {
                Box(Modifier.padding(horizontal = inset)) { OfflineBanner(state.serverName, actions.onRetry) }
            }
            when {
                state.isLoading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(start = inset, end = inset, top = 12.dp), count = 6) }
                state.failed && items.isEmpty() && tracks.isEmpty() -> item(key = "failed") {
                    HiFiErrorState(
                        onRetry = actions.onRetry,
                        message = stringResource(if (state.refused) R.string.playlist_msg_unavailable else R.string.catalog_load_failed)
                    )
                }
                isTracks && tracks.isEmpty() -> item(key = "empty") {
                    HiFiEmptyState(
                        icon = if (page.kind.isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.FavoriteBorder,
                        title = stringResource(emptyTracksText(page))
                    )
                }
                isTracks -> {
                    if (viewMode == ViewMode.GRID && page.kind == BrowseKind.FAVOURITES) {
                        itemsIndexed(tracks.chunked(cards.columns), key = { _, row -> row.joinToString("|") { it.ref.value } }) { rowIndex, row ->
                            Row(
                                Modifier.fillMaxWidth().padding(start = inset, end = inset, top = if (rowIndex == 0) 12.dp else 24.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                row.forEachIndexed { column, track ->
                                    MediaCard(
                                        title = track.title.ifEmpty { stringResource(R.string.bez_nazvaniya) },
                                        subtitle = track.artists.joinToString { it.name },
                                        cover = track.cover?.key,
                                        placeholder = Icons.Rounded.Album,
                                        width = cards.cardWidth,
                                        playing = isPlaying && track.ref.id == currentTrackId,
                                        onClick = { actions.onPlay(page, tracks, rowIndex * cards.columns + column, false) }
                                    )
                                }
                            }
                        }
                    } else {
                        itemsIndexed(tracks.chunked(rowColumns), key = { _, row -> row.joinToString("|") { it.ref.value } }, contentType = { _, _ -> "track_row" }) { rowIndex, rowItems ->
                            val appear = if (rowColumns == 1) Modifier.appearOnce(appearance, rowItems.first().ref.value, rowIndex) else Modifier
                            Row(appear.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                rowItems.forEachIndexed { column, track ->
                                    Box(Modifier.weight(1f)) {
                                        org.tegro.yamp.presentation.main.components.TrackItem(
                                            track = track,
                                            isPlaying = isPlaying && track.ref.id == currentTrackId,
                                            isLiked = state.hearts && track.ref.id in likedTrackIds,
                                            isDownloaded = badges && track.ref.id in downloadedTrackIds,
                                            onToggleLike = { actions.onToggleLike(track, page.account) },
                                            onClick = { actions.onPlay(page, tracks, rowIndex * rowColumns + column, false) },
                                            showLike = state.hearts
                                        )
                                    }
                                }
                                if (rowItems.size < rowColumns) repeat(rowColumns - rowItems.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                // A read-only page shows its hint (under the header) and no "Tap + to create"
                items.isEmpty() && playlistsPage -> if (showsPlaylistsEmptyNote(true, ops)) item(key = "empty") { PlaylistsEmptyNote(Modifier.padding(horizontal = 4.dp)) }
                items.isEmpty() -> item(key = "empty") {
                    HiFiEmptyState(icon = Icons.Rounded.LibraryMusic, title = stringResource(R.string.jellyfin_list_empty))
                }
                else -> {
                itemsIndexed(rows, key = { _, entry -> entry.key }, contentType = { _, entry -> entry.type }) { _, entry ->
                    if (entry is BrowseEntry.Header) {
                        BrowseGroupHeader(entry.text, entry.gap, entry.folded) {
                            actions.onSetGroupFolded(page.account, page.kind.name, entry.group, !entry.folded)
                        }
                        return@itemsIndexed
                    }
                    val row = (entry as BrowseEntry.Cells).items
                    if (grid) {
                        Row(Modifier.fillMaxWidth().padding(top = entry.gap), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { item ->
                                val visual = browseVisual(item, page, actions, holdPlaylist)
                                // The «Favourites» group's cards carry the heart on the cover (5b step 8)
                                val unfavourite = if (entry.favourites) favouriteHeartAction(item, page.account, itemHearts) else null
                                // A complete download is marked at the cover's top-left, the heart's side stays the right (5c-1)
                                val downloaded = item.downloadOrigin()?.let { (type, ref) -> itemDownloaded(page.account, type, ref) } == true
                                MediaCard(
                                    title = visual.title, subtitle = visual.subtitle, cover = visual.cover,
                                    placeholder = visual.placeholder, width = cards.cardWidth, circle = visual.circle,
                                    dimmed = visual.dimmed, onClick = visual.open, onLongClick = visual.hold,
                                    overlay = itemCardOverlay(downloaded, unfavourite, cards.cardWidth, visual.circle)
                                )
                            }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            row.forEach { item ->
                                Box(Modifier.weight(1f)) {
                                    val visual = browseVisual(item, page, actions, holdPlaylist)
                                    // The «Favourites» group's rows carry the heart before the chevron (5b step 8)
                                    val unfavourite = if (entry.favourites) favouriteHeartAction(item, page.account, itemHearts) else null
                                    // The badge of a complete download stands left of the heart; an «All» row has it alone (5c-1)
                                    val downloaded = item.downloadOrigin()?.let { (type, ref) -> itemDownloaded(page.account, type, ref) } == true
                                    MediaRow(
                                        title = visual.title, subtitle = visual.subtitle, cover = visual.cover,
                                        placeholder = visual.placeholder, circle = visual.circle, dimmed = visual.dimmed,
                                        chevron = true, onClick = visual.open, onLongClick = visual.hold,
                                        trailing = itemRowTrailing(downloaded, unfavourite)
                                    )
                                }
                            }
                            if (row.size < rowColumns) {
                                repeat(rowColumns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                if (state.browse?.loadingMore == true) item(key = "more") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) { HiFiActivityIndicator() }
                }
                }
            }
        }
    }
}

/**
 * One line of a browse list: a group header, or a row of cells (one item in a phone's List, [perRow] in columns and Grid). [gap] is the
 * space above it: a header's, or a Grid row's (12 dp above the page's first row, 24 between rows; under a header the board's 4 dp).
 */
private sealed interface BrowseEntry {
    val key: String
    val type: String
    val gap: Dp

    /** [group] is the group's name in the fold state ([GROUP_FAVOURITES] / [GROUP_ALL]); [folded] its rows are not listed (5c-1). */
    class Header(override val key: String, val text: String, override val gap: Dp, val group: String, val folded: Boolean) : BrowseEntry {
        override val type get() = "group_header"
    }

    /** [favourites]: the cells are in the «Favourites» group, so each shows its heart (5b step 8). */
    class Cells(val items: List<BrowseItem>, override val gap: Dp, val favourites: Boolean = false) : BrowseEntry {
        override val key get() = items.joinToString("|") { it.key }
        override val type get() = "row"
    }
}

/**
 * [items] as lines: without [groups] the plain list (every row in the same way as before the groups), with them «Favourites · N»,
 * the first [BrowseGroups.favourites] items, then «All · N», the rest — each group chunked on its own, so a header always stands
 * alone on a line and spans every column of List and every card of Grid. Pure.
 */
private fun browseEntries(
    items: List<BrowseItem>,
    groups: BrowseGroups?,
    perRow: Int,
    grid: Boolean,
    favouritesText: String,
    allText: String,
    foldedFavourites: Boolean = false,
    foldedAll: Boolean = false
): List<BrowseEntry> {
    if (groups == null) {
        return items.chunked(perRow).mapIndexed { i, row -> BrowseEntry.Cells(row, if (grid) (if (i == 0) 12.dp else 24.dp) else 0.dp) }
    }
    fun group(cells: List<BrowseItem>, hearted: Boolean) = cells.chunked(perRow).mapIndexed { i, row ->
        BrowseEntry.Cells(row, if (grid) (if (i == 0) 4.dp else 24.dp) else 0.dp, hearted)
    }
    val favourites = items.take(groups.favourites)
    val all = items.drop(groups.favourites)
    return buildList {
        add(BrowseEntry.Header("group:favourites", favouritesText, 0.dp, GROUP_FAVOURITES, foldedFavourites))
        if (!foldedFavourites) addAll(group(favourites, hearted = true))
        if (all.isNotEmpty()) {
            add(BrowseEntry.Header("group:all", allText, if (grid) 12.dp else 4.dp, GROUP_ALL, foldedAll))
            if (!foldedAll) addAll(group(all, hearted = false))
        }
    }
}

/** The group names in a fold key (`SettingsRepository.groupFoldKey`): «Favourites · N» and the second group («All · N» / «My playlists · N»). */
internal const val GROUP_FAVOURITES = "favourites"
internal const val GROUP_ALL = "all"

/**
 * «Favourites · 2» / «All · 484»: the built section header (the folder level's «Tracks · 2»), not sticky, one line of the page. Since 5c-1 it
 * is a button (canvas `p5c-badges`): the chevron at the right end says what a tap does, ▾ when the group is open and ▸ when it is folded; the
 * count stays in the header either way.
 */
@Composable
private fun BrowseGroupHeader(text: String, gap: Dp, folded: Boolean, onToggle: () -> Unit) {
    val label = stringResource(if (folded) R.string.browse_group_expand else R.string.browse_group_collapse)
    HiFiSectionHeader(
        text,
        Modifier.padding(top = gap).height(40.dp).semantics { heading() }.hifiPress(onToggle, onClickLabel = label)
    ) {
        Icon(
            if (folded) Icons.Rounded.ChevronRight else Icons.Rounded.ExpandMore,
            contentDescription = null, tint = HiFi.TextSecondary, modifier = Modifier.size(24.dp)
        )
    }
}

/** What an item of a browse list is as a download origin ([Downloads] type and ref); null for a genre, which cannot be downloaded. */
private fun BrowseItem.downloadOrigin(): Pair<String, org.tegro.yamp.domain.queue.MediaRef>? = when (this) {
    is BrowseItem.OfAlbum -> org.tegro.yamp.data.cache.Downloads.ALBUM to album.ref
    is BrowseItem.OfArtist -> org.tegro.yamp.data.cache.Downloads.ARTIST to artist.ref
    is BrowseItem.OfPlaylist -> org.tegro.yamp.data.cache.Downloads.PLAYLIST to playlist.ref
    is BrowseItem.OfGenre -> null
}

/** An empty Liked / Favourites list says so; an empty Downloaded one says what fills it. */
@androidx.annotation.StringRes
private fun emptyTracksText(page: CatalogPage.Browse): Int =
    if (page.kind.isDownloaded) emptyDownloadedText(page) else R.string.jellyfin_list_empty

/**
 * The Liked / Favourites header's download button: starts the account's own download; while that runs or waits it shows
 * the activity mark and opens its progress.
 */
@Composable
private fun DownloadLikesButton(download: PageDownload, onDownload: () -> Unit, onShowProgress: () -> Unit) {
    val running = download.state != org.tegro.yamp.data.download.DownloadQueueState.IDLE
    GlassCircleButton(
        onClick = if (running) onShowProgress else onDownload,
        contentDescription = stringResource(if (running) R.string.download_progress_modal_zagruzka_kollektsii else R.string.library_download_likes)
    ) {
        if (running) HiFiActivityIndicator(size = 18.dp)
        else Icon(Icons.Rounded.Download, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}

/** What a browse row or card shows for an item, and what a tap and a hold do. */
private class BrowseVisual(
    val title: String,
    val subtitle: String?,
    val cover: String?,
    val placeholder: ImageVector,
    val circle: Boolean,
    val dimmed: Boolean,
    val open: () -> Unit,
    val hold: (() -> Unit)?
)

@Composable
private fun browseVisual(
    item: BrowseItem,
    page: CatalogPage.Browse,
    actions: CatalogActions,
    holdPlaylist: (org.tegro.yamp.domain.media.Playlist) -> (() -> Unit)?
): BrowseVisual {
    val account = page.account
    val notConnected = stringResource(R.string.local_not_connected_short)
    val hold = mediaHold(item, account)
    return when (item) {
        is BrowseItem.OfAlbum -> BrowseVisual(
            title = item.album.title,
            subtitle = item.album.artists.joinToString { it.name }.ifEmpty { item.album.year?.toString().orEmpty() }
                .ifEmpty { null }?.let { if (item.album.available) it else "$it · $notConnected" },
            cover = item.album.cover?.key,
            placeholder = Icons.Rounded.Album,
            circle = false,
            dimmed = !item.album.available,
            open = { actions.onOpen(CatalogPage.Album(item.album.ref.id, item.album.title, account)) },
            hold = hold
        )
        is BrowseItem.OfArtist -> BrowseVisual(
            title = item.artist.name, subtitle = null, cover = item.artist.cover?.key, placeholder = Icons.Rounded.Person,
            circle = true, dimmed = false,
            open = { actions.onOpen(CatalogPage.Artist(item.artist.ref.id, item.artist.name, account)) }, hold = hold
        )
        is BrowseItem.OfPlaylist -> BrowseVisual(
            title = item.playlist.title,
            subtitle = russianQuantityString(item.playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
            cover = item.playlist.cover?.key, placeholder = Icons.AutoMirrored.Rounded.PlaylistPlay, circle = false, dimmed = false,
            open = { actions.onOpen(CatalogPage.Playlist(item.playlist.ref.id, item.playlist.title, account)) }, hold = holdPlaylist(item.playlist)
        )
        is BrowseItem.OfGenre -> BrowseVisual(
            title = item.genre.name, subtitle = null, cover = item.genre.cover?.key, placeholder = Icons.Rounded.LibraryMusic,
            circle = false, dimmed = false,
            open = { actions.onOpen(CatalogPage.Browse(BrowseKind.GENRE_ALBUMS, item.genre.name, account, item.genre.ref.id)) }, hold = null
        )
    }
}

/** A long press on an album or an artist: its actions (canvas am-search-album-jf); null for genres (a playlist's is [rememberPlaylistHold]). */
@Composable
private fun mediaHold(item: BrowseItem, account: org.tegro.yamp.domain.account.AccountId): (() -> Unit)? {
    val menu = org.tegro.yamp.presentation.media.LocalMediaMenu.current ?: return null
    val target = when (item) {
        is BrowseItem.OfAlbum -> org.tegro.yamp.presentation.media.MediaTarget.of(item.album, stringResource(R.string.media_album_word), account)
        is BrowseItem.OfArtist -> org.tegro.yamp.presentation.media.MediaTarget.of(item.artist, stringResource(R.string.media_artist_word), account)
        else -> return null
    }
    return { menu.open(target) }
}

/** "Home Media isn't reachable…" over a Jellyfin page shown from the last visit; Retry asks at once. */
@Composable
internal fun OfflineBanner(serverName: String?, onRetry: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 0.dp, vertical = 8.dp)
            .clip(shape)
            .background(HiFi.Danger.copy(alpha = 0.10f))
            .border(1.dp, HiFi.Danger.copy(alpha = 0.35f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = HiFi.Danger, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.jellyfin_page_offline, serverName ?: "Jellyfin"),
            color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.state_retry), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.hifiPress(onRetry).padding(6.dp)
        )
    }
}

