package org.tegro.yamp.presentation.media

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.tegro.yamp.R
import org.tegro.yamp.domain.queue.RadioSeed
import org.tegro.yamp.presentation.catalog.Cover
import org.tegro.yamp.presentation.common.ProviderBadge
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind
import org.tegro.yamp.presentation.hifi.HiFiDialogDefaults
import org.tegro.yamp.presentation.hifi.HiFiSwitch
import org.tegro.yamp.presentation.queues.LocalQueueSwitcher
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest
import org.tegro.yamp.utils.russianQuantityString

/**
 * The album / artist menu (canvas `am-search-album`, `am-album-page-menu`, `am-artist-page-menu`…) and, for an
 * artist, the "what to add" dialog (`am-artist-confirm-*`). An album acts at once; an artist asks first.
 */
@Composable
fun MediaMenuHost(
    target: MediaTarget,
    snackbar: SnackbarHostState,
    /** Outlives the menu: the tracks load after it has closed, and their message shows then. */
    scope: kotlinx.coroutines.CoroutineScope,
    onDismiss: () -> Unit,
    /** The album's artist page (the album menu's "Open artist"), in the account the album was held in. */
    onOpenArtist: (org.tegro.yamp.domain.queue.MediaRef, String, org.tegro.yamp.domain.account.AccountId) -> Unit
) {
    val vm: MediaActionsViewModel = hiltViewModel()
    val downloadsVm: org.tegro.yamp.presentation.download.DownloadsViewModel = hiltViewModel()
    val downloadStates by downloadsVm.states.collectAsStateWithLifecycle()
    val account = target.account
    val queues: org.tegro.yamp.presentation.queues.QueueSwitcherViewModel = hiltViewModel()
    val directory by queues.state.collectAsStateWithLifecycle()
    val mark = directory.tagOf(account.value)?.takeIf { directory.multiAccount }
    if (!vm.available(target)) {
        val message = stringResource(R.string.media_load_failed)
        androidx.compose.runtime.LaunchedEffect(target) {
            vm.dismissArtist()
            onDismiss()
            scope.launch { snackbar.showSnackbar(message) }
        }
        return
    }
    val downloadMenu = itemDownloadMenu(target, account, downloadStates)
    // 5b: the favourite row follows the item's own account's capability for its kind (hidden where it has none)
    val favKind = target.favKind()
    val favourite = favKind?.let { rememberItemFavourite(account, it, target.ref) }
    val dialog by vm.artistDialog.collectAsStateWithLifecycle()
    val switcher = LocalQueueSwitcher.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    var menuOpen by remember(target) { mutableStateOf(true) }
    // Keep the destination the user saw, including while an artist's releases load.
    val destination = remember(target) { vm.destination(target) }?.takeIf { it.id == directory.activeId }
    val failed = stringResource(R.string.media_load_failed)
    val say: (String) -> Unit = { text -> scope.launch { snackbar.showSnackbar(text) } }
    val onAddTo: (List<org.tegro.yamp.domain.media.Track>, String) -> Unit = { tracks, title ->
        switcher?.open(QueueSwitcherRequest.AddTo(tracks, title, account.value))
    }
    val onDone: (Int) -> Unit = { count ->
        val counted = resources.getQuantityTextOrPlural(count)
        say(resources.getString(R.string.media_added, counted))
    }
    val refused = stringResource(R.string.playlist_msg_unavailable)
    // The service refusing the account (no Plus) is said as such; anything else is "couldn't load"
    val onFailed: (org.tegro.yamp.domain.provider.ProviderError?) -> Unit = { error ->
        say(if (error is org.tegro.yamp.domain.provider.ProviderError.Unavailable) refused else failed)
    }

    // "Add to playlist…" (D84): the picker shows while the tracks load; the add happens once both are there
    val playlistsVm: org.tegro.yamp.presentation.main.PlaylistsViewModel = hiltViewModel()
    var picking by remember(target) { mutableStateOf(false) }
    var naming by remember(target) { mutableStateOf(false) }
    var loaded by remember(target) { mutableStateOf<List<org.tegro.yamp.domain.media.Track>?>(null) }
    var chosen by remember(target) { mutableStateOf<org.tegro.yamp.domain.media.Playlist?>(null) }
    var newTitle by remember(target) { mutableStateOf<String?>(null) }
    var renaming by remember(target) { mutableStateOf(false) }
    var deleting by remember(target) { mutableStateOf(false) }
    val pickerPlaylists by playlistsVm.pickerPlaylists.collectAsStateWithLifecycle()
    val onAddToPlaylist: (List<org.tegro.yamp.domain.media.Track>) -> Unit = { tracks -> loaded = tracks }
    val startPicking = {
        playlistsVm.loadPickerFor(target.ref, target.account)
        picking = true
    }
    androidx.compose.runtime.LaunchedEffect(target, loaded, chosen, newTitle) {
        val tracks = loaded ?: return@LaunchedEffect
        when {
            chosen != null -> playlistsVm.addTracks(chosen!!, tracks, target.account)
            newTitle != null -> playlistsVm.createWith(newTitle!!, tracks, target.account)
            else -> return@LaunchedEffect
        }
        onDismiss()
    }
    if (picking && !naming) {
        MediaPlaylistPicker(
            title = listOfNotNull(mark?.name, target.title).joinToString(" · "),
            playlists = pickerPlaylists?.takeIf { it.account == account }?.playlists,
            canCreate = playlistsVm.canCreatePlaylist(target.ref, target.account),
            onNew = { naming = true },
            onPick = { picking = false; chosen = it; if (loaded == null) say(resources.getString(R.string.media_loading)) },
            onDismiss = { picking = false; onDismiss() }
        )
    }
    if (naming) {
        org.tegro.yamp.presentation.main.components.PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            initialName = target.title,
            onConfirm = { name -> naming = false; picking = false; newTitle = name },
            onDismiss = { naming = false }
        )
    }

    val playlist = target.playlist
    if (renaming && playlist != null) {
        org.tegro.yamp.presentation.main.components.PlaylistNameDialog(
            title = stringResource(R.string.playlist_rename),
            confirmLabel = stringResource(R.string.playlist_save),
            initialName = playlist.title,
            onConfirm = { name -> renaming = false; playlistsVm.rename(playlist, name, target.account); onDismiss() },
            onDismiss = { renaming = false; onDismiss() }
        )
    }
    if (deleting && playlist != null) {
        org.tegro.yamp.presentation.main.components.DeletePlaylistDialog(
            playlistTitle = playlist.title,
            onConfirm = { deleting = false; playlistsVm.delete(playlist, target.account); onDismiss() },
            onDismiss = { deleting = false; onDismiss() }
        )
    }

    if (menuOpen) {
        MediaMenuSheet(
            target = target,
            rows = mediaMenuRows(target, destination != null, playlistsVm.canAddToPlaylist(target.ref, target.account), downloadMenu, favourite?.on),
            destinationName = destination?.takeIf { it.account != account.value }?.name,
            mark = mark,
            download = downloadMenu,
            onDismiss = { menuOpen = false; if (dialog == null) onDismiss() },
            onRow = { row ->
                menuOpen = false
                when (row) {
                    MediaMenuRow.OPEN_ARTIST -> {
                        target.artistRef?.let { onOpenArtist(it, target.artistName.orEmpty(), target.account) }
                        onDismiss()
                    }
                    MediaMenuRow.START_RADIO -> {
                        switcher?.open(QueueSwitcherRequest.StartRadio(RadioSeed(target.ref, target.title), account = account.value))
                        onDismiss()
                    }
                    MediaMenuRow.PIN, MediaMenuRow.UNPIN -> {
                        vm.togglePin(target)
                        onDismiss()
                    }
                    MediaMenuRow.DOWNLOAD -> {
                        if (target.isArtist) vm.chooseArtist(target, MediaAction.DOWNLOAD, destination)
                        else {
                            downloadsVm.downloadItem(downloadSpec(target, account, null))
                            onDismiss()
                        }
                    }
                    MediaMenuRow.DOWNLOAD_ACTIVE -> {
                        downloadMenu.active?.let { downloadsVm.cancel(listOf(it.id)) }
                        onDismiss()
                    }
                    MediaMenuRow.REMOVE_DOWNLOAD -> {
                        val origin = downloadStates.firstOrNull { it.origin.account == account.value && it.origin.type == target.downloadType() && it.origin.itemRef == target.ref.value }?.origin
                        origin?.let(downloadsVm::askRemove)
                        onDismiss()
                    }
                    MediaMenuRow.FAVOURITE, MediaMenuRow.UNFAVOURITE -> {
                        favourite?.toggle?.invoke()
                        onDismiss()
                    }
                    MediaMenuRow.RENAME -> renaming = true
                    MediaMenuRow.DELETE -> deleting = true
                    MediaMenuRow.ADD_TO_PLAYLIST -> {
                        if (target.isArtist) vm.chooseArtist(target, MediaAction.ADD_TO_PLAYLIST, destination)
                        else {
                            vm.albumAction(target, MediaAction.ADD_TO_PLAYLIST, destination, onAddTo, onDone, { onFailed(it); onDismiss() }, onAddToPlaylist)
                            startPicking()
                        }
                    }
                    else -> {
                        val action = row.action()
                        if (action != null) {
                            if (target.isArtist) vm.chooseArtist(target, action, destination)
                            else {
                                if (action != MediaAction.ADD_TO_QUEUE && action != MediaAction.PLAY_NOW && action != MediaAction.SHUFFLE) say(resources.getString(R.string.media_loading))
                                vm.albumAction(target, action, destination, onAddTo, onDone, onFailed, onAddToPlaylist)
                                onDismiss()
                            }
                        }
                    }
                }
            }
        )
    }
    dialog?.takeIf { it.target == target }?.let { state ->
        ArtistAddDialog(
            state = state,
            onConfirm = { choice, extras ->
                if (state.action == MediaAction.DOWNLOAD) {
                    // The artist's choice, then the size popup with the real count (board `p5-dl-artist`)
                    vm.dismissArtist()
                    val expand = when {
                        choice == ArtistChoice.POPULAR -> org.tegro.yamp.data.cache.Downloads.EXPAND_POPULAR
                        extras -> org.tegro.yamp.data.cache.Downloads.EXPAND_EXTRAS
                        else -> org.tegro.yamp.data.cache.Downloads.EXPAND_ALBUMS
                    }
                    downloadsVm.downloadItem(downloadSpec(state.target, account, expand))
                    onDismiss()
                } else if (state.action == MediaAction.ADD_TO_PLAYLIST) {
                    vm.artistAction(choice, extras, onAddTo, onDone, { onFailed(it); onDismiss() }, onAddToPlaylist)
                    startPicking()
                } else {
                    vm.artistAction(choice, extras, onAddTo, onDone, onFailed, onAddToPlaylist)
                    onDismiss()
                }
            },
            onDismiss = {
                vm.dismissArtist()
                onDismiss()
            }
        )
    }
}

/**
 * A long press (or ⋮) on a playlist row of [account]'s Playlists page: opens its menu (canvas `p5-pl-menu`) with what
 * [ops] (the account's capability) allows. Null where no menu is provided (previews, tests).
 */
@Composable
fun rememberPlaylistHold(
    account: org.tegro.yamp.domain.account.AccountId,
    ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>,
    /** False for a playlist the account cannot edit (another user's, which it liked): its menu keeps the rows that are not edits. */
    editable: (org.tegro.yamp.domain.media.Playlist) -> Boolean = { true }
): (org.tegro.yamp.domain.media.Playlist) -> (() -> Unit)? {
    val menu = LocalMediaMenu.current ?: return { null }
    val resources = androidx.compose.ui.platform.LocalResources.current
    return { playlist ->
        {
            val subtitle = resources.getString(R.string.media_playlist_word) + " · " + resources.getQuantityTextOrPlural(playlist.trackCount)
            menu.open(MediaTarget.of(playlist, subtitle, account, if (editable(playlist)) ops else emptySet()))
        }
    }
}

/** "Added: 12 tracks" — the tracks count in the app's wording. */
private fun android.content.res.Resources.getQuantityTextOrPlural(count: Int): String {
    val index = org.tegro.yamp.utils.russianPluralIndex(count)
    val res = listOf(R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)[index]
    return getString(res, count)
}

internal fun MediaMenuRow.action(): MediaAction? = when (this) {
    MediaMenuRow.PLAY_NOW -> MediaAction.PLAY_NOW
    MediaMenuRow.SHUFFLE -> MediaAction.SHUFFLE
    MediaMenuRow.PLAY_NEXT -> MediaAction.PLAY_NEXT
    MediaMenuRow.ADD_TO_END -> MediaAction.ADD_TO_END
    MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.START_RADIO, MediaMenuRow.PIN, MediaMenuRow.UNPIN -> MediaAction.ADD_TO_QUEUE
    MediaMenuRow.ADD_TO_PLAYLIST -> MediaAction.ADD_TO_PLAYLIST
    MediaMenuRow.DOWNLOAD -> MediaAction.DOWNLOAD
    MediaMenuRow.OPEN_ARTIST, MediaMenuRow.FAVOURITE, MediaMenuRow.UNFAVOURITE, MediaMenuRow.RENAME, MediaMenuRow.DELETE, MediaMenuRow.DOWNLOAD_ACTIVE, MediaMenuRow.REMOVE_DOWNLOAD -> null
}

/** The item as a download: what its origin is called and keyed by. */
internal fun downloadSpec(target: MediaTarget, account: org.tegro.yamp.domain.account.AccountId, expand: String?) =
    org.tegro.yamp.data.download.ItemSpec(account, target.downloadType(), target.ref.value, target.title, target.subtitle, target.cover, expand)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaMenuSheet(
    target: MediaTarget,
    rows: List<MediaMenuRow>,
    onDismiss: () -> Unit,
    onRow: (MediaMenuRow) -> Unit,
    download: ItemDownloadMenu = ItemDownloadMenu.Hidden,
    destinationName: String? = null,
    mark: org.tegro.yamp.presentation.account.AccountTag? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val appDensity = androidx.compose.ui.platform.LocalDensity.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = HiFiDialogDefaults.Container,
        dragHandle = { HiFiDialogDefaults.SheetHandle() },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false)
    ) {
        org.tegro.yamp.presentation.hifi.AppScale(appDensity) {
            BackHandler { scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() } }
            MediaMenuContent(target, rows, download, destinationName, mark, onRow)
        }
    }
}

/** The sheet's content: header, rows, the footnote (canvas `AmMenu`). Separate so the goldens draw it. */
@Composable
internal fun MediaMenuContent(
    target: MediaTarget,
    rows: List<MediaMenuRow>,
    download: ItemDownloadMenu = ItemDownloadMenu.Hidden,
    destinationName: String? = null,
    mark: org.tegro.yamp.presentation.account.AccountTag? = null,
    onRow: (MediaMenuRow) -> Unit
) {
    // Scrolls when the landscape sheet is shorter than the rows (2026-11-30): a folder's menu has more rows than fit
    // The bottom padding is inside the scroll: outside it the last row stopped 28 dp short of the sheet's edge
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 28.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp)) {
            if (target.isFolder) {
                org.tegro.yamp.presentation.folders.FolderArt(target.title, target.cover, 56.dp, radius = 12.dp)
            } else Cover(
                uri = target.cover,
                placeholder = if (target.isArtist) Icons.Rounded.Person else if (target.isPlaylist) Icons.AutoMirrored.Rounded.PlaylistPlay else Icons.Rounded.Album,
                shape = if (target.isArtist) CircleShape else RoundedCornerShape(12.dp),
                size = 56.dp,
                owner = target.account
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    target.title.ifEmpty { stringResource(R.string.bez_nazvaniya) },
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                    if (mark != null) {
                        org.tegro.yamp.presentation.account.AccountMark(mark, 16.dp)
                        Text(" ${mark.name} · ", color = HiFi.TextSecondary, fontSize = 13.sp, maxLines = 1)
                    } else target.provider?.let {
                        ProviderBadge(it)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(target.subtitle, color = HiFi.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        rows.forEach { row ->
            when (row) {
                MediaMenuRow.OPEN_ARTIST -> MenuRow(Icons.Rounded.Person, stringResource(R.string.track_menu_artist, target.artistName.orEmpty()).removeSuffix(": ")) { onRow(row) }
                MediaMenuRow.PLAY_NOW -> MenuRow(Icons.Rounded.PlayArrow, stringResource(R.string.media_play_now), stringResource(R.string.media_play_now_sub)) { onRow(row) }
                MediaMenuRow.PLAY_NEXT -> MenuRow(Icons.Rounded.SkipNext, stringResource(R.string.track_context_menu_igrat_sleduyuschim), destinationName) { onRow(row) }
                MediaMenuRow.ADD_TO_END -> MenuRow(Icons.AutoMirrored.Rounded.PlaylistPlay, stringResource(R.string.track_menu_add_to_end), destinationName) { onRow(row) }
                MediaMenuRow.ADD_TO_QUEUE -> MenuRow(Icons.Rounded.Layers, stringResource(R.string.track_menu_add_to_queue)) { onRow(row) }
                MediaMenuRow.ADD_TO_PLAYLIST -> MenuRow(Icons.AutoMirrored.Rounded.PlaylistAdd, stringResource(R.string.track_context_menu_dobavit_v_pleylist)) { onRow(row) }
                MediaMenuRow.START_RADIO -> MenuRow(Icons.Rounded.Sensors, stringResource(R.string.radio_start)) { onRow(row) }
                MediaMenuRow.SHUFFLE -> MenuRow(Icons.Rounded.Shuffle, stringResource(R.string.media_shuffle)) { onRow(row) }
                MediaMenuRow.PIN -> MenuRow(Icons.Rounded.PushPin, stringResource(R.string.folders_pin)) { onRow(row) }
                MediaMenuRow.UNPIN -> MenuRow(Icons.Outlined.PushPin, stringResource(R.string.folders_unpin)) { onRow(row) }
                MediaMenuRow.DOWNLOAD -> MenuRow(Icons.Rounded.Download, stringResource(R.string.download_row)) { onRow(row) }
                MediaMenuRow.DOWNLOAD_ACTIVE -> download.active?.let { state ->
                    val waiting = state.phase != org.tegro.yamp.data.download.ItemPhase.RUNNING
                    MenuRow(
                        if (waiting) Icons.Rounded.HourglassEmpty else Icons.Rounded.Downloading,
                        stringResource(if (waiting) R.string.download_waiting_turn_title else R.string.download_row_progress, state.done, state.total),
                        trailing = stringResource(R.string.download_row_cancel),
                        progress = if (waiting || state.total == 0) null else state.done.toFloat() / state.total
                    ) { onRow(row) }
                }
                MediaMenuRow.FAVOURITE -> MenuRow(Icons.Rounded.FavoriteBorder, stringResource(R.string.fav_add)) { onRow(row) }
                MediaMenuRow.UNFAVOURITE -> MenuRow(Icons.Rounded.Favorite, stringResource(R.string.fav_remove), iconTint = HiFi.Love) { onRow(row) }
                MediaMenuRow.REMOVE_DOWNLOAD -> MenuRow(Icons.Rounded.Delete, stringResource(R.string.download_row_remove)) { onRow(row) }
                MediaMenuRow.RENAME -> MenuRow(Icons.Rounded.Edit, stringResource(R.string.playlist_rename)) { onRow(row) }
                MediaMenuRow.DELETE -> MenuRow(Icons.Rounded.Delete, stringResource(R.string.playlist_delete_row), danger = true) { onRow(row) }
            }
        }
        if (target.isArtist) {
            Text(
                stringResource(R.string.media_artist_asks),
                color = HiFi.TextTertiary, fontSize = 13.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp)
            )
        }
    }
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    text: String,
    note: String? = null,
    danger: Boolean = false,
    /** The icon's own colour (the filled favourite heart); the plain row icon colour when null. */
    iconTint: Color? = null,
    /** A quiet action word at the row's end (the download row's Cancel). */
    trailing: String? = null,
    /** A thin bar under the text (0..1). */
    progress: Float? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = if (note != null) 10.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = iconTint ?: if (danger) HiFi.Danger else Color.White.copy(alpha = 0.75f))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(text, fontSize = 16.sp, color = if (danger) HiFi.Danger else Color.White)
            if (note != null) Text(note, fontSize = 13.sp, color = HiFi.TextTertiary)
            if (progress != null) {
                Box(Modifier.padding(top = 6.dp, end = 8.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.16f))) {
                    Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(3.dp).background(Color.White.copy(alpha = 0.85f)))
                }
            }
        }
        if (trailing != null) Text(trailing, fontSize = 14.sp, color = HiFi.TextSecondary)
    }
}

/** "Add «artist»": all albums (release order; singles, compilations and appearances optional) or the popular tracks. */
@Composable
internal fun ArtistAddDialog(state: ArtistDialogState, onConfirm: (ArtistChoice, Boolean) -> Unit, onDismiss: () -> Unit) {
    var choice by rememberSaveable { mutableStateOf(ArtistChoice.ALBUMS) }
    var extras by rememberSaveable { mutableStateOf(false) }
    val play = state.action == MediaAction.PLAY_NOW
    val page = state.page
    val counts = remember(page) { page?.let(::artistCounts) }
    // Nothing in release order (only singles) or no popular list: the other choice is the only one
    val albumsEmpty = counts != null && counts.releases == 0 && counts.appearances == 0
    val popularEmpty = counts != null && counts.popular == 0
    val effective = when {
        albumsEmpty -> ArtistChoice.POPULAR
        popularEmpty -> ArtistChoice.ALBUMS
        else -> choice
    }
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = if (state.action == MediaAction.DOWNLOAD) stringResource(R.string.download_artist_title, state.target.title)
        else stringResource(if (play) R.string.media_artist_play_title else R.string.media_artist_add_title, state.target.title),
        dismiss = { HiFiDialogAction(stringResource(R.string.queue_cancel), onDismiss, HiFiDialogActionKind.Quiet) },
        confirm = {
            HiFiDialogAction(
                stringResource(if (state.action == MediaAction.DOWNLOAD) R.string.download_continue else if (play) R.string.media_play else R.string.media_add),
                { onConfirm(effective, extras) },
                enabled = counts != null && !(albumsEmpty && popularEmpty)
            )
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // A download names no queue: the board shows the choices only
            val target = when (state.action) {
                MediaAction.PLAY_NOW, MediaAction.SHUFFLE -> R.string.media_target_play
                MediaAction.PLAY_NEXT -> R.string.media_target_next
                MediaAction.ADD_TO_END -> R.string.media_target_end
                MediaAction.ADD_TO_QUEUE -> R.string.media_target_queue
                MediaAction.ADD_TO_PLAYLIST -> R.string.media_target_playlist
                MediaAction.DOWNLOAD -> null
            }
            if (target != null) Text(stringResource(target), fontSize = 14.sp)
            when {
                state.failed -> Text(stringResource(R.string.media_load_failed), color = HiFi.Danger, fontSize = 14.sp)
                counts == null -> Text(stringResource(R.string.media_loading), fontSize = 14.sp)
                else -> {
                    val albumsLine = artistAlbumsLine(counts, extras)
                    ChoiceOption(
                        selected = effective == ArtistChoice.ALBUMS,
                        enabled = !albumsEmpty,
                        title = stringResource(R.string.media_all_albums),
                        count = albumsLine,
                        note = stringResource(R.string.media_own_tracks_only),
                        onSelect = { choice = ArtistChoice.ALBUMS }
                    ) {
                        if (counts.hasExtras) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 34.dp, top = 10.dp)
                            ) {
                                Text(
                                    stringResource(R.string.media_with_extras),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f).padding(end = 12.dp)
                                )
                                HiFiSwitch(checked = extras, onCheckedChange = { extras = it; choice = ArtistChoice.ALBUMS })
                            }
                        }
                    }
                    ChoiceOption(
                        selected = effective == ArtistChoice.POPULAR,
                        enabled = !popularEmpty,
                        title = stringResource(R.string.media_popular),
                        count = russianQuantityString(counts.popular, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
                        onSelect = { choice = ArtistChoice.POPULAR }
                    )
                }
            }
        }
    }
}

/**
 * "9 albums · tracks: up to 96": how many credit the artist is known only once the releases are loaded. With the
 * switch on the listed releases, plus "+ appearances" without a number.
 */
@Composable
private fun artistAlbumsLine(counts: ArtistCounts, extras: Boolean): String {
    if (extras && counts.releases == 0) return stringResource(R.string.media_appearances_only)
    val releases = if (extras) {
        russianQuantityString(counts.releases, R.string.media_releases_one, R.string.media_releases_few, R.string.media_releases_many)
    } else {
        russianQuantityString(counts.albums, R.string.media_albums_one, R.string.media_albums_few, R.string.media_albums_many)
    }
    val tracks = stringResource(R.string.media_tracks_up_to, if (extras) counts.releaseTracks else counts.albumTracks)
    val line = "$releases · $tracks"
    return if (extras && counts.appearances > 0) stringResource(R.string.media_plus_appearances, line) else line
}

@Composable
private fun ChoiceOption(
    selected: Boolean,
    enabled: Boolean,
    title: String,
    count: String,
    onSelect: () -> Unit,
    note: String? = null,
    extra: (@Composable () -> Unit)? = null
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Color.White.copy(alpha = 0.08f) else Color.Transparent, shape)
            .border(1.dp, Color.White.copy(alpha = if (selected) 0.45f else 0.14f), shape)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (selected) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (selected) Color.White else HiFi.TextSecondary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = if (enabled) Color.White else HiFi.TextTertiary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(count, color = HiFi.TextSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
                if (note != null) Text(note, color = HiFi.TextSecondary, fontSize = 12.sp)
            }
        }
        if (extra != null) Box { extra() }
    }
}
