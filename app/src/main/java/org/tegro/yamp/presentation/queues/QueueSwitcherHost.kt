package org.tegro.yamp.presentation.queues

import androidx.compose.material3.SnackbarHostState
import org.tegro.yamp.domain.queue.fitsQueueOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.tegro.yamp.R
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.RadioSeed
import org.tegro.yamp.presentation.hifi.PanelSide

/** Why the switcher opens. The car asks for the big panel on the driver's side. */
sealed interface QueueSwitcherRequest {
    data class Switch(val car: Boolean = false, val side: PanelSide = PanelSide.RIGHT) : QueueSwitcherRequest

    /**
     * "Add to queue…" for [tracks]; [subtitle] names what is being added (a track, an album). [account]: the surface it
     * came from, whose tracks they are and the default of a new queue.
     */
    data class AddTo(val tracks: List<Track>, val subtitle: String, val account: org.tegro.yamp.domain.account.AccountId) : QueueSwitcherRequest {
        /** Whether the user may add every one of [tracks] to a queue of [queueAccount] (D124). */
        fun fits(queueAccount: String?): Boolean =
            tracks.all { it.ref.fitsQueueOf(queueAccount?.let { key -> org.tegro.yamp.domain.account.AccountId(key) }, account) }
    }

    /**
     * "Start radio" (D51): the radios to re-seed and "New radio". [track] is the seed track to play first, when
     * the seed is a track.
     */
    data class StartRadio(
        val seed: RadioSeed,
        /** The surface it came from: preselected for a new radio, the chips still change it. */
        val account: org.tegro.yamp.domain.account.AccountId,
        val track: Track? = null,
        val car: Boolean = false,
        val side: PanelSide = PanelSide.RIGHT
    ) : QueueSwitcherRequest {
        companion object {
            fun of(track: Track, account: org.tegro.yamp.domain.account.AccountId, car: Boolean = false, side: PanelSide = PanelSide.RIGHT) = StartRadio(
                RadioSeed(MediaRef(MediaRef.PROVIDER_YANDEX, MediaRef.KIND_TRACK, track.id), track.title),
                account, track, car, side
            )
        }
    }
}

/** Opens the queue switcher from anywhere in the app; MainScreen provides it (the `LocalTrackMenu` precedent). */
fun interface QueueSwitcherLauncher {
    fun open(request: QueueSwitcherRequest)
}

val LocalQueueSwitcher = staticCompositionLocalOf<QueueSwitcherLauncher?> { null }

/**
 * The account a new queue or radio starts on: the request's own (the surface's) while it is signed in and fits — one
 * whose queues can hold the tracks for "Add to queue…" (D84) —, else the active queue's, else the first that fits. A radio chooses among the accounts that can start one only ([QueueSwitcherUiState.radioAccounts]), so it is
 * null without any. Pure; unit-tested.
 */
internal fun defaultNewAccount(state: QueueSwitcherUiState, request: QueueSwitcherRequest): String? {
    if (request is QueueSwitcherRequest.StartRadio) {
        val offered = state.radioAccounts.map { it.key }
        val own = request.account.value
        return own.takeIf { it in offered } ?: state.activeQueueAccount?.takeIf { it in offered } ?: offered.firstOrNull()
    }
    val adding = request as? QueueSwitcherRequest.AddTo
    val usable = adding?.account?.value?.takeIf { key -> state.tagOf(key) != null && adding.fits(key) }
    return usable ?: state.activeQueueAccount?.takeIf { adding == null || adding.fits(it) }
        ?: state.addAccounts.firstOrNull()?.key ?: state.activeQueueAccount
}

/** What the switcher has open on top of its list. */
private sealed interface QueueDialog {
    data object New : QueueDialog
    data class Menu(val row: QueueRowState, val removed: Boolean = false) : QueueDialog

    /** A removed account's queue opened (D62): its tracks, unavailable; nothing plays. */
    data class Removed(val row: QueueRowState) : QueueDialog
    data class Rename(val row: QueueRowState) : QueueDialog
    data class Delete(val row: QueueRowState) : QueueDialog

    /** "Save as playlist" (5a-4): the name of the new playlist, asked with the queue's own name filled in. */
    data class SaveAs(val row: QueueRowState, val owner: org.tegro.yamp.domain.account.AccountId) : QueueDialog
}

/**
 * The queue switcher and the "Add to queue…" picker, drawn once in MainScreen. The open request lives in the
 * ViewModel, so a turn of the phone re-draws the sheet as a panel with nothing lost.
 */
@Composable
fun QueueSwitcherHost(viewModel: QueueSwitcherViewModel, snackbar: SnackbarHostState) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val request = state.mode ?: return
    var dialog by remember(request) { mutableStateOf<QueueDialog?>(null) }
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val playlistsVm: org.tegro.yamp.presentation.main.PlaylistsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
    val adding = request as? QueueSwitcherRequest.AddTo
    val radio = request as? QueueSwitcherRequest.StartRadio
    val car = (request as? QueueSwitcherRequest.Switch)?.car == true || radio?.car == true
    val side = (request as? QueueSwitcherRequest.Switch)?.side ?: radio?.side ?: PanelSide.RIGHT
    var keep by remember(request) { mutableStateOf(false) }
    // The account of a new queue or radio (D57): the page's it was opened from, else the active queue's, until the
    // user picks another
    var newAccount by remember(request) { mutableStateOf<String?>(null) }
    val chosenAccount = newAccount ?: defaultNewAccount(state, request)
    val addedTo = { name: String -> scope.launch { snackbar.showSnackbar(resources.getString(R.string.queue_added_to, name)) } }
    val defaultName = stringResource(R.string.queue_default_name, state.queues.size + 1)

    QueueSwitcherSheet(
        state = state,
        car = car,
        side = side,
        onDismiss = viewModel::close,
        keepHistory = keep,
        onKeepHistory = { keep = it },
        newAccount = chosenAccount,
        onNewAccount = { newAccount = it },
        onRemoved = { row -> dialog = QueueDialog.Removed(row) },
        onRemovedMenu = { row -> dialog = QueueDialog.Menu(row, removed = true) },
        onOfflineMix = { row ->
            viewModel.playOfflineMix(row.account)
            viewModel.close()
        },
        onSelect = { row ->
            if (radio != null) {
                viewModel.reseedRadio(row.id, keep)
            } else if (adding != null) {
                viewModel.addTo(row.id)
                addedTo(row.name)
            } else {
                viewModel.switchTo(row.id)
            }
            viewModel.close()
        },
        onLongPress = if (car || radio != null) null else ({ row -> dialog = QueueDialog.Menu(row) }),
        onNew = {
            when {
                // A radio is named after its seed: nothing to type
                radio != null -> {
                    chosenAccount?.let { viewModel.newRadio(it, keep) }
                    viewModel.close()
                }
                // In the car nothing is typed (D32): the queue is named on the spot and renamed on the phone
                car -> chosenAccount?.let { viewModel.create(defaultName, org.tegro.yamp.domain.account.AccountId(it)) }
                else -> dialog = QueueDialog.New
            }
        }
    )

    when (val open = dialog) {
        null -> Unit
        QueueDialog.New -> QueueNameDialog(
            title = stringResource(R.string.queue_new),
            confirmLabel = stringResource(R.string.queue_create),
            hint = if (adding == null) stringResource(R.string.queue_new_hint) else null,
            accounts = if (adding != null) state.addAccounts else state.accounts,
            selectedAccount = chosenAccount,
            onAccount = { newAccount = it },
            onConfirm = { name ->
                chosenAccount?.let { key ->
                    val account = org.tegro.yamp.domain.account.AccountId(key)
                    if (adding != null) {
                        viewModel.createAndAdd(name, account)
                        addedTo(name)
                        viewModel.close()
                    } else {
                        viewModel.create(name, account)
                    }
                }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        is QueueDialog.Menu -> {
            val copyName = stringResource(R.string.queue_duplicate_name, open.row.name)
            // The queue's owner account must be able to create playlists, else no row (a read-only Jellyfin server)
            val owner = open.row.account?.let { org.tegro.yamp.domain.account.AccountId(it) }
            val canSave = !open.removed && owner != null && org.tegro.yamp.domain.provider.PlaylistOp.CREATE in playlistsVm.supports(owner)
            QueueMenuSheet(
                // The live row, so the Keep switch follows its own taps
                row = state.queues.firstOrNull { it.id == open.row.id } ?: open.row,
                side = side,
                onRename = { dialog = QueueDialog.Rename(open.row) },
                onDuplicate = {
                    viewModel.duplicate(open.row.id, copyName)
                    dialog = null
                },
                onClear = {
                    viewModel.clear(open.row.id)
                    dialog = null
                },
                onDelete = { dialog = QueueDialog.Delete(open.row) },
                onKeepHistory = { on -> viewModel.setKeepHistory(open.row.id, on) },
                onSaveAsPlaylist = if (canSave && owner != null) ({ dialog = QueueDialog.SaveAs(open.row, owner) }) else null,
                removed = open.removed,
                mark = if (open.removed) state.removedTagOf(open.row.account) else null,
                removedAccountName = open.row.account?.let { state.removedNames[it] },
                onDismiss = { dialog = null }
            )
        }
        is QueueDialog.Removed -> {
            val view by produceState<RemovedQueueView?>(null, open.row.id) { value = viewModel.removedQueue(open.row.id) }
            RemovedQueueSheet(
                row = open.row,
                mark = state.removedTagOf(open.row.account),
                view = view,
                side = side,
                removedAccountName = open.row.account?.let { state.removedNames[it] },
                onQueues = { dialog = null },
                onDismiss = viewModel::close
            )
        }
        is QueueDialog.Rename -> QueueNameDialog(
            title = stringResource(R.string.queue_rename),
            confirmLabel = stringResource(R.string.queue_rename),
            initialName = open.row.name,
            selectedAccount = null, // a rename picks no account
            onConfirm = { name ->
                viewModel.rename(open.row.id, name)
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        is QueueDialog.SaveAs -> org.tegro.yamp.presentation.main.components.PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            initialName = open.row.name,
            onConfirm = { title ->
                dialog = null
                scope.launch {
                    val tracks = viewModel.queueTracks(open.row.id).orEmpty()
                    val result = playlistsVm.saveQueueAsPlaylist(open.owner, title, tracks)
                    savedMessage(resources, title, result)?.let { snackbar.showSnackbar(it) }
                }
            },
            onDismiss = { dialog = null }
        )
        is QueueDialog.Delete -> DeleteQueueDialog(
            name = open.row.name,
            trackCount = open.row.total,
            onConfirm = {
                viewModel.delete(open.row.id)
                dialog = null
            },
            onDismiss = { dialog = null }
        )
    }
}

/** What the snackbar says after "Save as playlist": all saved, or how many of the queue's tracks fitted; failures were said already. */
internal fun savedMessage(
    resources: android.content.res.Resources,
    title: String,
    result: org.tegro.yamp.presentation.main.SaveAsPlaylistResult
): String? = when (result) {
    org.tegro.yamp.presentation.main.SaveAsPlaylistResult.NotSaved -> null
    is org.tegro.yamp.presentation.main.SaveAsPlaylistResult.Saved ->
        if (result.saved == result.total) resources.getString(R.string.playlist_msg_created, title)
        else resources.getQuantityString(R.plurals.playlist_msg_saved_partial, result.total, result.saved, result.total)
}
