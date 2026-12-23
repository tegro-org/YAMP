package org.tegro.yamp.presentation.main

import org.tegro.yamp.domain.queue.fitsQueueOf
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.tegro.yamp.R
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.data.updater.UpdateCheckResult
import org.tegro.yamp.presentation.account.AccountManagementUi
import org.tegro.yamp.presentation.account.AccountQualityUi
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.account.isHeadUnitWidth
import org.tegro.yamp.presentation.sources.LocalSourcesHost
import org.tegro.yamp.presentation.sources.LocalStart
import org.tegro.yamp.presentation.account.AccountViewModel
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.presentation.crash.CrashLogDialog
import org.tegro.yamp.presentation.crash.CrashLogViewModel
import org.tegro.yamp.presentation.main.components.TrackContextMenu
import org.tegro.yamp.presentation.queues.LocalQueueSwitcher
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest
import org.tegro.yamp.presentation.update.UpdateDialog
import org.tegro.yamp.presentation.update.UpdateViewModel
import kotlinx.coroutines.launch

/** What the track menu was opened for; [pickPlaylist] goes straight to the playlist picker. */
internal data class TrackMenuRequest(
    val track: Track,
    val playlist: Playlist?,
    val pickPlaylist: Boolean,
    val account: org.tegro.yamp.domain.account.AccountId,
    val queueId: Long?
)

/** "⋮" on any track, or the player's "add to playlist". */
@Composable
internal fun TrackMenuHost(
    request: TrackMenuRequest,
    viewModel: MainViewModel,
    playlistsVm: PlaylistsViewModel,
    catalogVm: CatalogViewModel,
    /** The liked ids of the request's account. */
    likedTrackIds: Set<String>,
    snackbar: SnackbarHostState,
    scope: kotlinx.coroutines.CoroutineScope,
    onDismiss: () -> Unit,
    onLeavePlayer: () -> Unit
) {
    val pickerPlaylists by playlistsVm.pickerPlaylists.collectAsStateWithLifecycle()
    val account = request.account
    val rowAccount = account.value
    val tags by viewModel.accountTags.collectAsStateWithLifecycle()
    if (tags.none { it.key == rowAccount }) {
        LaunchedEffect(request) { onDismiss() }
        return
    }
    val queue = viewModel.activeQueue.collectAsStateWithLifecycle().value?.queue?.takeIf { it.id == request.queueId }
    val destination = queue?.account?.let { org.tegro.yamp.domain.account.AccountId(it) }
    // The picker lists the target account's playlists, whichever provider it is (D84)
    LaunchedEffect(request.track.ref, account) { playlistsVm.loadPickerFor(request.track, account) }
    val playlists = pickerPlaylists?.takeIf { it.account == account }?.playlists.orEmpty()
    val playNextDone = stringResource(R.string.track_menu_play_next_done)
    val track = request.track
    val queueSwitcher = LocalQueueSwitcher.current
    val downloadsVm: org.tegro.yamp.presentation.download.DownloadsViewModel = androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel()
    val downloadStates by downloadsVm.states.collectAsStateWithLifecycle()
    val downloadAccount = downloadsVm.accountFor(track, account)
    val holders by androidx.compose.runtime.produceState(emptyList<org.tegro.yamp.data.cache.DownloadOriginEntity>(), downloadAccount, track, downloadStates) {
        value = downloadAccount?.let { downloadsVm.holdersOf(it, track.id) }.orEmpty()
    }
    val held = org.tegro.yamp.presentation.download.heldText(holders)
    val downloadMenu = when {
        downloadAccount == null || downloadAccount.provider == org.tegro.yamp.domain.account.Provider.LOCAL || track.isRadio ->
            org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Hidden
        holders.isEmpty() -> org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Start
        held == null -> org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Remove
        else -> org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Held(held)
    }
    val trackLabel = listOfNotNull(track.title.ifEmpty { null }, track.artists.joinToString { it.name }.takeIf { it.isNotBlank() }).joinToString(" · ")
    TrackContextMenu(
        track = track,
        inPlaylist = request.playlist,
        ownerName = viewModel.markOf(tags, rowAccount)?.name,
        destinationName = queue?.takeIf { it.account != rowAccount }?.name,
        playlists = playlists,
        isLiked = track.id in likedTrackIds,
        startWithPlaylists = request.pickPlaylist,
        onDismiss = onDismiss,
        onPlayNext = {
            queue?.let {
                val change = viewModel.enqueueNext(track, account, it.id)
                scope.launch { if (change.await()) snackbar.showSnackbar(playNextDone) }
            }
        },
        onToggleLike = { viewModel.toggleLike(track, request.account) },
        onAddTo = { playlistsVm.addTracks(it, listOf(track), account) },
        onCreatePlaylist = { playlistsVm.createWith(it, listOf(track), account) },
        canLike = org.tegro.yamp.presentation.main.components.LocalTrackHearts.current.canHeart(track, request.account),
        canAddToPlaylist = playlistsVm.canAddToPlaylist(track, account),
        canCreatePlaylist = playlistsVm.canCreatePlaylist(org.tegro.yamp.domain.queue.MediaRef.parse(track.ref.value), account),
        canRemoveFromPlaylist = request.playlist?.let { org.tegro.yamp.domain.provider.PlaylistOp.REMOVE in playlistsVm.supportsOf(account, it.ref) } ?: false,
        onRemoveFromPlaylist = { request.playlist?.let { playlistsVm.removeTrack(it, track.id, account = account) } },
        onTrackWave = { viewModel.waveOrRadio(track, account) { queueSwitcher?.open(QueueSwitcherRequest.StartRadio.of(track, account = rowAccount)) } },
        waveActive = queue?.kind == org.tegro.yamp.domain.queue.QueueKind.WAVE && destination == account,
        onStartRadio = queueSwitcher?.let { switcher -> { switcher.open(QueueSwitcherRequest.StartRadio.of(track, account = rowAccount)) } },
        onAddToEnd = { queue?.let { viewModel.addToEnd(listOf(track), account, it.id) } },
        onAddToQueue = { queueSwitcher?.open(QueueSwitcherRequest.AddTo(listOf(track), trackLabel, rowAccount)) },
        fitsActiveQueue = queue?.acceptsActiveEdits == true &&
            track.ref.fitsQueueOf(destination, account),
        onOpenArtist = if (track.artists.any { it.ref != null && it.name.isNotBlank() }) {
            {
                onLeavePlayer()
                catalogVm.openTrackArtist(track, account)
            }
        } else null,
        download = downloadMenu,
        onDownload = { downloadAccount?.let { downloadsVm.downloadSong(it, track) } },
        onRemoveDownload = { holders.firstOrNull { it.type == org.tegro.yamp.data.cache.Downloads.SONG }?.let(downloadsVm::askRemove) },
        onOpenAlbum = if (track.album?.ref != null) {
            {
                onLeavePlayer()
                catalogVm.openTrackAlbum(track, account)
            }
        } else null
    )
}

/** The in-app update offer, while one is available. */
@Composable
internal fun UpdateHost(updateVm: UpdateViewModel) {
    val result by updateVm.checkResult.collectAsStateWithLifecycle()
    val progress by updateVm.downloadProgress.collectAsStateWithLifecycle()
    val status by updateVm.statusMessage.collectAsStateWithLifecycle()
    val mismatch by updateVm.isSignatureMismatch.collectAsStateWithLifecycle()
    val update = result as? UpdateCheckResult.UpdateAvailable ?: return
    UpdateDialog(
        updateInfo = update,
        downloadProgress = progress,
        statusMessage = status,
        hasInstallPermission = updateVm.canRequestPackageInstalls,
        isSignatureMismatch = mismatch,
        onRequestPermission = { updateVm.openInstallPermissionSettings() },
        onStartDownload = { updateVm.startDownload(update.apkDownloadUrl) },
        onInstall = { updateVm.installDownloaded(forceSystemInstall = true) },
        onShareOrSave = { updateVm.shareOrSaveDownloadedApk() },
        onDismiss = { updateVm.dismiss() },
        onSkip = { updateVm.skip() }
    )
}

/** The same per-account controls are available from Settings and the player. */
@Composable
private fun accountQualityUi(accountVm: AccountViewModel): AccountQualityUi {
    val qualityChoices by accountVm.qualityChoices.collectAsStateWithLifecycle()
    val globalCompatible by accountVm.globalCompatible.collectAsStateWithLifecycle()
    val nowMetered by accountVm.nowMetered.collectAsStateWithLifecycle()
    val autoDownloads by accountVm.autoDownloads.collectAsStateWithLifecycle()
    val globalAutoDownload by accountVm.globalAutoDownload.collectAsStateWithLifecycle()
    val plusBlocked by accountVm.plusBlocked.collectAsStateWithLifecycle()
    val allowWithoutPlus by accountVm.allowWithoutPlus.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    return AccountQualityUi(
        choices = qualityChoices,
        global = globalCompatible,
        nowMetered = nowMetered,
        onSet = { account, metered, choice -> accountVm.setQuality(account, metered, choice) },
        onOpenWifi = {
            runCatching {
                context.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        },
        autoDownloads = autoDownloads,
        globalAuto = globalAutoDownload,
        onSetAuto = accountVm::setAutoDownload,
        blocked = plusBlocked,
        allowWithoutPlus = allowWithoutPlus
    )
}

@Composable
internal fun accountManagementUi(
    accountVm: AccountViewModel,
    wheelLeft: Boolean,
    onAddAccount: () -> Unit,
    onGroupQueuesChange: (Boolean) -> Unit
): AccountManagementUi {
    val directory by accountVm.directory.collectAsStateWithLifecycle()
    val accounts by accountVm.allAccounts.collectAsStateWithLifecycle()
    val jellyfin by accountVm.jellyfinRows.collectAsStateWithLifecycle()
    val overview by accountVm.localOverview.collectAsStateWithLifecycle()
    val local = directory.firstOrNull { it.provider == org.tegro.yamp.domain.account.Provider.LOCAL }?.let { account ->
        val (sub, status) = org.tegro.yamp.presentation.sources.localAccountLines(overview)
        org.tegro.yamp.presentation.account.LocalAccountRow(account.displayName, sub, status, warning = overview.absent.isNotEmpty() && overview.scanning == null)
    }
    var showSources by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (showSources) {
        LocalSourcesHost(LocalStart.SOURCES, isHeadUnitWidth(), wheelLeft, onClose = { showSources = false })
    }
    return AccountManagementUi(
        entries = accountEntries(accounts, jellyfin, directory.map { it.id.value }, local),
        pending = accounts.filterNot { it.hasRealUid },
        quality = accountQualityUi(accountVm),
        onMove = accountVm::moveAccount,
        onRemoveAccount = accountVm::removeAccount,
        onLogoutAllYandex = accountVm::logoutAllYandex,
        onOpenLocal = { showSources = true },
        onAddAccount = onAddAccount,
        onGroupQueuesChange = onGroupQueuesChange,
        debug = if (org.tegro.yamp.BuildConfig.DEBUG) {
            org.tegro.yamp.presentation.account.AccountDebugActions(
                hidden = accountVm.hiddenAccounts.collectAsStateWithLifecycle().value,
                onHide = accountVm::hideAccount,
                onUnhide = accountVm::unhideAccount
            )
        } else null
    )
}

/** Transient add flows and the player's quality sheet. Settings stays on the list behind these. */
@Composable
internal fun AccountHost(
    accountVm: AccountViewModel,
    onAddAccount: () -> Unit,
    showChooser: Boolean,
    onChooser: (Boolean) -> Unit,
    qualitySheet: Triple<String, String, Boolean>?,
    onCloseQualitySheet: () -> Unit,
    wheelLeft: Boolean
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(accountVm) {
        accountVm.storageErrors.collect {
            android.widget.Toast.makeText(context, R.string.account_write_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    var jellyfinSignIn by remember { mutableStateOf(false) }
    var addLocal by remember { mutableStateOf(false) }
    qualitySheet?.let { (key, name, jellyfin) ->
        val directory by accountVm.directory.collectAsStateWithLifecycle()
        if (directory.any { it.id.value == key }) {
            org.tegro.yamp.presentation.account.AccountQualitySheet(name, key, jellyfin, accountQualityUi(accountVm), isHeadUnitWidth(), onDismiss = onCloseQualitySheet)
        } else {
            LaunchedEffect(key) { onCloseQualitySheet() }
        }
    }
    if (showChooser) {
        org.tegro.yamp.presentation.account.AddAccountChooser(
            onYandex = { onChooser(false); onAddAccount() },
            onJellyfin = { onChooser(false); jellyfinSignIn = true },
            onDismiss = { onChooser(false) },
            onLocal = { onChooser(false); addLocal = true }
        )
    }
    if (addLocal) LocalSourcesHost(LocalStart.ADD, isHeadUnitWidth(), wheelLeft, onClose = { addLocal = false })
    if (jellyfinSignIn) org.tegro.yamp.presentation.account.JellyfinSignInHost(onDismiss = { jellyfinSignIn = false })
}

@Composable
internal fun CrashLogHost(crashVm: CrashLogViewModel, onDismiss: () -> Unit) {
    val reports by crashVm.reports.collectAsStateWithLifecycle()
    CrashLogDialog(reports = reports, onSend = { crashVm.send() }, onClear = { crashVm.clear() }, onDismiss = onDismiss)
}
