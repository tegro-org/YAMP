package org.tegro.yamp.presentation.download

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.tegro.yamp.R
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiActivityIndicator
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind
import org.tegro.yamp.utils.russianQuantityString

/** The dialogs and messages of the download flows, drawn once for the whole screen (the menus only ask the view model). */
@Composable
fun DownloadHost(vm: DownloadsViewModel, snackbar: SnackbarHostState) {
    val ask by vm.ask.collectAsStateWithLifecycle()
    val refused = stringResource(R.string.playlist_msg_unavailable)
    val failed = stringResource(R.string.media_load_failed)
    val nothing = stringResource(R.string.download_msg_nothing)
    LaunchedEffect(vm) {
        vm.messages.collect { message ->
            snackbar.showSnackbar(
                when (message) {
                    DownloadMessage.REFUSED -> refused
                    DownloadMessage.LOAD_FAILED -> failed
                    DownloadMessage.NOTHING -> nothing
                }
            )
        }
    }
    when (val current = ask) {
        null -> Unit
        is DownloadAsk.Counting -> CountingDialog(current, vm::dismiss)
        is DownloadAsk.Size -> SizeDialog(current, { vm.confirm(current) }, vm::dismiss)
        is DownloadAsk.CancelRun -> CancelRunDialog(current, vm::accountName, { vm.stopKeep(current) }, { vm.stopRemove(current) }, vm::dismiss)
        is DownloadAsk.Remove -> RemoveDialog(current, vm::accountName, { vm.confirmRemove(current) }, vm::dismiss)
    }
}

/** "Counting…" while the item expands (board `p5-dl-counting`). */
@Composable
internal fun CountingDialog(ask: DownloadAsk.Counting, onCancel: () -> Unit) {
    HiFiAlertDialog(
        onDismissRequest = onCancel,
        title = ask.title,
        confirm = { HiFiDialogAction(stringResource(R.string.queue_cancel), onCancel, HiFiDialogActionKind.Quiet) }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HiFiActivityIndicator(size = 20.dp)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.download_counting), fontSize = 14.sp)
        }
    }
}

/** "6 tracks, about 46 MB" with what is already there and the free space; too big: only Close (boards `p5-dl-size`, `p5-dl-low`). */
@Composable
internal fun SizeDialog(ask: DownloadAsk.Size, onDownload: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val plan = ask.plan
    val tracks = russianQuantityString(plan.tracks, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = ask.title,
        dismiss = if (plan.fits) {
            { HiFiDialogAction(stringResource(R.string.queue_cancel), onDismiss, HiFiDialogActionKind.Quiet) }
        } else null,
        confirm = {
            if (plan.fits) HiFiDialogAction(stringResource(R.string.download_row), onDownload)
            else HiFiDialogAction(stringResource(R.string.download_close), onDismiss)
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.download_size_line, tracks, size(plan.bytes)), color = androidx.compose.ui.graphics.Color.White, fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            if (plan.fits) {
                if (plan.onDevice > 0) Text(pluralStringResource(R.plurals.download_already, plan.onDevice, plan.onDevice), fontSize = 14.sp)
                Text(stringResource(R.string.download_free, size(plan.freeBytes)), fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.download_mobile_too), color = HiFi.TextTertiary, fontSize = 12.sp)
            } else {
                Text(stringResource(R.string.download_not_enough, size(plan.freeBytes)), color = HiFi.Warning, fontSize = 14.sp)
            }
        }
    }
}

/** What a download is called in the prompt's second line: "Playlist ‘Road trip’ · Anna", "Likes · Anna". */
@Composable
private fun cancelLine(accountName: (AccountId) -> String, ask: DownloadAsk.CancelRun): String {
    val lines = ask.items.zip(ask.names).map { (item, name) ->
        val account = accountName(AccountId(item.origin.account))
        when (item.origin.type) {
            Downloads.LIKES -> stringResource(R.string.download_likes_of, account)
            Downloads.FAVOURITES -> stringResource(R.string.download_favourites_of, account)
            else -> itemLine(item.origin.type, name) + " · " + account
        }
    }
    return lines.joinToString("; ")
}

@Composable
internal fun itemLine(type: String, name: String): String = stringResource(
    when (type) {
        Downloads.ALBUM -> R.string.download_item_album
        Downloads.ARTIST -> R.string.download_item_artist
        Downloads.PLAYLIST -> R.string.download_item_playlist
        Downloads.FOLDER -> R.string.download_item_folder
        else -> R.string.download_item_song
    },
    name
)

@Composable
internal fun typeLine(type: String, name: String): String = stringResource(
    when (type) {
        Downloads.ALBUM -> R.string.download_type_album
        Downloads.ARTIST -> R.string.download_type_artist
        Downloads.PLAYLIST -> R.string.download_type_playlist
        Downloads.FOLDER -> R.string.download_type_folder
        else -> R.string.download_type_song
    },
    name
)

/** Cancel in a first run (boards `p5-dl-cancel-item`, `p5-dl-cancel-likes`): stop and keep, remove all, dismiss = it goes on. */
@Composable
internal fun CancelRunDialog(
    ask: DownloadAsk.CancelRun,
    accountName: (AccountId) -> String,
    onKeep: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit
) {
    val likes = ask.items.filter { it.isLikes }
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.download_stop_title),
        confirm = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HiFiDialogAction(stringResource(R.string.download_stop_keep), onKeep)
                HiFiDialogAction(stringResource(R.string.download_stop_remove), onRemove, HiFiDialogActionKind.Danger)
            }
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(cancelLine(accountName, ask), color = HiFi.TextTertiary, fontSize = 13.sp)
            Text(stringResource(R.string.download_stop_later), fontSize = 14.sp)
            likes.forEach { item ->
                val name = accountName(AccountId(item.origin.account))
                Text(stringResource(if (item.origin.type == Downloads.FAVOURITES) R.string.download_stop_favourites_off else R.string.download_stop_likes_off, name), fontSize = 14.sp)
            }
        }
    }
}

/** «Remove download» confirmed (the titles name the download; the account stands below). */
@Composable
internal fun RemoveDialog(ask: DownloadAsk.Remove, accountName: (AccountId) -> String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val origin = ask.item.origin
    val account = accountName(AccountId(origin.account))
    val title = when (origin.type) {
        Downloads.ALBUM -> stringResource(R.string.download_remove_album, ask.name)
        Downloads.ARTIST -> stringResource(R.string.download_remove_artist, ask.name)
        Downloads.PLAYLIST -> stringResource(R.string.download_remove_playlist, ask.name)
        Downloads.FOLDER -> stringResource(R.string.download_remove_folder, ask.name)
        Downloads.LIKES -> stringResource(R.string.download_remove_likes)
        Downloads.FAVOURITES -> stringResource(R.string.download_remove_favourites)
        else -> stringResource(R.string.download_remove_song, ask.name)
    }
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        dismiss = { HiFiDialogAction(stringResource(R.string.queue_cancel), onDismiss, HiFiDialogActionKind.Quiet) },
        confirm = { HiFiDialogAction(stringResource(R.string.download_remove_action), onConfirm, HiFiDialogActionKind.Danger) }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(account, color = HiFi.TextTertiary, fontSize = 13.sp)
            Text(stringResource(R.string.download_remove_frees, Formatter.formatShortFileSize(context, ask.freed)), fontSize = 14.sp)
            Text(stringResource(R.string.download_remove_keeps), fontSize = 14.sp)
            if (ask.item.isLikes) Text(stringResource(R.string.download_remove_likes_off, account), fontSize = 14.sp)
        }
    }
}

/**
 * «Downloaded with Album ‘A’ and Likes»: the holders of a track this account has an item or likes for, named; null when only its own
 * single-song entry (or nothing) holds it. A single-song entry is not named: the item that holds it says it all.
 */
@Composable
fun heldText(holders: List<org.tegro.yamp.data.cache.DownloadOriginEntity>): String? {
    val named = holders.filter { it.type != Downloads.SONG }.map {
        when (it.type) {
            Downloads.LIKES -> stringResource(R.string.download_type_likes)
            Downloads.FAVOURITES -> stringResource(R.string.download_type_favourites)
            else -> typeLine(it.type, it.title)
        }
    }
    if (named.isEmpty()) return null
    val joined = if (named.size == 1) named.single() else stringResource(R.string.download_held_and, named.dropLast(1).joinToString(", "), named.last())
    return stringResource(R.string.download_held_with, joined)
}
