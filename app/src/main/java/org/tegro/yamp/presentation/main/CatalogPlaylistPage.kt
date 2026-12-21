package org.tegro.yamp.presentation.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.main.components.LocalTrackAccount

/**
 * A playlist of any account opened from its Playlists page (5a-4; the one playlist screen since 5a-5), with the ⋮ menu
 * its account's capability allows (rename, reorder, public / private, delete) and "Remove from playlist" on its tracks.
 * Until the playlist is known (or when that failed) [fallback] draws the catalog's own screen; when the playlist is
 * deleted from here the page goes back.
 */
@Composable
internal fun CatalogPlaylistPage(
    state: CatalogPageState,
    playlistsVm: PlaylistsViewModel,
    actions: CatalogActions,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    downloadedTrackIds: Set<String>,
    contentBottom: androidx.compose.ui.unit.Dp,
    accountName: String?,
    fallback: @Composable () -> Unit
) {
    val page = state.page as CatalogPage.Playlist
    val loaded = state.playlist
    val opened by playlistsVm.opened.collectAsStateWithLifecycle()
    var seen by remember(page) { mutableStateOf(false) }
    LaunchedEffect(page.account, loaded?.ref) {
        loaded?.let { playlistsVm.open(it.copy(tracks = emptyList()), page.account) }
    }
    DisposableEffect(page.account, loaded?.ref) {
        onDispose {
            val ref = loaded?.ref
            val current = playlistsVm.opened.value
            if (ref != null && current?.account == page.account && current.playlist.ref == ref) playlistsVm.close()
        }
    }
    val shown = opened?.takeIf { loaded != null && it.account == page.account && it.playlist.ref == loaded.ref }
    if (shown != null) seen = true
    // Deleted from this page: the page has nothing left to show
    LaunchedEffect(page, seen, opened == null) { if (seen && opened == null) actions.onBack() }
    // Known but not open yet: its header with the rows loading, not another screen for one frame
    val view = shown ?: loaded?.takeIf { !seen }?.let { OpenedPlaylist(it.copy(tracks = emptyList()), account = page.account) }
    if (view == null) {
        fallback()
        return
    }
    val playlist = view.playlist
    // The playlist's own download rows (5a-6): its account's item only, nothing for This device
    val downloadsVm: org.tegro.yamp.presentation.download.DownloadsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
    val downloadStates by downloadsVm.states.collectAsStateWithLifecycle()
    val resources = androidx.compose.ui.platform.LocalResources.current
    // Another user's playlist the account liked (Yandex) has none of the edit rows
    val ops = playlistsVm.supportsOf(page.account, playlist.ref)
    val target = remember(playlist, ops, page.account) {
        val subtitle = resources.getString(org.tegro.yamp.R.string.media_playlist_word) + " · " +
            resources.getString(
                listOf(org.tegro.yamp.R.string.tracks_count_one, org.tegro.yamp.R.string.tracks_count_few, org.tegro.yamp.R.string.tracks_count_many)[org.tegro.yamp.utils.russianPluralIndex(playlist.trackCount)],
                playlist.trackCount
            )
        org.tegro.yamp.presentation.media.MediaTarget.of(playlist, subtitle, page.account, ops)
    }
    val downloadMenu = org.tegro.yamp.presentation.media.itemDownloadMenu(target, page.account, downloadStates)
    // The playlist's own account's favourite (5b): a heart and a menu row where that account can favourite playlists
    val favourite = org.tegro.yamp.presentation.media.rememberItemFavourite(page.account, org.tegro.yamp.domain.provider.FavKind.PLAYLIST, playlist.ref)
    // The rows' menus act on the page's account (5a-5)
    CompositionLocalProvider(LocalTrackAccount provides page.account) {
    PlaylistScreen(
        opened = view,
        currentTrackId = currentTrackId,
        isPlaying = isPlaying,
        likedTrackIds = likedTrackIds,
        // "This device": everything is on it, no download badge
        downloadedTrackIds = if (page.account.provider == Provider.LOCAL) emptySet() else downloadedTrackIds,
        contentBottom = contentBottom,
        onBack = actions.onBack,
        onPlay = { shuffle -> actions.onPlay(page, view.tracks, null, shuffle) },
        onTrackClick = { index -> actions.onPlay(page, view.tracks, index, false) },
        onToggleLike = { actions.onToggleLike(it, page.account) },
        onRetry = { playlistsVm.open(playlist, page.account) },
        onRename = { playlistsVm.rename(playlist, it, page.account) },
        onDelete = { playlistsVm.delete(playlist, page.account) },
        onReorder = { shownOrder, newOrder -> playlistsVm.reorder(playlist, shownOrder, newOrder, page.account) },
        onSetPublic = { playlistsVm.setPublic(playlist, it, page.account) },
        accountName = accountName,
        ops = ops,
        showLike = org.tegro.yamp.presentation.main.components.LocalTrackHearts.current.canHeartIn(page.account),
        favourite = favourite,
        download = downloadMenu,
        onDownload = { downloadsVm.downloadItem(org.tegro.yamp.presentation.media.downloadSpec(target, page.account, null)) },
        onCancelDownload = { downloadMenu.active?.let { downloadsVm.cancel(listOf(it.id)) } },
        onRemoveDownload = {
            downloadStates.firstOrNull { it.origin.account == page.account.value && it.origin.type == org.tegro.yamp.data.cache.Downloads.PLAYLIST && it.origin.itemRef == target.ref.value }
                ?.origin?.let(downloadsVm::askRemove)
        }
    )
    }
}
