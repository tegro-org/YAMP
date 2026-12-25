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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.utils.russianQuantityString
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.Cover
import org.tegro.yamp.presentation.hifi.LocalMenuRowInset
import org.tegro.yamp.presentation.hifi.MenuLink
import org.tegro.yamp.presentation.hifi.MenuRows
import org.tegro.yamp.presentation.hifi.MenuSheet
import org.tegro.yamp.presentation.hifi.MenuSheetHeader
import org.tegro.yamp.presentation.hifi.MenuSheetLayout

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
    /** [account]: whose the row is; every action of the menu goes there (D115). */
    fun open(track: Track, playlist: Playlist?, account: org.tegro.yamp.domain.account.AccountId)
}

val LocalTrackMenu = staticCompositionLocalOf<TrackMenuLauncher?> { null }

/** The playlist whose tracks are listed, so the menu can offer "remove from playlist". */
val LocalTrackMenuPlaylist = staticCompositionLocalOf<Playlist?> { null }

/**
 * Track actions, and the "add to playlist" picker ([startWithPlaylists] opens it directly, as the
 * player's button does). "New playlist" asks for a name and adds the track to the new playlist.
 */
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
    /** The track's own account can take it into a playlist (Yandex; a signed-in Jellyfin server). */
    canAddToPlaylist: Boolean = track.ref.service == org.tegro.yamp.domain.account.Provider.YANDEX,
    /** The account can create a playlist: the picker's «+» row. */
    canCreatePlaylist: Boolean = canAddToPlaylist,
    /** The opened playlist's account can remove from it (REMOVE): "Remove from playlist". */
    canRemoveFromPlaylist: Boolean = true,
    /** The track's own account's provider can favourite tracks (5b): the like row. Hidden, not disabled, when it cannot. */
    canLike: Boolean,
    /** The account the menu's actions go to, shown at the right of the title row; null with one account (D58). */
    accountTag: AccountTag?,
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

    val trackTitle = track.title.ifEmpty { stringResource(R.string.bez_nazvaniya) }
    // A tap outside or a swipe down closes the menu; Back goes one step back (the sheet's own Back would hide it first)
    MenuSheet(
        onDismiss = onDismiss,
        onBack = if (pickerStepsBack) ({ picking = false }) else null
    ) { layout ->
        if (picking) {
            PlaylistPickerSheetBody(
                layout = layout,
                title = trackTitle,
                account = accountTag,
                onBack = if (pickerStepsBack) ({ picking = false }) else null,
                canCreate = canCreatePlaylist,
                onNew = { naming = true },
                playlists = playlists.filter { it.ref != inPlaylist?.ref },
                onPick = {
                    onAddTo(it)
                    onDismiss()
                }
            )
            return@MenuSheet
        }
        // On My Wave: "wave by track" stays inside My Wave; on any other queue the radio row below covers it.
        // Without a radio picker (no switcher host) the old single row stays: wave by track or start radio.
        val topWaveRow = (waveActive || onStartRadio == null) && ownService
        // One order, all «Add…» rows together (§3.7): Play next, Add to end, Add to queue…, Add to playlist, favourite, Start radio,
        // Download, Remove from playlist. Rows that do not apply are not in the list (hidden, never disabled).
        val rows = buildList<@Composable () -> Unit> {
            if (onTrackWave != null && !track.isRadio && topWaveRow) {
                add {
                    ContextMenuItem(
                        if (waveActive) Icons.Rounded.Waves else Icons.Rounded.Sensors,
                        stringResource(if (waveActive) R.string.wave_by_track else R.string.radio_start)
                    ) {
                        onTrackWave()
                        onDismiss()
                    }
                }
            }
            if (fitsActiveQueue) add {
                ContextMenuItem(Icons.Default.SkipNext, stringResource(R.string.track_context_menu_igrat_sleduyuschim)) {
                    onPlayNext()
                    onDismiss()
                }
            }
            if (!track.isRadio) {
                if (fitsActiveQueue) add {
                    ContextMenuItem(Icons.AutoMirrored.Rounded.PlaylistPlay, stringResource(R.string.track_menu_add_to_end)) {
                        onAddToEnd()
                        onDismiss()
                    }
                }
                add {
                    ContextMenuItem(Icons.Rounded.Layers, stringResource(R.string.track_menu_add_to_queue)) {
                        onAddToQueue()
                        onDismiss()
                    }
                }
            }
            if (canAddToPlaylist) add {
                ContextMenuItem(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.track_context_menu_dobavit_v_pleylist)) {
                    picking = true
                }
            }
            if (canLike) add {
                ContextMenuItem(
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
            if (!track.isRadio && onStartRadio != null && ownService) add {
                ContextMenuItem(Icons.Rounded.Sensors, stringResource(R.string.radio_start)) {
                    onStartRadio()
                    onDismiss()
                }
            }
            when (download) {
                TrackDownloadMenu.Hidden -> Unit
                TrackDownloadMenu.Start -> add {
                    ContextMenuItem(Icons.Rounded.Download, stringResource(R.string.download_row)) {
                        onDownload()
                        onDismiss()
                    }
                }
                TrackDownloadMenu.Remove -> add {
                    ContextMenuItem(Icons.Rounded.Delete, stringResource(R.string.download_row_remove)) {
                        onRemoveDownload()
                        onDismiss()
                    }
                }
                is TrackDownloadMenu.Held -> add { ContextMenuItem(Icons.Rounded.DownloadDone, download.text, enabled = false) {} }
            }
            if (inPlaylist != null && canRemoveFromPlaylist) add {
                ContextMenuItem(Icons.Default.PlaylistRemove, stringResource(R.string.track_menu_remove_from_playlist)) {
                    onRemoveFromPlaylist()
                    onDismiss()
                }
            }
        }
        // Artist and album are buttons above the list, no longer rows; none where there is no page to open. The artist's name
        // stays under the title when there is no button for it.
        val artistName = (track.artists.firstOrNull { it.ref != null } ?: track.artists.firstOrNull())?.name.orEmpty()
        val links = buildList {
            if (onOpenArtist != null) add(MenuLink(Icons.Default.Person, artistName) {
                onOpenArtist()
                onDismiss()
            })
            val albumTitle = track.album?.title.orEmpty()
            if (onOpenAlbum != null) add(MenuLink(Icons.Default.Album, albumTitle) {
                onOpenAlbum()
                onDismiss()
            })
        }
        // Scrolls when the sheet is shorter than the rows; the padding is inside the scroll, 8 dp below the last row
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
            MenuSheetHeader(
                layout = layout,
                title = trackTitle,
                account = accountTag,
                cover = { Cover(track.coverUri, Icons.Default.MusicNote, RoundedCornerShape(12.dp), 56.dp) },
                subtitle = if (onOpenArtist == null && track.artists.isNotEmpty()) {
                    {
                        Text(
                            track.artists.joinToString { it.name },
                            color = org.tegro.yamp.presentation.hifi.HiFi.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                } else null,
                links = links
            )
            MenuRows(layout, rows)
        }
    }
}

/**
 * The playlist picker of both menus (the track's and the album / artist's): the header with the back arrow where the picker steps
 * back and the account label with two or more accounts, then the playlists — one column, or two where the window is short — in a
 * list that scrolls. "New playlist" comes first when the account can create one. [playlists] null: loading.
 */
@Composable
internal fun PlaylistPickerSheetBody(
    layout: MenuSheetLayout,
    title: String,
    account: AccountTag?,
    onBack: (() -> Unit)?,
    canCreate: Boolean,
    onNew: () -> Unit,
    playlists: List<Playlist>?,
    onPick: (Playlist) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        MenuSheetHeader(
            layout = layout,
            title = title,
            account = account,
            subtitle = {
                Text(
                    stringResource(R.string.track_context_menu_dobavit_v_pleylist),
                    color = org.tegro.yamp.presentation.hifi.HiFi.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            },
            back = onBack
        )
        LazyVerticalGrid(
            columns = GridCells.Fixed(layout.columns),
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = 8.dp)
        ) {
            if (canCreate) item(key = "new") { NewPlaylistPickerRow(onNew) }
            if (playlists == null) {
                item(key = "loading", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        stringResource(R.string.media_loading), color = org.tegro.yamp.presentation.hifi.HiFi.TextTertiary, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
                    )
                }
            } else {
                items(playlists, key = { it.ref.value }) { playlist -> PlaylistPickerRow(playlist) { onPick(playlist) } }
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
                    model = ImageRequest.Builder(LocalContext.current).cover(playlist.coverUri, CoverSize.Small, org.tegro.yamp.presentation.common.LocalCoverOwner.current).build(),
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
            // 56 dp for a one-line label; a longer one wraps to a second line instead of being cut off (§3.7)
            .padding(horizontal = LocalMenuRowInset.current, vertical = if (big) 22.dp else 16.dp),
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
