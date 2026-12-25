package org.tegro.yamp.presentation.main

import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.common.autoScrollTitle
import org.tegro.yamp.presentation.hifi.HiFiWideHeader
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import org.tegro.yamp.utils.cover
import org.tegro.yamp.utils.CoverSize
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import org.tegro.yamp.presentation.hifi.appearOnce
import org.tegro.yamp.presentation.hifi.rememberAppearance
import org.tegro.yamp.presentation.hifi.HiFiEmptyState
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.hifi.hifiGlass
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.presentation.hifi.HiFi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.tegro.yamp.presentation.hifi.GlassPillButton
import org.tegro.yamp.presentation.hifi.MetalPillButton
import org.tegro.yamp.R
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.main.components.DeletePlaylistDialog
import org.tegro.yamp.presentation.main.components.LocalTrackMenuPlaylist
import org.tegro.yamp.presentation.main.components.PlaylistNameDialog
import org.tegro.yamp.presentation.main.components.TrackItem
import org.tegro.yamp.utils.russianQuantityString

@Composable
internal fun PlaylistCover(playlist: Playlist, modifier: Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Brush.linearGradient(listOf(HiFi.SteelLight, HiFi.SteelDark))),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.35f),
            modifier = Modifier.size(36.dp)
        )
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).cover(playlist.coverUri, CoverSize.Medium, org.tegro.yamp.presentation.common.LocalCoverOwner.current).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** Opened playlist: cover, play/shuffle and the track list. Back closes it. */
@Composable
fun PlaylistScreen(
    opened: OpenedPlaylist,
    /** Whose playlist it is: its rows' menus and the header's "Add to queue…" act there. */
    account: org.tegro.yamp.domain.account.AccountId,
    /** Whether the active queue can take these tracks (D84): "Add to end" is hidden when it cannot. */
    fitsActiveQueue: (List<org.tegro.yamp.domain.media.Track>, org.tegro.yamp.domain.account.AccountId) -> Boolean,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    downloadedTrackIds: Set<String>,
    contentBottom: androidx.compose.ui.unit.Dp,
    onBack: () -> Unit,
    onPlay: (shuffle: Boolean) -> Unit,
    onTrackClick: (String) -> Unit,
    onToggleLike: (org.tegro.yamp.domain.media.Track) -> Unit,
    onRetry: () -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onReorder: (shownOrder: List<String>, newOrder: List<String>) -> Unit = { _, _ -> },
    onSetPublic: (Boolean) -> Unit = {},
    onAddToEnd: (List<org.tegro.yamp.domain.media.Track>) -> Unit,
    /** The account the playlist plays under, named in the header. */
    accountName: String? = null,
    /** What the playlist's account supports (its `PlaylistEdit.supports`): the ⋮ menu offers only that. */
    ops: Set<PlaylistOp> = PlaylistOp.entries.toSet(),
    /** The playlist's account can favourite tracks (its provider's `Favorites`): its rows have hearts; false: none, not a dead one. */
    showLike: Boolean = true,
    /** What the ⋮ menu says about this playlist's download (5a-6): «Download», its progress with Cancel, «Remove download». */
    download: org.tegro.yamp.presentation.media.ItemDownloadMenu = org.tegro.yamp.presentation.media.ItemDownloadMenu.Hidden,
    onDownload: () -> Unit = {},
    onCancelDownload: () -> Unit = {},
    onRemoveDownload: () -> Unit = {},
    /** The playlist's own favourite (5b): a heart in the header left of the ⋮ and a row in it; null where its account cannot favourite playlists. */
    favourite: org.tegro.yamp.presentation.media.ItemFavourite? = null
) {
    val playlist = opened.playlist
    // Track order being edited (null — normal view); saved as one change with "Done"
    var editedOrder by remember(opened.tracks) { mutableStateOf<List<org.tegro.yamp.domain.media.Track>?>(null) }
    // Back leaves the playlist (the page shrinks under the gesture); while reordering it only cancels that
    val back = rememberPredictiveBack(enabled = true, onBack = onBack)
    BackHandler(enabled = editedOrder != null) { editedOrder = null }
    var showMenu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    if (renaming) {
        PlaylistNameDialog(
            title = stringResource(R.string.playlist_rename),
            confirmLabel = stringResource(R.string.playlist_save),
            initialName = playlist.title,
            onConfirm = { onRename(it); renaming = false },
            onDismiss = { renaming = false }
        )
    }
    if (deleting) {
        DeletePlaylistDialog(
            playlistTitle = playlist.title,
            onConfirm = { onDelete(); deleting = false },
            onDismiss = { deleting = false }
        )
    }
    val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    // S4: the played playlist's tracks flow in as many columns as the width takes (portrait: one)
    val trackColumns = org.tegro.yamp.presentation.common.ListColumns.of(
        (org.tegro.yamp.utils.currentWindowSizeDp().widthDp - 32).dp
    )
    val menuButtons: @Composable () -> Unit = {
            editedOrder?.let { order ->
                Text(
                    text = stringResource(R.string.playlist_reorder_done),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            onReorder(opened.tracks.map { it.id }, order.map { it.id })
                            editedOrder = null
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
            val hasMenuItems = opened.tracks.isNotEmpty() || ops.any { it in MENU_OPS } || favourite != null || download.start || download.active != null || download.remove
            if (editedOrder == null && hasMenuItems) Box {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0x352A2A38))
                        .border(BorderStroke(1.dp, Color(0x40FFFFFF)), CircleShape)
                        .clickable { showMenu = true },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.cd_playlist_menu),
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
                val appDensity = androidx.compose.ui.platform.LocalDensity.current
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
        org.tegro.yamp.presentation.hifi.AppScale(appDensity) {
                    if (opened.tracks.isNotEmpty()) {
                        val queueSwitcher = org.tegro.yamp.presentation.queues.LocalQueueSwitcher.current
                        if (fitsActiveQueue(opened.tracks, account)) DropdownMenuItem(
                            text = { Text(stringResource(R.string.track_menu_add_to_end)) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.PlaylistPlay, contentDescription = null) },
                            onClick = { showMenu = false; onAddToEnd(opened.tracks) }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.track_menu_add_to_queue)) },
                            leadingIcon = { Icon(Icons.Rounded.Layers, contentDescription = null) },
                            onClick = {
                                showMenu = false
                                queueSwitcher?.open(org.tegro.yamp.presentation.queues.QueueSwitcherRequest.AddTo(opened.tracks, playlist.title, account))
                            }
                        )
                    }
                    favourite?.let { fav ->
                        DropdownMenuItem(
                            text = { Text(stringResource(if (fav.on) R.string.fav_remove else R.string.fav_add)) },
                            leadingIcon = {
                                Icon(
                                    if (fav.on) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, contentDescription = null,
                                    tint = if (fav.on) HiFi.Love else androidx.compose.material3.LocalContentColor.current
                                )
                            },
                            onClick = { showMenu = false; fav.toggle() }
                        )
                    }
                    if (download.start) DropdownMenuItem(
                        text = { Text(stringResource(R.string.download_row)) },
                        leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                        onClick = { showMenu = false; onDownload() }
                    )
                    download.active?.let { state ->
                        val waiting = state.phase != org.tegro.yamp.data.download.ItemPhase.RUNNING
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(stringResource(if (waiting) R.string.download_waiting_turn_title else R.string.download_row_progress, state.done, state.total))
                                    if (!waiting && state.total > 0) {
                                        Spacer(Modifier.height(6.dp))
                                        org.tegro.yamp.presentation.hifi.HiFiProgressBar({ state.done.toFloat() / state.total }, Modifier.fillMaxWidth(), height = 3.dp)
                                    }
                                }
                            },
                            leadingIcon = { Icon(if (waiting) Icons.Rounded.HourglassEmpty else Icons.Rounded.Downloading, contentDescription = null) },
                            trailingIcon = { Text(stringResource(R.string.download_row_cancel), color = HiFi.TextTertiary, fontSize = 13.sp) },
                            onClick = { showMenu = false; onCancelDownload() }
                        )
                    }
                    if (download.remove) DropdownMenuItem(
                        text = { Text(stringResource(R.string.download_row_remove)) },
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                        onClick = { showMenu = false; onRemoveDownload() }
                    )
                    if (PlaylistOp.RENAME in ops) DropdownMenuItem(
                        text = { Text(stringResource(R.string.playlist_rename)) },
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                        onClick = { showMenu = false; renaming = true }
                    )
                    if (PlaylistOp.MOVE in ops && opened.tracks.size > 1) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.playlist_reorder)) },
                            leadingIcon = { Icon(Icons.Default.SwapVert, contentDescription = null) },
                            onClick = { showMenu = false; editedOrder = opened.tracks }
                        )
                    }
                    if (PlaylistOp.SET_PUBLIC in ops) DropdownMenuItem(
                        text = { Text(stringResource(if (playlist.isPublic) R.string.playlist_make_private else R.string.playlist_make_public)) },
                        leadingIcon = { Icon(if (playlist.isPublic) Icons.Default.Lock else Icons.Default.Public, contentDescription = null) },
                        onClick = { showMenu = false; onSetPublic(!playlist.isPublic) }
                    )
                    if (PlaylistOp.DELETE in ops) DropdownMenuItem(
                        text = { Text(stringResource(R.string.playlist_delete_row), color = HiFi.Danger) },
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = HiFi.Danger) },
                        onClick = { showMenu = false; deleting = true }
                    )
                }
}
            }
    }
    // The heart stands left of the ⋮ (canvas `p5-playlist-heart`); not while the order is being edited, when only "Done" is there
    val menu: @Composable () -> Unit = {
        org.tegro.yamp.presentation.catalog.HeaderButtons(favourite.takeIf { editedOrder == null }, menuButtons)
    }
    // While it loads or after a failure the list says nothing, and the playlist itself knows its size
    val trackCount = if (opened.isLoading || opened.failed) playlist.trackCount else opened.tracks.size
    val details: @Composable () -> Unit = {
        Text(
            text = russianQuantityString(trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 14.sp
        )
        if (playlist.isPublic) {
            Text(
                text = stringResource(R.string.playlist_public_badge).uppercase(),
                color = Color.White.copy(alpha = 0.66f),
                fontSize = 12.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.1.em
            )
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .predictiveBack(back)
    ) {
        if (isLandscape) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp)
            ) {
                org.tegro.yamp.presentation.common.LibraryPageHeader(
                    title = stringResource(R.string.media_playlist_word),
                    subtitle = listOfNotNull(accountName, trackCountLabel(opened.tracks.size)).joinToString(" · ").ifEmpty { null },
                    backLabel = stringResource(R.string.cd_nazad),
                    inline = true,
                    onBack = onBack,
                    horizontalPadding = 0.dp,
                    trailing = { menu() }
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PlaylistCover(playlist, Modifier.size(88.dp))
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = playlist.title, style = HiFiType.LargeTitle.copy(fontSize = 24.sp, lineHeight = 30.sp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        details()
                    }
                    if (editedOrder == null) {
                        val enabled = opened.tracks.isNotEmpty()
                        PlaylistAction(Icons.Default.PlayArrow, stringResource(R.string.cd_slushat), primary = true, enabled = enabled,
                            modifier = Modifier.widthIn(min = 150.dp)) { onPlay(false) }
                        Spacer(Modifier.width(10.dp))
                        PlaylistAction(Icons.Default.Shuffle, stringResource(R.string.cd_peremeshat), primary = false, enabled = enabled,
                            modifier = Modifier.widthIn(min = 170.dp)) { onPlay(true) }
                    }
                }
            }
        } else {
            org.tegro.yamp.presentation.common.LibraryPageHeader(
                title = stringResource(R.string.media_playlist_word),
                subtitle = listOfNotNull(accountName, trackCountLabel(opened.tracks.size)).joinToString(" · ").ifEmpty { null },
                backLabel = stringResource(R.string.cd_nazad),
                onBack = onBack,
                modifier = Modifier.statusBarsPadding().padding(top = 8.dp),
                trailing = { menu() }
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PlaylistCover(playlist, Modifier.size(112.dp))
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text(
                        text = playlist.title,
                        style = HiFiType.LargeTitle.copy(fontSize = 26.sp, lineHeight = 32.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        modifier = Modifier.fillMaxWidth().autoScrollTitle()
                    )
                    details()
                }
            }

            if (editedOrder == null) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val enabled = opened.tracks.isNotEmpty()
                PlaylistAction(Icons.Default.PlayArrow, stringResource(R.string.cd_slushat), primary = true, enabled = enabled,
                    modifier = Modifier.weight(1f)) { onPlay(false) }
                PlaylistAction(Icons.Default.Shuffle, stringResource(R.string.cd_peremeshat), primary = false, enabled = enabled,
                    modifier = Modifier.weight(1f)) { onPlay(true) }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        // The menu of a track listed here also offers "remove from playlist"
        CompositionLocalProvider(LocalTrackMenuPlaylist provides playlist) {
            val order = editedOrder
            val appearance = rememberAppearance(playlist.ref.value)
            when {
                order != null -> ReorderList(
                    tracks = order,
                    contentBottom = contentBottom,
                    onMove = { from, to -> editedOrder = order.toMutableList().apply { add(to, removeAt(from)) } }
                )
                opened.isLoading -> HiFiSkeletonRows(Modifier.padding(top = 8.dp), count = 6)
                opened.failed -> HiFiErrorState(
                    onRetry = onRetry,
                    message = stringResource(if (opened.refused) R.string.playlist_msg_unavailable else R.string.playlist_load_failed) +
                        opened.failReason?.let { "\n" + stringResource(R.string.playlist_error_code, it) }.orEmpty(),
                    modifier = if (isLandscape) Modifier.padding(bottom = contentBottom) else Modifier
                )
                opened.tracks.isEmpty() -> HiFiEmptyState(
                    icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                    title = stringResource(R.string.playlist_empty)
                )
                else -> LazyColumn(
                    contentPadding = PaddingValues(bottom = contentBottom),
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding()
                        // Rows lie right on the backdrop, like on the album page (no lighter panel)
                        .padding(horizontal = 12.dp)
                ) {
                    if (trackColumns > 1) {
                        items(opened.tracks.chunked(trackColumns), key = { row -> row.joinToString("|") { it.id } }, contentType = { "track_row" }) { rowItems ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                rowItems.forEach { track ->
                                    Box(Modifier.weight(1f)) {
                                        TrackItem(
                                            track = track,
                                            account = account,
                                            isPlaying = isPlaying && track.id == currentTrackId,
                                            isLiked = likedTrackIds.contains(track.id),
                                            isDownloaded = downloadedTrackIds.contains(track.id),
                                            onToggleLike = { onToggleLike(track) },
                                            onClick = { onTrackClick(track.id) },
                                            showLike = showLike
                                        )
                                    }
                                }
                                if (rowItems.size < trackColumns) repeat(trackColumns - rowItems.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    } else {
                        itemsIndexed(opened.tracks, key = { _, t -> t.id }, contentType = { _, _ -> "track" }) { index, track ->
                            Box(Modifier.appearOnce(appearance, track.id, index)) {
                                TrackItem(
                                    track = track,
                                    account = account,
                                    isPlaying = isPlaying && track.id == currentTrackId,
                                    isLiked = likedTrackIds.contains(track.id),
                                    isDownloaded = downloadedTrackIds.contains(track.id),
                                    onToggleLike = { onToggleLike(track) },
                                    onClick = { onTrackClick(track.id) },
                                    showLike = showLike
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The playlist edits the opened playlist's ⋮ menu offers (besides the queue actions, which need tracks). */
private val MENU_OPS = setOf(PlaylistOp.RENAME, PlaylistOp.SET_PUBLIC, PlaylistOp.DELETE)

/** "12 tracks" for the header. */
@Composable
private fun trackCountLabel(n: Int): String? =
    if (n <= 0) null else org.tegro.yamp.utils.russianQuantityString(
        n, org.tegro.yamp.R.string.tracks_count_one, org.tegro.yamp.R.string.tracks_count_few, org.tegro.yamp.R.string.tracks_count_many
    )

/**
 * Track order editing: drag a row by its handle; TalkBack users get "Up" and "Down" actions instead.
 * The list keeps the dragged row under the finger while neighbours swap places.
 */
@Composable
private fun ReorderList(
    tracks: List<org.tegro.yamp.domain.media.Track>,
    contentBottom: androidx.compose.ui.unit.Dp,
    onMove: (from: Int, to: Int) -> Unit
) {
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var draggedId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // The drag handler outlives recompositions: it must move within the current order, not the first one
    val currentOnMove by androidx.compose.runtime.rememberUpdatedState(onMove)
    val upLabel = stringResource(R.string.action_move_up)
    val downLabel = stringResource(R.string.action_move_down)
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(bottom = contentBottom),
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp)
    ) {
        itemsIndexed(tracks, key = { _, track -> track.id }) { index, track ->
            val dragged = track.id == draggedId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .zIndex(if (dragged) 1f else 0f)
                    .graphicsLayer { translationY = if (dragged) dragOffset else 0f }
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (dragged) HiFi.GlassFill else Color.Transparent)
                    .semantics {
                        customActions = listOfNotNull(
                            CustomAccessibilityAction(upLabel) { onMove(index, index - 1); true }.takeIf { index > 0 },
                            CustomAccessibilityAction(downLabel) { onMove(index, index + 1); true }.takeIf { index < tracks.lastIndex }
                        )
                    }
                    .padding(start = 16.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(track.title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        track.artists.joinToString { it.name },
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.Default.DragHandle,
                    contentDescription = stringResource(R.string.cd_drag_handle),
                    tint = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier
                        .size(48.dp)
                        .padding(12.dp)
                        .pointerInput(track.id) {
                            detectDragGestures(
                                onDragStart = { draggedId = track.id; dragOffset = 0f },
                                onDragEnd = { draggedId = null; dragOffset = 0f },
                                onDragCancel = { draggedId = null; dragOffset = 0f }
                            ) { change, amount ->
                                change.consume()
                                dragOffset += amount.y
                                val items = listState.layoutInfo.visibleItemsInfo
                                val current = items.firstOrNull { it.key == track.id } ?: return@detectDragGestures
                                val center = current.offset + current.size / 2 + dragOffset
                                val target = items.firstOrNull {
                                    it.index != current.index && center.toInt() in it.offset until it.offset + it.size
                                } ?: return@detectDragGestures
                                currentOnMove(current.index, target.index)
                                // The row now sits in the target slot: keep it under the finger
                                dragOffset += current.offset - target.offset
                            }
                        }
                )
            }
        }
    }
}

/** "Слушать" is the Hi-Fi metal capsule, "Перемешать" glass — the same pair as on "Моя музыка". */
@Composable
private fun PlaylistAction(
    icon: ImageVector,
    label: String,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    if (primary) MetalPillButton(label, onClick, modifier, icon = icon, height = 48.dp, enabled = enabled)
    else GlassPillButton(label, onClick, modifier, icon = icon, height = 48.dp, enabled = enabled)
}
