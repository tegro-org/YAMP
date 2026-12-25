package org.tegro.yamp.presentation.main.components

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.common.CoversOf
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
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
import org.tegro.yamp.R
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.presentation.catalog.Cover
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiProgressBar
import org.tegro.yamp.presentation.hifi.IconPlaque
import org.tegro.yamp.utils.russianQuantityString

/** The name of a row as the board gives it: «Likes · Anna», «Album ‘Night Drive’ · Anna». */
@Composable
internal fun downloadRowTitle(row: DownloadRow): String {
    val origin = row.item.origin
    return when (origin.type) {
        Downloads.LIKES -> stringResource(R.string.download_likes_of, row.accountName)
        Downloads.FAVOURITES -> stringResource(R.string.download_favourites_of, row.accountName)
        else -> org.tegro.yamp.presentation.download.itemLine(origin.type, origin.title) + " · " + row.accountName
    }
}

private fun rowIcon(type: String): ImageVector = when (type) {
    Downloads.LIKES -> Icons.Rounded.Favorite
    Downloads.FAVOURITES -> Icons.Rounded.Star
    Downloads.ALBUM -> Icons.Rounded.Album
    Downloads.ARTIST -> Icons.Rounded.Person
    Downloads.PLAYLIST -> Icons.Rounded.QueueMusic
    Downloads.FOLDER -> Icons.Rounded.Folder
    else -> Icons.Rounded.MusicNote
}

/** What stands under a row's title: «168 tracks», «11 of 12», or the song's artist. A running item shows its progress instead. */
@Composable
private fun downloadRowCount(row: DownloadRow): String {
    val item = row.item
    return when {
        item.origin.type == Downloads.SONG -> item.origin.subtitle.orEmpty()
        item.pending > 0 -> stringResource(R.string.download_row_progress, item.done, item.total)
        item.done < item.total -> stringResource(R.string.download_count_of, item.done, item.total)
        else -> russianQuantityString(item.total, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
    }
}

/**
 * The Downloads section of Settings → Storage (canvas `p5-st-downloads`): today's three rows kept in place, then the Storage row
 * (the total and «Remove all») and one row per item, each with its size; a tap opens its details.
 */
@Composable
internal fun ColumnScope.DownloadsGroups(state: SettingsUiState, actions: SettingsActions, onOpen: (Long) -> Unit, onRemoveAll: () -> Unit) {
    SettingsGroup(stringResource(R.string.settings_group_downloads)) {
        SettingsRow(icon = Icons.Rounded.CloudDownload, title = stringResource(R.string.settings_download_all), onClick = actions.onDownloadAll)
        SettingsRow(
            icon = Icons.Rounded.UploadFile,
            title = stringResource(R.string.settings_upgrade_downloads),
            subtitle = stringResource(R.string.settings_upgrade_downloads_hint),
            onClick = actions.onUpgradeDownloads
        )
        if (state.storage.cardAvailable || state.storage.onCard) {
            SegmentedRow(Icons.Rounded.SdCard, stringResource(R.string.settings_storage_place)) {
                org.tegro.yamp.presentation.hifi.HiFiSegmented(
                    options = listOf(stringResource(R.string.settings_storage_internal), stringResource(R.string.settings_storage_card)),
                    selectedIndex = if (state.storage.onCard) 1 else 0,
                    onSelect = { if (state.storage.moving == null) actions.onDownloadsOnCardChange(it == 1) },
                    fontSize = 13.sp
                )
                Spacer(Modifier.heightIn(min = 10.dp))
                val moving = state.storage.moving
                Text(
                    when {
                        moving != null -> stringResource(R.string.settings_storage_moving, moving.first, moving.second)
                        !state.storage.cardAvailable -> stringResource(R.string.settings_storage_card_missing)
                        else -> stringResource(R.string.settings_storage_card_note, formatSize(state.storage.cardFreeBytes))
                    },
                    color = HiFi.TextSecondary, fontSize = 13.sp, lineHeight = 18.sp
                )
            }
        }
    }
    val downloads = state.downloads
    SettingsGroup(null) {
        SettingsRow(
            icon = Icons.Rounded.Storage,
            title = stringResource(R.string.settings_storage),
            subtitle = stringResource(R.string.settings_storage_value, formatSize(downloads.totalBytes)) +
                if (downloads.cardOut > 0) "\n" + androidx.compose.ui.res.pluralStringResource(R.plurals.settings_downloads_card_out, downloads.cardOut, downloads.cardOut) else "",
            chevron = false,
            onClick = null,
            trailing = {
                if (downloads.totalBytes > 0 || downloads.rows.isNotEmpty()) {
                    TextButton(onClick = onRemoveAll) {
                        Text(stringResource(R.string.settings_downloads_remove_all), color = HiFi.Danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        )
        downloads.rows.forEach { row -> DownloadRowView(row) { onOpen(row.id) } }
    }
}

@Composable
private fun DownloadRowView(row: DownloadRow, onClick: () -> Unit) {
    val item = row.item
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RowArt(item.origin.type, item.origin.coverUrl, item.origin.account)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(downloadRowTitle(row), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(downloadRowCount(row), color = HiFi.TextTertiary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (item.pending > 0 && item.total > 0) {
                Spacer(Modifier.size(4.dp))
                HiFiProgressBar({ item.done.toFloat() / item.total }, Modifier.fillMaxWidth(0.8f), height = 3.dp)
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(formatSize(item.bytes), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = Color.White.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun RowArt(type: String, coverUrl: String?, account: String) {
    val shape = if (type == Downloads.ARTIST) CircleShape else RoundedCornerShape(10.dp)
    when (type) {
        Downloads.LIKES, Downloads.FAVOURITES -> IconPlaque(rowIcon(type), size = 40.dp)
        else -> CoversOf(AccountId(account)) { Cover(coverUrl, rowIcon(type), shape, 40.dp) }
    }
}

/**
 * An opened row (canvas `p5-st-details`): what it is, then its songs with their sizes, read-only (no removal per song; a failed one
 * keeps «Retry»), and «Remove download» for the whole row.
 */
@Composable
internal fun ColumnScope.DownloadDetails(row: DownloadRow, actions: SettingsActions, onBack: (() -> Unit)?, onRemove: () -> Unit) {
    val tracks by produceState(emptyList<DownloadTrackRow>(), row.id, row.item.done, row.item.failed, row.item.pending) {
        value = actions.downloadTracks(row.id)
    }
    val item = row.item
    if (onBack != null) {
        Row(Modifier.padding(top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            GlassCircleButton(onClick = onBack, contentDescription = stringResource(R.string.cd_nazad)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Text(item.origin.title.ifEmpty { downloadRowTitle(row) }, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        RowArt(item.origin.type, item.origin.coverUrl, item.origin.account)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(downloadRowTitle(row), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(row.accountName, color = HiFi.TextSecondary, fontSize = 13.sp, maxLines = 1)
            Text(downloadRowCount(row) + " · " + formatSize(item.bytes), color = HiFi.TextTertiary, fontSize = 13.sp, maxLines = 1)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        tracks.forEach { track ->
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                CoversOf(AccountId(item.origin.account)) { Cover(track.coverUrl, Icons.Rounded.MusicNote, RoundedCornerShape(8.dp), 46.dp) }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(track.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    when {
                        track.failed -> Text(stringResource(R.string.download_track_failed), color = HiFi.Danger, fontSize = 13.sp, maxLines = 1)
                        track.waiting -> Text(stringResource(R.string.download_track_waiting), color = HiFi.TextTertiary, fontSize = 13.sp, maxLines = 1)
                        else -> Text(track.artist, color = HiFi.TextTertiary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                when {
                    track.failed -> TextButton(onClick = { actions.onRetryDownload(track.trackId) }) {
                        Text(stringResource(R.string.download_retry), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    track.waiting -> Unit
                    else -> Text(formatSize(track.bytes), color = HiFi.TextTertiary, fontSize = 13.sp, maxLines = 1)
                }
            }
        }
    }
    Spacer(Modifier.size(16.dp))
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .clickable(role = Role.Button, onClick = onRemove)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(Icons.Rounded.Delete, contentDescription = null, tint = HiFi.Danger, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.download_row_remove), color = HiFi.Danger, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** «Remove all» (canvas `p5-st-remove-all`): the total freed and the accounts whose auto-download goes off. */
@Composable
internal fun RemoveAllDialog(state: DownloadsUi, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val text = buildString {
        append(stringResource(R.string.download_remove_frees, formatSize(state.totalBytes)))
        if (state.autoOffNames.isNotEmpty()) {
            append("\n\n")
            append(stringResource(R.string.download_remove_all_off, state.autoOffNames.joinToString(", ")))
        }
    }
    ConfirmDialog(
        title = stringResource(R.string.download_remove_all_title),
        text = text,
        confirm = stringResource(R.string.download_remove_action),
        onConfirm = onConfirm,
        onDismiss = onDismiss
    )
}
