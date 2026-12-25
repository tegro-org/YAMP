package org.tegro.yamp.presentation.folders

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.UsbOff
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.folders.PinnedFolder
import org.tegro.yamp.presentation.media.itemCardOverlay
import org.tegro.yamp.presentation.media.itemDownloaded
import org.tegro.yamp.presentation.media.itemRowTrailing
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Folder
import org.tegro.yamp.domain.media.FolderLevel
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.account.AccountMark
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.catalog.FolderPage
import org.tegro.yamp.presentation.catalog.OfflineBanner
import org.tegro.yamp.presentation.common.LibraryPageHeader
import org.tegro.yamp.presentation.common.MediaRow
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.GlassPillButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiEmptyState
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiSectionHeader
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.MetalPillButton
import org.tegro.yamp.presentation.hifi.hifiGlass
import org.tegro.yamp.presentation.hifi.hifiMachined
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.presentation.main.components.TrackItem
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.sources.VolumeArt
import org.tegro.yamp.utils.russianQuantityString

/** The Folders root of [account] (Library → the account → Folders). */
fun rootFolderPage(account: AccountId, title: String) = FolderPage(null, title, account)

/**
 * What one level shows (canvas `pf-root`, `pf-level`): the folders and tracks that match [filter] (case-insensitive,
 * this level only), pinned folders first. On the root every pin of the account is in "Pinned" — deeper ones too, the
 * root is the way in; on a level only its own pinned subfolders move up. Pure; unit-tested.
 */
data class FolderLevelView(val pinned: List<Folder>, val others: List<Folder>, val tracks: List<Track>) {
    val isEmpty: Boolean get() = pinned.isEmpty() && others.isEmpty() && tracks.isEmpty()

    companion object {
        fun of(level: FolderLevel, pins: List<PinnedFolder>, root: Boolean, filter: String, ofPin: (PinnedFolder) -> Folder): FolderLevelView {
            val text = filter.trim()
            fun hit(name: String) = text.isEmpty() || name.contains(text, ignoreCase = true)
            val pinIds = pins.map { it.id }.toSet()
            val pinned = if (root) {
                pins.map { pin -> level.folders.firstOrNull { it.ref.id == pin.id } ?: ofPin(pin) }
            } else {
                level.folders.filter { it.ref.id in pinIds }
            }
            return FolderLevelView(
                pinned = pinned.filter { hit(it.title) },
                others = level.folders.filter { it.ref.id !in pinIds && hit(it.title) },
                tracks = level.tracks.filter { hit(it.title) }
            )
        }
    }
}

/** "8 folders" / "97 tracks" lines of a folder (the service gives items inside and tracks under it). */
@Composable
internal fun folderSubtitle(folder: Folder): String = listOfNotNull(
    folder.trackCount?.let { russianQuantityString(it, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many) }
).joinToString(" · ")

/** What the folder page needs beyond the catalog's actions. */
class FolderActions(
    val onPlay: (account: AccountId, folderId: String, name: String, shuffle: Boolean) -> Unit,
    val onOpen: (FolderPage) -> Unit,
    val onJump: (FolderPage) -> Unit,
    val onPlayTracks: (account: AccountId, tracks: List<Track>, trackId: String?) -> Unit
)

/**
 * A level of an account's folder tree (Phase 4b, canvas `pf-*`): breadcrumbs, the level's head with Play / Shuffle
 * (the root: title, account and the filter), pinned folders on top, then the rest, then the loose tracks. A row's tap
 * opens it, its play button plays the whole folder, a hold opens the folder menu. Landscape: `pf-land`.
 */
@Composable
fun FolderPageScreen(
    state: CatalogPageState,
    pins: List<PinnedFolder>,
    accountTag: AccountTag?,
    contentBottom: Dp,
    actions: CatalogActions,
    folderActions: FolderActions,
    currentTrackId: String? = null,
    isPlaying: Boolean = false,
    landscape: Boolean = false,
    /** S4: the Music library's List / Grid look. */
    viewMode: org.tegro.yamp.domain.model.ViewMode = org.tegro.yamp.domain.model.ViewMode.LIST,
    /** The liked ids of the page's account, for the hearts of the level's tracks (5b). */
    likedTrackIds: Set<String> = emptySet()
) {
    val page = state.page as FolderPage
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    var filter by rememberSaveable(page) { mutableStateOf("") }
    val root = page.folderId == null
    val level = state.folder
    val view = remember(level, pins, filter, root) {
        level?.let { l -> FolderLevelView.of(l, pins, root, filter) { Folder(it.ref(page), it.title, it.cover?.let(::KeyCover)) } }
    }
    val menu = LocalMediaMenu.current
    val folderWord = stringResource(R.string.folder_word)
    val pinIds = remember(pins) { pins.map { it.id }.toSet() }
    val tracksWord: @Composable (Folder) -> String = { f -> listOf(folderWord, folderSubtitle(f)).filter(String::isNotEmpty).joinToString(" · ") }
    val holdTargets = view?.let { v -> (v.pinned + v.others).associateWith { f -> MediaTarget.of(f, tracksWord(f), page.account, f.ref.id in pinIds) } }.orEmpty()
    val hold: (Folder) -> (() -> Unit)? = { f -> menu?.let { m -> holdTargets[f]?.let { t -> { m.open(t) } } } }
    val headTarget = page.folderId?.let { id ->
        MediaTarget(page.refOf(id), page.title, folderWord, page.cover, isArtist = false, account = page.account, pinned = id in pinIds)
    }
    // S4: rows in as many columns as the page's own width takes; the folders as cards in Grid. A card layout is
    // made from the width the list really has — in landscape a level's list is not the window.
    val pageWidthDp = org.tegro.yamp.utils.currentWindowSizeDp().widthDp
    val listColumns = org.tegro.yamp.presentation.common.ListColumns.of((pageWidthDp - 32).dp)
    val cardFactory: (Int) -> FolderCardLayout = { widthDp ->
        val layout = org.tegro.yamp.presentation.common.adaptiveGridLayout(
            ((widthDp - 32).coerceAtLeast(120)).dp, gap = 12.dp
        )
        FolderCardLayout(layout.columns) { f, _ ->
            org.tegro.yamp.presentation.common.MediaCard(
                title = f.title,
                subtitle = folderSubtitle(f).ifEmpty { null },
                cover = null,
                placeholder = Icons.Rounded.Folder,
                width = layout.cardWidth,
                art = { FolderArt(f.title, f.cover?.key, layout.cardWidth, radius = 16.dp) },
                // A folder downloaded whole carries the badge at its plate's top-left corner (5c-1)
                overlay = itemCardOverlay(itemDownloaded(page.account, Downloads.FOLDER, f.ref), null, layout.cardWidth, round = false),
                onClick = { folderActions.onOpen(page.child(f.ref.id, f.title, f.cover?.key)) },
                onLongClick = hold(f)
            )
        }
    }
    val cards = if (viewMode == org.tegro.yamp.domain.model.ViewMode.GRID) cardFactory(pageWidthDp) else null
    val cardColumns = cards?.columns ?: 0
    val card = cards?.card
    val playFolderCd = stringResource(R.string.folders_play_cd)
    // The shared row (5a-3): the folder plate as its art, the pin / "not connected" line as its subtitle, the play action
    val row: @Composable (Folder, Boolean, Boolean) -> Unit = { f, pinned, last ->
        val absent = !f.available
        val volumeId = localVolumeRoot(f)
        MediaRow(
            title = f.title, subtitle = null, cover = null, placeholder = Icons.Rounded.Folder,
            dimmed = absent, chevron = false, last = last, divider = true, match = filter,
            // A local volume at the root has its plate (canvas `LoVolRow`); a folder of an absent volume is dimmed (D96)
            art = { if (volumeId != null) VolumeArt(volumeId, f.title, 48.dp) else FolderArt(f.title, f.cover?.key, 48.dp) },
            subtitleContent = { FolderSubtitle(f, pinned, absent) },
            // A folder downloaded whole shows the badge before its play button (5c-1)
            trailing = itemRowTrailing(itemDownloaded(page.account, Downloads.FOLDER, f.ref), null),
            onPlay = { if (!absent) folderActions.onPlay(page.account, f.ref.id, f.title, false) }, playLabel = playFolderCd,
            onClick = { folderActions.onOpen(page.child(f.ref.id, f.title, f.cover?.key)) },
            onLongClick = hold(f)
        )
    }

    if (landscape) {
        FolderPageLandscape(
            page, state, view, accountTag, filter, { filter = it }, contentBottom, actions, folderActions, row, currentTrackId, isPlaying,
            more = headTarget?.takeIf { menu != null }?.let { t -> { menu?.open(t) } },
            listColumns = listColumns, cardFactory = cardFactory, viewMode = viewMode, likedTrackIds = likedTrackIds
        )
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = contentBottom),
        modifier = Modifier.fillMaxSize().predictiveBack(back).navigationBarsPadding()
    ) {
        item(key = "top") {
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 8.dp)) {
                // The root's filter sits in the header's slot (under the account line); a level's under its head
                FolderHeader(
                    page, level, accountTag, filter, { filter = it }, actions, folderActions, inline = false,
                    more = headTarget?.takeIf { menu != null }?.let { t -> { menu?.open(t) } }
                )
                if (!root) {
                    Spacer(Modifier.height(14.dp))
                    LevelHead(page.title, page.cover, level, absentVolume(page), onPlay = { folderActions.onPlay(page.account, page.folderId.orEmpty(), page.title, it) })
                    Spacer(Modifier.height(12.dp))
                    FilterField(filter, { filter = it }, stringResource(R.string.folders_filter_here))
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        if (state.offline) item(key = "offline") { OfflineBanner(state.serverName, actions.onRetry) }
        levelItems(
            state, view, root, filter, row, folderActions, currentTrackId, isPlaying, actions.onRetry,
            columns = listColumns, cardColumns = cardColumns, card = card, trackColumns = listColumns,
            likedTrackIds = likedTrackIds, onToggleLike = { actions.onToggleLike(it, page.account) }
        )
    }
}

/** A grid of folder cards for a given width: how many columns fit, and the card itself. */
private class FolderCardLayout(val columns: Int, val card: @Composable (org.tegro.yamp.domain.media.Folder, Boolean) -> Unit)

/** The folder of a pin that is not on this level (a deeper pin on the root): enough to show and open it. */
private fun PinnedFolder.ref(page: FolderPage) = page.refOf(id)

/** The lists of a level, shared by portrait and landscape. */
private fun LazyListScope.levelItems(
    state: CatalogPageState,
    view: FolderLevelView?,
    root: Boolean,
    filter: String,
    row: @Composable (Folder, Boolean, Boolean) -> Unit,
    folderActions: FolderActions,
    currentTrackId: String?,
    isPlaying: Boolean,
    onRetry: () -> Unit,
    /** S4: rows flow in as many columns as the space takes (portrait: one). */
    columns: Int = 1,
    /** S4: the folders as cards, this many per row (0 = rows). */
    cardColumns: Int = 0,
    card: (@Composable (org.tegro.yamp.domain.media.Folder, Boolean) -> Unit)? = null,
    /** 5a-2: the loose tracks follow the list rule whatever the folders look like (cards in Grid), so they have their own count. */
    trackColumns: Int = 1,
    /** The page's account's liked ids and its heart (5b): the loose tracks have hearts when its provider can favourite tracks. */
    likedTrackIds: Set<String> = emptySet(),
    onToggleLike: (Track) -> Unit = {}
) {
    val grid = cardColumns > 0 && card != null
    // One counter for the whole level, so the pinned block and the rest keep the same rhythm
    var gridRows = 0
    // Folders in rows of [columns] (list mode) or of [cardColumns] cards
    fun LazyListScope.folders(list: List<Folder>, pinnedFirst: Boolean, firstLast: Boolean) {
        val n = if (grid) cardColumns else columns
        val rows = list.chunked(n)
        itemsIndexed(rows, key = { _, r -> r.joinToString("|") { it.ref.id } }) { rowIndex, r ->
            val index = rowIndex * n
            // Grid cards: 12 dp under the caption before the very first row, 24 dp between every pair after it
            val top = if (!grid) 0.dp else if (gridRows++ == 0) 12.dp else 24.dp
            Row(Modifier.fillMaxWidth().padding(top = top), horizontalArrangement = Arrangement.spacedBy(if (grid) 12.dp else 20.dp)) {
                r.forEach { f ->
                    val last = index + r.indexOf(f) == list.size - 1 && firstLast
                    if (grid) card?.invoke(f, last) else Box(Modifier.weight(1f)) { row(f, pinnedFirst, last) }
                }
            }
        }
    }
    when {
        state.isLoading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(top = 12.dp), count = 6, coverSize = 48.dp) }
        state.failed && view == null -> item(key = "failed") { HiFiErrorState(onRetry = onRetry, message = stringResource(R.string.catalog_load_failed)) }
        view == null -> Unit
        view.isEmpty -> item(key = "empty") {
            HiFiEmptyState(
                icon = Icons.Rounded.Search,
                title = stringResource(if (filter.isBlank()) R.string.folders_empty else R.string.folders_no_match)
            )
        }
        else -> {
            if (root) {
                if (view.pinned.isNotEmpty()) {
                    item(key = "pinned_title") {
                        HiFiSectionHeader(
                            if (filter.isBlank()) stringResource(R.string.folders_pinned) else stringResource(R.string.folders_pinned_n, view.pinned.size),
                            Modifier.padding(top = 4.dp)
                        )
                    }
                    folders(view.pinned, pinnedFirst = true, firstLast = true)
                }
                // "This device" with several volumes: the root is its storage (canvas `lo-fd-root`)
                val volumes = view.others.isNotEmpty() && view.others.all { localVolumeRoot(it) != null }
                item(key = "all_title") {
                    HiFiSectionHeader(
                        if (volumes && filter.isBlank()) stringResource(R.string.local_storage) + " · " + view.others.size
                        else if (filter.isBlank()) stringResource(R.string.folders_all_n, view.pinned.size + view.others.size)
                        else stringResource(R.string.folders_others_n, view.others.size),
                        Modifier.padding(top = 14.dp)
                    )
                }
            } else {
                folders(view.pinned, pinnedFirst = true, firstLast = view.others.isEmpty())
            }
            folders(view.others, pinnedFirst = false, firstLast = true)
            if (view.tracks.isNotEmpty()) {
                item(key = "tracks_title") {
                    HiFiSectionHeader(stringResource(R.string.folders_tracks_n, view.tracks.size), Modifier.padding(top = 12.dp))
                }
                items(view.tracks.chunked(trackColumns), key = { r -> r.joinToString("|") { "t" + it.ref.value } }) { rowTracks ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        rowTracks.forEach { track ->
                            Box(Modifier.weight(1f)) {
                                TrackItem(
                                    track = track,
                                    account = state.page.account,
                                    isPlaying = isPlaying && track.ref.id == currentTrackId,
                                    isLiked = track.ref.id in likedTrackIds,
                                    onToggleLike = { onToggleLike(track) },
                                    onClick = { folderActions.onPlayTracks(state.page.account, view.tracks, track.ref.id) },
                                    showLike = org.tegro.yamp.presentation.main.components.LocalTrackHearts.current.canHeart(track, state.page.account)
                                )
                            }
                        }
                        if (rowTracks.size < trackColumns) repeat(trackColumns - rowTracks.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            if (root && filter.isNotBlank()) item(key = "note") {
                Text(stringResource(R.string.folders_filter_note), style = HiFiType.Caption, color = HiFi.TextTertiary, modifier = Modifier.padding(top = 14.dp))
            }
        }
    }
}

@Composable
private fun foldersCount(n: Int) = russianQuantityString(n, R.string.folders_count_one, R.string.folders_count_few, R.string.folders_count_many)

/**
 * The folder pages' header (5a-3) is the library's shared one: the root's title with the account mark and the count, a
 * level's breadcrumbs in the title's place, the folder menu ⋮ at the end, and the filter in its slot — under the account
 * line in portrait on the root, on the title's line in landscape. The page pads, the header adds no side padding.
 */
@Composable
private fun FolderHeader(
    page: FolderPage,
    level: FolderLevel?,
    accountTag: AccountTag?,
    filter: String,
    onFilter: (String) -> Unit,
    actions: CatalogActions,
    folderActions: FolderActions,
    inline: Boolean,
    more: (() -> Unit)?
) {
    val root = page.folderId == null
    LibraryPageHeader(
        title = page.title,
        subtitle = if (root) listOfNotNull(accountTag?.name, level?.folders?.size?.let { foldersCount(it) }).joinToString(" · ").ifEmpty { null } else null,
        onBack = actions.onBack,
        backLabel = stringResource(R.string.cd_nazad),
        inline = inline,
        horizontalPadding = 0.dp,
        account = if (root) accountTag?.let { tag -> { AccountMark(tag, 16.dp) } } else null,
        breadcrumbs = if (root) null else { { Crumbs(page, accountTag, big = false, onJump = folderActions.onJump) } },
        trailing = more?.let { open ->
            {
                GlassCircleButton(onClick = open, contentDescription = stringResource(R.string.cd_media_menu)) {
                    Icon(Icons.Default.MoreVert, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
            }
        },
        filter = if (inline || root) {
            {
                FilterField(
                    filter, onFilter, stringResource(if (root) R.string.folders_filter else R.string.folders_filter_here),
                    if (inline) Modifier.width(300.dp) else Modifier
                )
            }
        } else null
    )
}

/**
 * The breadcrumbs (canvas `Crumbs`): every level a chip that jumps to it, the current one lit; a long path keeps the
 * first and the last two, the middle collapsed to "…" (the "…" chip goes one level up).
 */
@Composable
fun Crumbs(page: FolderPage, accountTag: AccountTag?, big: Boolean, onJump: (FolderPage) -> Unit, modifier: Modifier = Modifier) {
    val all = page.path.map { it to false } + (FolderPage.Crumb(page.folderId, page.title) to true)
    val shown = if (all.size > MAX_CRUMBS) listOf(all.first(), null) + all.takeLast(2) else all
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        shown.forEachIndexed { i, entry ->
            if (i > 0) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = HiFi.TextTertiary, modifier = Modifier.size(if (big) 26.dp else 16.dp))
            val last = entry?.second == true
            val label = entry?.first?.title ?: stringResource(R.string.folders_crumbs_more)
            val target = entry?.first?.let { crumb -> if (last) null else page.up(crumb) } ?: if (entry == null) page.up(page.path[page.path.size - 2]) else null
            Row(
                Modifier
                    .then(if (last) Modifier.weight(1f, fill = false) else Modifier)
                    .height(if (big) 60.dp else 34.dp)
                    .then(if (last) Modifier.background(Color.White.copy(alpha = 0.16f), CircleShape).border(1.dp, HiFi.GlassBorder, CircleShape) else Modifier.hifiGlass(CircleShape))
                    .hifiPress({ target?.let(onJump) })
                    .padding(horizontal = if (big) 22.dp else 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (i == 0 && accountTag != null) {
                    AccountMark(accountTag, if (big) 28.dp else 16.dp)
                    Spacer(Modifier.width(if (big) 10.dp else 6.dp))
                }
                Text(
                    label, color = if (last) Color.White else HiFi.TextSecondary, fontSize = if (big) 20.sp else 13.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = if (last) Modifier else Modifier.widthIn(max = if (big) 560.dp else 200.dp)
                )
            }
        }
    }
}

/** A cover known only by its cache key (a pinned folder's). */
internal data class KeyCover(override val key: String) : org.tegro.yamp.domain.media.Cover {
    override fun url(sizePx: Int): String = key.replace("{px}", sizePx.toString())
}

private const val MAX_CRUMBS = 4

/** The name of the absent volume a local folder page is on (D96); null for anything that can play. */
@Composable
internal fun absentVolume(page: FolderPage): String? {
    val id = page.folderId ?: return null
    val path = org.tegro.yamp.provider.local.LocalRefs.path(page.refOf(id)) ?: return null
    return org.tegro.yamp.presentation.sources.LocalAbsentVolumes.current[path.volumeId]
}

/**
 * A level's head: art (or the placeholder), name, counts; Play / Shuffle. A local folder on a volume that is not
 * connected (canvas `lo-fd-absent`): dimmed, Play / Shuffle off, and a banner says why.
 */
@Composable
private fun LevelHead(name: String, cover: String?, level: FolderLevel?, absent: String?, onPlay: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.alpha(if (absent != null) 0.6f else 1f)) {
        FolderArt(name, cover, 96.dp, radius = 16.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = Color.White, fontSize = 22.sp, lineHeight = 27.sp, fontWeight = FontWeight.ExtraBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            val album = level?.album
            // The album's name under the folder's, unless the folder is already named after it
            val albumShown = album != null && !sameFolderName(album.title, name)
            if (album != null && albumShown) {
                Text(
                    album.title,
                    style = HiFiType.Caption,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            level?.let { l ->
                val parts = listOfNotNull(
                    l.album?.year?.toString(),
                    l.folders.size.takeIf { it > 0 }?.let { foldersCount(it) },
                    l.tracks.size.takeIf { it > 0 }?.let { russianQuantityString(it, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many) }
                )
                if (parts.isNotEmpty()) Text(parts.joinToString(" · "), style = HiFiType.Caption, modifier = Modifier.padding(top = if (albumShown) 2.dp else 6.dp))
            }
        }
    }
    Spacer(Modifier.height(14.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.alpha(if (absent != null) 0.35f else 1f)) {
        MetalPillButton(stringResource(R.string.cd_slushat), { onPlay(false) }, Modifier.weight(1f), icon = Icons.Rounded.PlayArrow, height = 48.dp, enabled = absent == null)
        GlassPillButton(stringResource(R.string.media_shuffle), { onPlay(true) }, Modifier.weight(1f), icon = Icons.Rounded.Shuffle, height = 48.dp, enabled = absent == null)
    }
    if (absent != null) AbsentVolumeBanner(absent, Modifier.padding(top = 14.dp))
}

/** Whether the folder already carries the album's name, read as the user reads it. */
private fun sameFolderName(album: String, folder: String): Boolean =
    album.trim().replace(SPACES, " ").equals(folder.trim().replace(SPACES, " "), ignoreCase = true)

private val SPACES = Regex("""\s+""")

/** "USB “KINGSTON” is not connected" · "Its tracks play again once it is connected." (canvas `LoBanner`). */
@Composable
internal fun AbsentVolumeBanner(volume: String, modifier: Modifier = Modifier, big: Boolean = false) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier.fillMaxWidth().clip(shape).background(Color(0x1AFFB547)).border(1.dp, Color(0x73FFB547), shape)
            .padding(horizontal = if (big) 18.dp else 14.dp, vertical = if (big) 14.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.UsbOff, contentDescription = null, tint = HiFi.Warning, modifier = Modifier.size(if (big) 30.dp else 24.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.local_volume_not_connected, volume), color = Color.White, fontSize = if (big) 21.sp else 15.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.local_plays_again), color = HiFi.TextSecondary, fontSize = if (big) 17.sp else 13.sp)
        }
    }
}

/** The filter on every level (canvas `Field`): a machined well with the search glyph and a clear button. */
@Composable
internal fun FilterField(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().height(48.dp).hifiMachined(24.dp).padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = Color.White.copy(alpha = 0.72f), modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Text(placeholder, color = Color.White.copy(alpha = 0.55f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
                cursorBrush = SolidColor(HiFi.Accent),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (value.isNotEmpty()) {
            Box(Modifier.size(36.dp).hifiPress({ onChange("") }), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_ochistit), tint = Color.White.copy(alpha = 0.72f), modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** A folder's subtitle line (canvas `FolderRow`): the pin mark, then the counts — or "not connected" for an absent volume. */
@Composable
private fun FolderSubtitle(folder: Folder, pinned: Boolean, absent: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (pinned) {
            Icon(Icons.Rounded.PushPin, contentDescription = null, tint = HiFi.TextSecondary, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
        }
        if (absent) {
            Icon(Icons.Rounded.UsbOff, contentDescription = null, tint = HiFi.Warning, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.local_not_connected), style = HiFiType.Caption, color = HiFi.Warning, maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else {
            Text(folderSubtitle(folder), style = HiFiType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The volume of a local volume-root folder (the Folders root with several sources); null for any other folder. */
internal fun localVolumeRoot(folder: Folder): String? {
    if (folder.ref.provider != org.tegro.yamp.provider.local.LocalRefs.PROVIDER) return null
    return org.tegro.yamp.provider.local.LocalRefs.path(folder.ref)?.takeIf { it.relPath.isEmpty() }?.volumeId
}

/**
 * Phone landscape (canvas `pf-land`): the title row carries the account and the filter; on the root the pinned folders
 * keep a column of their own on the left and the rest flow in two columns; on a level the head with Play / Shuffle is
 * the left column and the level the right.
 */
@Suppress("LongParameterList")
@Composable
private fun FolderPageLandscape(
    page: FolderPage,
    state: CatalogPageState,
    view: FolderLevelView?,
    accountTag: AccountTag?,
    filter: String,
    onFilter: (String) -> Unit,
    contentBottom: Dp,
    actions: CatalogActions,
    folderActions: FolderActions,
    row: @Composable (Folder, Boolean, Boolean) -> Unit,
    currentTrackId: String?,
    isPlaying: Boolean,
    /** The level's folder menu (canvas `pf-land-level`, 2026-11-22): the phone's ⋮ at the end of the top row; null at the root. */
    more: (() -> Unit)? = null,
    /** S4: the list's columns; the folders as cards when the view mode is Grid. */
    listColumns: Int = 1,
    cardFactory: ((widthDp: Int) -> FolderCardLayout)? = null,
    viewMode: org.tegro.yamp.domain.model.ViewMode = org.tegro.yamp.domain.model.ViewMode.LIST,
    likedTrackIds: Set<String> = emptySet()
) {
    // The level's list asks with the width left of its 320 dp head and the divider with its two gaps (S4): at 1280 dp that is one column, not two
    val paneWidth = org.tegro.yamp.utils.currentWindowSizeDp().widthDp
    // The cards are laid out for the space each list really has: a level loses its head column, the root its pins
    val levelCards = if (viewMode == org.tegro.yamp.domain.model.ViewMode.GRID) cardFactory?.invoke(paneWidth - 48 - 320 - 49) else null
    val rootCards = if (viewMode == org.tegro.yamp.domain.model.ViewMode.GRID) {
        cardFactory?.invoke(paneWidth - 48 - (if (view?.pinned?.isNotEmpty() == true) 305 else 0))
    } else null
    // The root is a plain section page: up to three columns, or the beside-a-panel rule for the width left of the pins
    // (280 dp + the divider and its two gaps, canvas p5-col-rules; 5a-2). A level asks with the width left of its head.
    val rootColumns = if (rootCards != null) rootCards.columns else if (view?.pinned.isNullOrEmpty()) listColumns
        else org.tegro.yamp.presentation.common.ListColumns.of((paneWidth - 48 - 280 - 49).dp, besidePanel = true)
    val levelRowColumns = org.tegro.yamp.presentation.common.ListColumns.of((paneWidth - 48 - 320 - 49).dp, besidePanel = true)
    val levelColumns = levelCards?.columns ?: levelRowColumns
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val root = page.folderId == null
    Column(Modifier.fillMaxSize().predictiveBack(back).statusBarsPadding().padding(start = 24.dp, end = 24.dp, top = 14.dp)) {
        FolderHeader(page, state.folder, accountTag, filter, onFilter, actions, folderActions, inline = true, more = more)
        if (state.offline) OfflineBanner(state.serverName, actions.onRetry)
        Row(Modifier.fillMaxSize().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            val listPadding = PaddingValues(bottom = contentBottom)
            if (root) {
                if (view != null && view.pinned.isNotEmpty()) {
                    LazyColumn(Modifier.width(280.dp).fillMaxHeight(), contentPadding = listPadding) {
                        item(key = "pinned_title") { HiFiSectionHeader(stringResource(R.string.folders_pinned)) }
                        items(view.pinned, key = { "p" + it.ref.id }) { f -> row(f, true, f == view.pinned.last()) }
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(HiFi.Hairline))
                }
                LazyColumn(Modifier.weight(1f).fillMaxHeight(), contentPadding = listPadding) {
                    if (view == null || state.isLoading || view.isEmpty) {
                        levelItems(
                            state, view, root = false, filter, row, folderActions, currentTrackId, isPlaying, actions.onRetry,
                            likedTrackIds = likedTrackIds, onToggleLike = { actions.onToggleLike(it, page.account) }
                        )
                    } else {
                        item(key = "all_title") {
                            HiFiSectionHeader(stringResource(R.string.folders_all_n, view.pinned.size + view.others.size))
                        }
                        val rootCols = rootCards?.columns ?: rootColumns
                        val groups = view.others.chunked(rootCols)
                        itemsIndexed(groups, key = { _, g -> g.joinToString("|") { it.ref.id } }) { rowIndex, group ->
                            Row(
                                Modifier.padding(top = if (rootCards != null) (if (rowIndex == 0) 12.dp else 24.dp) else 0.dp),
                                horizontalArrangement = Arrangement.spacedBy(if (rootCards != null) 12.dp else 20.dp)
                            ) {
                                group.forEach { f ->
                                    Box(Modifier.weight(1f)) {
                                        Column { if (rootCards != null) rootCards.card(f, false) else row(f, false, group == groups.last()) }
                                    }
                                }
                                if (group.size < rootCols) repeat(rootCols - group.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            } else {
                Column(Modifier.width(320.dp)) {
                    LevelHead(page.title, page.cover, state.folder, absentVolume(page), onPlay = { folderActions.onPlay(page.account, page.folderId.orEmpty(), page.title, it) })
                }
                // The hairline between the head column and the list (canvas `p5-col-folder-land`)
                Box(Modifier.width(1.dp).fillMaxHeight().background(HiFi.Hairline))
                LazyColumn(Modifier.weight(1f).fillMaxHeight(), contentPadding = listPadding) {
                    levelItems(
                        state, view, root = false, filter, row, folderActions, currentTrackId, isPlaying, actions.onRetry,
                        columns = levelColumns, cardColumns = levelCards?.columns ?: 0, card = levelCards?.card,
                        trackColumns = levelRowColumns,
                        likedTrackIds = likedTrackIds, onToggleLike = { actions.onToggleLike(it, page.account) }
                    )
                }
            }
        }
    }
}
