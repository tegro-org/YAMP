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
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.RadioSeed
import org.tegro.yamp.presentation.hifi.PanelSide

/** Why the switcher opens. The car asks for the big panel on the driver's side. */
sealed interface QueueSwitcherRequest {
    data class Switch(val car: Boolean = false, val side: PanelSide = PanelSide.RIGHT) : QueueSwitcherRequest

    /**
     * "Add to queue…" for [tracks]; [subtitle] names what is being added (a track, an album). [account]: the page or
     * row it came from, the default of a new queue.
     */
    data class AddTo(val tracks: List<Track>, val subtitle: String, val account: String) : QueueSwitcherRequest {
        val sourceAccount = AccountId(account)

        fun fits(destination: String?): Boolean {
            val owner = destination?.let(::AccountId) ?: return false
            return tracks.isNotEmpty() && tracks.all { it.ref.fitsQueueOf(owner, sourceAccount) }
        }
    }

    /**
     * "Start radio" (D51): the radios to re-seed and "New radio". [track] is the seed track to play first, when
     * the seed is a track.
     */
    data class StartRadio(
        val seed: RadioSeed,
        val track: Track? = null,
        val car: Boolean = false,
        val side: PanelSide = PanelSide.RIGHT,
        /** The page or row it came from: preselected for a new radio, the chips still change it. */
        val account: String
    ) : QueueSwitcherRequest {
        companion object {
            fun of(track: Track, car: Boolean = false, side: PanelSide = PanelSide.RIGHT, account: String) = StartRadio(
                RadioSeed(MediaRef(MediaRef.PROVIDER_YANDEX, MediaRef.KIND_TRACK, track.id), track.title),
                track, car, side, account
            )
        }
    }
}

/** Opens the queue switcher from anywhere in the app; MainScreen provides it (the `LocalTrackMenu` precedent). */
interface QueueSwitcherLauncher {
    fun open(request: QueueSwitcherRequest)
    fun activeDestination(request: QueueSwitcherRequest.AddTo): org.tegro.yamp.domain.queue.PlayQueue?
    fun addToEnd(request: QueueSwitcherRequest.AddTo, expectedId: Long)
}

val LocalQueueSwitcher = staticCompositionLocalOf<QueueSwitcherLauncher?> { null }

/** Never transfer a removed source's pending action to another user. */
internal fun defaultNewAccount(state: QueueSwitcherUiState, request: QueueSwitcherRequest): String? =
    when (request) {
        is QueueSwitcherRequest.AddTo -> state.tagOf(request.account)?.key?.takeIf(request::fits)
        is QueueSwitcherRequest.StartRadio -> state.tagOf(request.account)?.key?.takeIf { AccountId(it).provider == Provider.YANDEX }
        is QueueSwitcherRequest.Switch -> state.activeOwner ?: state.accounts.singleOrNull()?.key
    }

/** What the switcher has open on top of its list. */
private sealed interface QueueDialog {
    data object New : QueueDialog
    data class Assign(val row: QueueRowState) : QueueDialog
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
fun QueueSwitcherHost(viewModel: QueueSwitcherViewModel, snackbar: SnackbarHostState, onSignIn: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val request = state.mode ?: return
    var dialog by remember(request) { mutableStateOf<QueueDialog?>(null) }
    val playlistsVm: org.tegro.yamp.presentation.main.PlaylistsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
    val adding = request as? QueueSwitcherRequest.AddTo
    val radio = request as? QueueSwitcherRequest.StartRadio
    val car = (request as? QueueSwitcherRequest.Switch)?.car == true || radio?.car == true
    val side = (request as? QueueSwitcherRequest.Switch)?.side ?: radio?.side ?: PanelSide.RIGHT
    var keep by remember(request) { mutableStateOf(false) }
    var newAccount by remember(request) { mutableStateOf<String?>(null) }
    val initialAccount = defaultNewAccount(state, request)
    val missingSource = request !is QueueSwitcherRequest.Switch && initialAccount == null
    val missingDestination = newAccount != null && state.tagOf(newAccount) == null
    if (missingSource || missingDestination) {
        androidx.compose.runtime.LaunchedEffect(request) {
            viewModel.close()
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.queue_target_unavailable)) }
        }
        return
    }
    val chosenAccount = newAccount ?: initialAccount
    val addedTo: suspend (String) -> Unit = { name -> snackbar.showSnackbar(resources.getString(R.string.queue_added_to, name)) }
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
                viewModel.startRadioIn(row.id, keep, row.account ?: return@QueueSwitcherSheet)
            } else if (adding != null) {
                val result = viewModel.addTo(row.id, adding)
                scope.launch { if (result.await()) addedTo(row.name) }
            } else if (row.account == null) {
                dialog = QueueDialog.Assign(row)
                return@QueueSwitcherSheet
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
                    viewModel.startRadioIn(null, keep, chosenAccount ?: return@QueueSwitcherSheet)
                    viewModel.close()
                }
                // In the car nothing is typed (D32): the queue is named on the spot and renamed on the phone
                car && chosenAccount != null -> viewModel.create(defaultName, chosenAccount)
                else -> {
                    newAccount = chosenAccount
                    dialog = QueueDialog.New
                }
            }
        }
    )

    when (val open = dialog) {
        null -> Unit
        is QueueDialog.Assign -> LegacyQueueDialog(
            row = open.row,
            accounts = state.radioAccounts.filterNot { it.key in state.plusBlocked },
            onSignIn = { viewModel.close(); onSignIn() },
            onAssign = { owner ->
                val result = viewModel.assignLegacy(open.row.id, owner)
                dialog = null
                scope.launch { if (result.await() && viewModel.state.value.mode === request) viewModel.close() }
            },
            onDismiss = { dialog = null }
        )
        QueueDialog.New -> QueueNameDialog(
            title = stringResource(R.string.queue_new),
            confirmLabel = stringResource(R.string.queue_create),
            hint = if (adding == null) stringResource(R.string.queue_new_hint) else null,
            accounts = if (adding != null) state.addAccounts else state.accounts,
            selectedAccount = chosenAccount,
            onAccount = { newAccount = it },
            onConfirm = { name ->
                val account = chosenAccount ?: return@QueueNameDialog
                if (adding != null) {
                    val result = viewModel.createAndAdd(name, account, adding)
                    scope.launch { if (result.await()) addedTo(name) }
                    viewModel.close()
                } else {
                    viewModel.create(name, account)
                }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        is QueueDialog.Menu -> {
            val copyName = stringResource(R.string.queue_duplicate_name, open.row.name)
            // The queue's owner account must be able to create playlists, else no row (a read-only Jellyfin server)
            val owner = open.row.account?.let(::AccountId)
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
                onSaveAsPlaylist = if (canSave) ({ dialog = QueueDialog.SaveAs(open.row, owner) }) else null,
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
                    val tracks = viewModel.queueTracks(open.row.id, open.owner)
                    if (tracks == null) {
                        snackbar.showSnackbar(resources.getString(R.string.queue_target_unavailable))
                        return@launch
                    }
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
