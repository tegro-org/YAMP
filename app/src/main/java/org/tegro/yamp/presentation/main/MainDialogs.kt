package org.tegro.yamp.presentation.main

import org.tegro.yamp.domain.queue.fitsQueueOf
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.tegro.yamp.R
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.data.updater.UpdateCheckResult
import org.tegro.yamp.presentation.account.AccountViewModel
import org.tegro.yamp.presentation.account.AccountsUi
import org.tegro.yamp.presentation.account.accountEntries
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
    /** Whose the row was (a library page, a History row, 5a-5); null: the player or a list of the context's own. */
    val account: org.tegro.yamp.domain.account.AccountId? = null
)

/** "⋮" on any track, or the player's "add to playlist". */
@Composable
internal fun TrackMenuHost(
    request: TrackMenuRequest,
    viewModel: MainViewModel,
    playlistsVm: PlaylistsViewModel,
    catalogVm: CatalogViewModel,
    /** The liked ids of the request's account (the context's when it names none). */
    likedTrackIds: Set<String>,
    snackbar: SnackbarHostState,
    onDismiss: () -> Unit,
    onLeavePlayer: () -> Unit
) {
    val pickerPlaylists by playlistsVm.pickerPlaylists.collectAsStateWithLifecycle()
    // The page's or row's account; a menu without one acts on the account of the queue it was opened from when the
    // track fits it, else the context's
    val queueAccount = viewModel.activeQueue.collectAsStateWithLifecycle().value?.queue?.account?.let { org.tegro.yamp.domain.account.AccountId(it) }
    val account = request.account ?: queueAccount
    val rowAccount = request.account?.value
    // The picker lists the target account's playlists, whichever provider it is (D84)
    LaunchedEffect(request.track.ref, account) { playlistsVm.loadPickerFor(request.track, account) }
    val playlists = pickerPlaylists.orEmpty()
    val playNextDone = stringResource(R.string.track_menu_play_next_done)
    val scope = rememberCoroutineScope()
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
        playlists = playlists,
        isLiked = track.id in likedTrackIds,
        startWithPlaylists = request.pickPlaylist,
        onDismiss = onDismiss,
        onPlayNext = {
            viewModel.enqueueNext(track)
            scope.launch { snackbar.showSnackbar(playNextDone) }
        },
        onToggleLike = { viewModel.toggleLike(track, request.account) },
        onAddTo = { playlistsVm.addTracks(it, listOf(track), account) },
        onCreatePlaylist = { playlistsVm.createWith(it, listOf(track), account) },
        canLike = org.tegro.yamp.presentation.main.components.LocalTrackHearts.current.canHeart(track, request.account),
        canAddToPlaylist = playlistsVm.canAddToPlaylist(track, account),
        canCreatePlaylist = playlistsVm.canCreatePlaylist(org.tegro.yamp.domain.queue.MediaRef.parse(track.ref.value), account),
        canRemoveFromPlaylist = request.playlist?.let { org.tegro.yamp.domain.provider.PlaylistOp.REMOVE in playlistsVm.supportsFor(it) } ?: false,
        onRemoveFromPlaylist = { request.playlist?.let { playlistsVm.removeTrack(it, track.id) } },
        onTrackWave = { viewModel.waveOrRadio(track) { queueSwitcher?.open(QueueSwitcherRequest.StartRadio.of(track, account = rowAccount)) } },
        waveActive = viewModel.waveActive.collectAsStateWithLifecycle().value,
        onStartRadio = queueSwitcher?.let { switcher -> { switcher.open(QueueSwitcherRequest.StartRadio.of(track, account = rowAccount)) } },
        onAddToEnd = { viewModel.addToEnd(listOf(track)) },
        onAddToQueue = { queueSwitcher?.open(QueueSwitcherRequest.AddTo(listOf(track), trackLabel, rowAccount)) },
        fitsActiveQueue = viewModel.activeQueue.collectAsStateWithLifecycle().value
            ?.let { active -> track.ref.fitsQueueOf(active.queue.account?.let { org.tegro.yamp.domain.account.AccountId(it) }) } ?: true,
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

/** Quality and auto-download per account, wired to [accountVm]: the Accounts page's sheet and the player's ⋮ → quality. */
@Composable
internal fun rememberAccountQualityUi(accountVm: AccountViewModel): org.tegro.yamp.presentation.account.AccountQualityUi {
    val choices by accountVm.qualityChoices.collectAsStateWithLifecycle()
    val globalCompatible by accountVm.globalCompatible.collectAsStateWithLifecycle()
    val nowMetered by accountVm.nowMetered.collectAsStateWithLifecycle()
    val autoDownloads by accountVm.autoDownloads.collectAsStateWithLifecycle()
    val globalAutoDownload by accountVm.globalAutoDownload.collectAsStateWithLifecycle()
    val plusBlocked by accountVm.plusBlocked.collectAsStateWithLifecycle()
    val allowWithoutPlus by accountVm.allowWithoutPlus.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    return org.tegro.yamp.presentation.account.AccountQualityUi(
        choices = choices,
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

/** Settings' accounts (D117): every signed-in account of every provider in the user's order, and the page's actions. */
@Composable
internal fun rememberAccountsUi(accountVm: AccountViewModel, onAddAccount: () -> Unit, onOpenLocal: () -> Unit): AccountsUi {
    val yandex by accountVm.allAccounts.collectAsStateWithLifecycle()
    val jellyfin by accountVm.jellyfinRows.collectAsStateWithLifecycle()
    val order by accountVm.accountOrder.collectAsStateWithLifecycle()
    val hidden by accountVm.hiddenAccounts.collectAsStateWithLifecycle()
    val local by accountVm.localAccount.collectAsStateWithLifecycle()
    val overview by accountVm.localOverview.collectAsStateWithLifecycle()
    val localRow = local?.let { account ->
        val (sub, status) = org.tegro.yamp.presentation.sources.localAccountLines(overview)
        org.tegro.yamp.presentation.account.LocalAccountRow(account.displayName, sub, status, warning = overview.absent.isNotEmpty() && overview.scanning == null)
    }
    return AccountsUi(
        entries = accountEntries(yandex, jellyfin, order, localRow),
        quality = rememberAccountQualityUi(accountVm),
        onMove = accountVm::moveAccount,
        onRemoveYandex = accountVm::removeAccount,
        onRemoveJellyfin = accountVm::removeJellyfin,
        onAddAccount = onAddAccount,
        onOpenLocal = onOpenLocal,
        // Debug: test sign-out without losing credentials
        debugActions = if (org.tegro.yamp.BuildConfig.DEBUG) {
            org.tegro.yamp.presentation.account.AccountDebugActions(
                hidden = hidden,
                onHide = { accountVm.hideAccount(it) },
                onUnhide = { accountVm.unhideAccount(it) }
            )
        } else null
    )
}

/**
 * The windows of adding an account and of an account's own screens: the "where is your music" chooser, the Jellyfin
 * sign-in, "This device"'s add flow and Sources, and the player's quality sheet. Settings → Accounts, where most of
 * them start, stays open underneath (D117).
 */
@Composable
internal fun AccountHost(
    accountVm: AccountViewModel,
    /** The Yandex sign-in, a screen of its own. */
    onAddAccount: () -> Unit,
    showChooser: Boolean,
    onChooser: (Boolean) -> Unit,
    /** The player's ⋮ → quality: one account's quality sheet (account key, name, is Jellyfin) without the list. */
    qualitySheet: Triple<String, String, Boolean>?,
    onCloseQualitySheet: () -> Unit,
    /** The steering wheel's side, for the This device screens on the head unit. */
    wheelLeft: Boolean,
    /** "This device": the add flow from the chooser, or the Sources screen from its card. */
    localFlow: org.tegro.yamp.presentation.sources.LocalStart?,
    onLocalFlow: (org.tegro.yamp.presentation.sources.LocalStart?) -> Unit,
    /** The add flow of This device ended: Settings → Accounts shows, wherever the flow was started from. */
    onShowAccounts: () -> Unit
) {
    var jellyfinSignIn by remember { mutableStateOf(false) }
    qualitySheet?.let { (key, name, jellyfin) ->
        org.tegro.yamp.presentation.account.AccountQualitySheet(
            name, key, jellyfin, rememberAccountQualityUi(accountVm), org.tegro.yamp.presentation.account.isHeadUnitWidth(),
            onDismiss = onCloseQualitySheet
        )
    }
    if (showChooser) {
        org.tegro.yamp.presentation.account.AddAccountChooser(
            onYandex = { onChooser(false); onAddAccount() },
            onJellyfin = { onChooser(false); jellyfinSignIn = true },
            onDismiss = { onChooser(false) },
            onLocal = { onChooser(false); onLocalFlow(org.tegro.yamp.presentation.sources.LocalStart.ADD) }
        )
    }
    localFlow?.let { start ->
        org.tegro.yamp.presentation.sources.LocalSourcesHost(start, org.tegro.yamp.presentation.account.isHeadUnitWidth(), wheelLeft, onClose = {
            onLocalFlow(null)
            if (start == org.tegro.yamp.presentation.sources.LocalStart.ADD) onShowAccounts()
        })
    }
    if (jellyfinSignIn) org.tegro.yamp.presentation.account.JellyfinSignInHost(onDismiss = { jellyfinSignIn = false })
}

@Composable
internal fun CrashLogHost(crashVm: CrashLogViewModel, onDismiss: () -> Unit) {
    val reports by crashVm.reports.collectAsStateWithLifecycle()
    CrashLogDialog(reports = reports, onSend = { crashVm.send() }, onClear = { crashVm.clear() }, onDismiss = onDismiss)
}
