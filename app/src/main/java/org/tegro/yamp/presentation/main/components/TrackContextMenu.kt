package org.tegro.yamp.presentation.main.components

import org.tegro.yamp.domain.queue.service
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import org.tegro.yamp.utils.cover
import org.tegro.yamp.utils.CoverSize
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.activity.compose.BackHandler
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.utils.russianQuantityString

/**
 * What the track menu says about its download (docs/downloads.md, "The track menu"; boards `p5-dl-track-*`): nothing for This
 * device; «Download» when this account holds the track with nothing; «Remove download» when only its own single-song entry does;
 * a grey line naming the holders ([Held]) when an item or the likes of this account hold it.
 */
sealed interface TrackDownloadMenu {
    data object Hidden : TrackDownloadMenu

    data object Start : TrackDownloadMenu

    data object Remove : TrackDownloadMenu

    /** «Downloaded with Album ‘A’ and Likes»: no action. */
    data class Held(val text: String) : TrackDownloadMenu
}

/** Opens the track menu. MainScreen provides it, so every [TrackItem] shows the "⋮" button. */
fun interface TrackMenuLauncher {
    /** [account]: whose the row is ([LocalTrackAccount]); null: none of its own. */
    fun open(track: Track, playlist: Playlist?, account: org.tegro.yamp.domain.account.AccountId?)
}

val LocalTrackMenu = staticCompositionLocalOf<TrackMenuLauncher?> { null }

/**
 * The account of the displayed page, row or queue. Missing ownership never selects a substitute account.
 */
val LocalTrackAccount = staticCompositionLocalOf<org.tegro.yamp.domain.account.AccountId?> { null }

/** The playlist whose tracks are listed, so the menu can offer "remove from playlist". */
val LocalTrackMenuPlaylist = staticCompositionLocalOf<Playlist?> { null }

/**
 * Track actions, and the "add to playlist" picker ([startWithPlaylists] opens it directly, as the
 * player's button does). "New playlist" asks for a name and adds the track to the new playlist.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackContextMenu(
    track: Track,
    inPlaylist: Playlist?,
    playlists: List<Playlist>,
    isLiked: Boolean,
    startWithPlaylists: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: () -> Unit,
    onToggleLike: () -> Unit,
    onAddTo: (Playlist) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRemoveFromPlaylist: () -> Unit,
    onOpenArtist: (() -> Unit)? = null,
    onOpenAlbum: (() -> Unit)? = null,
    onTrackWave: (() -> Unit)? = null,
    /** D54′ (D65): "wave by track" shows only on My Wave; "Start radio" ([onStartRadio]) shows on every queue. */
    waveActive: Boolean = true,
    /** Opens the radio picker for this track (new radio or re-seed, with the account selector). */
    onStartRadio: (() -> Unit)? = null,
    onAddToEnd: () -> Unit = {},
    onAddToQueue: () -> Unit = {},
    /**
     * False when the active queue can't hold this track — another account's queue (D84): no "Play next" and no
     * "Add to end"; "Add to queue…" offers the track's own account's queues.
     */
    fitsActiveQueue: Boolean = true,
    ownerName: String? = null,
    destinationName: String? = null,
    /** The track's own account can take it into a playlist (Yandex; a signed-in Jellyfin server). */
    canAddToPlaylist: Boolean = track.ref.service == org.tegro.yamp.domain.account.Provider.YANDEX,
    /** The account can create a playlist: the picker's «+» row. */
    canCreatePlaylist: Boolean = canAddToPlaylist,
    /** The opened playlist's account can remove from it (REMOVE): "Remove from playlist". */
    canRemoveFromPlaylist: Boolean = true,
    /** The track's own account's provider can favourite tracks (5b): the like row. Hidden, not disabled, when it cannot. */
    canLike: Boolean = LocalTrackHearts.current.canHeart(track, LocalTrackAccount.current),
    /** The track's download rows (5a-6), with what they do. */
    download: TrackDownloadMenu = TrackDownloadMenu.Hidden,
    onDownload: () -> Unit = {},
    onRemoveDownload: () -> Unit = {}
) {
    // A Jellyfin track (step 25): queue actions and its server's playlists — likes come in P5, its radio
    // (Instant Mix) in P6, its artist/album pages from the menu with the merged Library
    // A local file (Phase 4d) likewise: queue actions only
    val ownService = track.ref.service == org.tegro.yamp.domain.account.Provider.YANDEX
    var picking by remember { mutableStateOf(startWithPlaylists) }
    var naming by remember { mutableStateOf(false) }
    // The picker opened from the actions steps back to them; opened on its own (the player's "add to
    // playlist") it is the whole menu
    val pickerStepsBack = picking && !startWithPlaylists

    if (naming) {
        PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            onConfirm = { name ->
                onCreatePlaylist(name)
                onDismiss()
            },
            onDismiss = { naming = false }
        )
        return
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // A tap outside or a swipe down closes the menu; Back goes one step back (handled below, because the
    // sheet's own Back would hide it first)
    val appDensity = androidx.compose.ui.platform.LocalDensity.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = org.tegro.yamp.presentation.hifi.HiFiDialogDefaults.Container,
        dragHandle = { org.tegro.yamp.presentation.hifi.HiFiDialogDefaults.SheetHandle() },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false)
    ) {
        org.tegro.yamp.presentation.hifi.AppScale(appDensity) {
        BackHandler {
            if (pickerStepsBack) picking = false
            else scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
        // Scrolls when the sheet is shorter than the rows (a landscape phone, the head unit); the padding is inside the scroll
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = if (pickerStepsBack) 12.dp else 24.dp, end = 24.dp, top = 4.dp)) {
                if (pickerStepsBack) {
                    // Back to the track's actions
                    val backLabel = stringResource(R.string.cd_nazad)
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClickLabel = backLabel) { picking = false },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = backLabel, tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = track.title.ifEmpty { stringResource(R.string.bez_nazvaniya) },
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = listOfNotNull(
                    ownerName,
                    if (picking) stringResource(R.string.track_context_menu_dobavit_v_pleylist)
                    else track.artists.joinToString { it.name }.ifBlank { null }
                ).joinToString(" · "),
                color = Color.White.copy(alpha = 0.6f),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp)
            )

            if (picking) {
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                    if (canCreatePlaylist) item(key = "new") { NewPlaylistPickerRow { naming = true } }
                    items(playlists.filter { it.ref != inPlaylist?.ref }, key = { it.ref.value }) { playlist ->
                        PlaylistPickerRow(playlist) {
                            onAddTo(playlist)
                            onDismiss()
                        }
                    }
                }
            } else {
                // On My Wave: "wave by track" stays inside My Wave; on any other queue the radio row below covers it.
                // Without a radio picker (no switcher host) the old single row stays: wave by track or start radio.
                val topWaveRow = (waveActive || onStartRadio == null) && ownService
                if (onTrackWave != null && !track.isRadio && topWaveRow) {
                    ContextMenuItem(
                        if (waveActive) Icons.Rounded.Waves else Icons.Rounded.Sensors,
                        stringResource(if (waveActive) R.string.wave_by_track else R.string.radio_start)
                    ) {
                        onTrackWave()
                        onDismiss()
                    }
                }
                if (fitsActiveQueue) ContextMenuItem(Icons.Default.SkipNext, stringResource(R.string.track_context_menu_igrat_sleduyuschim), note = destinationName) {
                    onPlayNext()
                    onDismiss()
                }
                if (!track.isRadio) {
                    if (fitsActiveQueue) ContextMenuItem(Icons.AutoMirrored.Rounded.PlaylistPlay, stringResource(R.string.track_menu_add_to_end), note = destinationName) {
                        onAddToEnd()
                        onDismiss()
                    }
                    ContextMenuItem(Icons.Rounded.Layers, stringResource(R.string.track_menu_add_to_queue)) {
                        onAddToQueue()
                        onDismiss()
                    }
                    if (onStartRadio != null && ownService) {
                        ContextMenuItem(Icons.Rounded.Sensors, stringResource(R.string.radio_start)) {
                            onStartRadio()
                            onDismiss()
                        }
                    }
                }
                if (canAddToPlaylist) {
                    ContextMenuItem(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.track_context_menu_dobavit_v_pleylist)) {
                        picking = true
                    }
                }
                if (inPlaylist != null && canRemoveFromPlaylist) {
                    ContextMenuItem(Icons.Default.PlaylistRemove, stringResource(R.string.track_menu_remove_from_playlist)) {
                        onRemoveFromPlaylist()
                        onDismiss()
                    }
                }
                when (download) {
                    TrackDownloadMenu.Hidden -> Unit
                    TrackDownloadMenu.Start -> ContextMenuItem(Icons.Rounded.Download, stringResource(R.string.download_row)) {
                        onDownload()
                        onDismiss()
                    }
                    TrackDownloadMenu.Remove -> ContextMenuItem(Icons.Rounded.Delete, stringResource(R.string.download_row_remove)) {
                        onRemoveDownload()
                        onDismiss()
                    }
                    is TrackDownloadMenu.Held -> ContextMenuItem(Icons.Rounded.DownloadDone, download.text, enabled = false) {}
                }
                if (onOpenArtist != null) {
                    ContextMenuItem(Icons.Default.Person, stringResource(R.string.track_menu_artist, (track.artists.firstOrNull { it.ref != null } ?: track.artists.firstOrNull())?.name.orEmpty())) {
                        onOpenArtist()
                        onDismiss()
                    }
                }
                if (onOpenAlbum != null) {
                    ContextMenuItem(Icons.Default.Album, stringResource(R.string.track_menu_album, track.album?.title.orEmpty()).removeSuffix(": ")) {
                        onOpenAlbum()
                        onDismiss()
                    }
                }
                if (canLike) ContextMenuItem(
                    if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    // Yandex's own word is Liked; another provider's (Jellyfin, This device) says favourites, like an album's row (5b)
                    stringResource(
                        if (ownService) (if (isLiked) R.string.track_menu_unlike else R.string.track_menu_like)
                        else (if (isLiked) R.string.fav_remove else R.string.fav_add)
                    ),
                    iconTint = if (isLiked) org.tegro.yamp.presentation.hifi.HiFi.Love else Color.White.copy(alpha = 0.75f)
                ) {
                    onToggleLike()
                    onDismiss()
                }
            }
        }
    }
}
}

/** One row of the Add-to-playlist picker: a 46 dp tile at the left, the title and a line under it, 64 dp high. */
@Composable
private fun PickerRow(onClick: () -> Unit, tile: @Composable () -> Unit, title: String, subtitle: String? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tile()
        Spacer(modifier = Modifier.width(16.dp))
        Column {
            Text(title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
        }
    }
}

/** The playlist cover tile of the picker rows: 46 dp, corners 10 dp, filled like the placeholder cover. */
@Composable
private fun PickerTile(content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier = Modifier
            .size(46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(HiFi.SteelLight),
        contentAlignment = Alignment.Center,
        content = content
    )
}

@Composable
internal fun PlaylistPickerRow(playlist: Playlist, onClick: () -> Unit) {
    PickerRow(
        onClick = onClick,
        tile = {
            PickerTile {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = Color.White.copy(alpha = 0.35f), modifier = Modifier.size(22.dp))
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current).cover(playlist.coverUri, CoverSize.Small, LocalTrackAccount.current).build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        },
        title = playlist.title,
        subtitle = russianQuantityString(playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
    )
}

/** "New playlist" as a normal row of the picker: a «+» tile like the covers', the label under the playlists' titles. */
@Composable
internal fun NewPlaylistPickerRow(onClick: () -> Unit) {
    PickerRow(
        onClick = onClick,
        tile = { PickerTile { Icon(Icons.Default.Add, contentDescription = null, tint = Color.White.copy(alpha = 0.75f), modifier = Modifier.size(24.dp)) } },
        title = stringResource(R.string.playlist_new)
    )
}

/** A row of a menu sheet: the track menu's and the queue menu's. */
@Composable
internal fun ContextMenuItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    iconTint: Color = Color.White.copy(alpha = 0.75f),
    textColor: Color = Color.White,
    trailing: (@Composable () -> Unit)? = null,
    /** Off: dimmed and not clickable (the account menu's Move up on the first row). */
    enabled: Boolean = true,
    /** A quiet second line under [text] (e.g. "Already first"). */
    note: String? = null,
    /** The head unit's menu: taller rows, bigger icon and text (canvas `ac-order-car-l`). */
    big: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.35f)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = if (big) 22.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = if (big) Modifier.size(32.dp) else Modifier
        )
        Spacer(modifier = Modifier.width(if (big) 22.dp else 16.dp))
        Column(if (trailing != null) Modifier.weight(1f) else Modifier) {
            Text(
                text = text,
                fontSize = if (big) 23.sp else 16.sp,
                color = textColor
            )
            if (note != null) Text(note, fontSize = if (big) 16.sp else 13.sp, color = Color.White.copy(alpha = 0.45f))
        }
        if (trailing != null) trailing()
    }
}
