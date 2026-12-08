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
    LaunchedEffect(loaded?.ref) {
        loaded?.let { playlistsVm.open(it.copy(tracks = emptyList()), page.account) }
    }
    DisposableEffect(loaded?.ref) {
        onDispose {
            val ref = loaded?.ref
            if (ref != null && playlistsVm.opened.value?.playlist?.ref == ref) playlistsVm.close()
        }
    }
    val shown = opened?.takeIf { loaded != null && it.playlist.ref == loaded.ref }
    if (shown != null) seen = true
    // Deleted from this page: the page has nothing left to show
    LaunchedEffect(seen, shown == null) { if (seen && shown == null) actions.onBack() }
    // Known but not open yet: its header with the rows loading, not another screen for one frame
    val view = shown ?: loaded?.takeIf { !seen }?.let { OpenedPlaylist(it.copy(tracks = emptyList()), isLoading = true) }
    if (view == null) {
        fallback()
        return
    }
    val playlist = view.playlist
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
        onPlay = { shuffle -> actions.onPlay(view.tracks, null, shuffle) },
        onTrackClick = { id -> actions.onPlay(view.tracks, id, false) },
        onToggleLike = { actions.onToggleLike(it, page.account) },
        onRetry = { playlistsVm.open(playlist, page.account) },
        onRename = { playlistsVm.rename(playlist, it, page.account) },
        onDelete = { playlistsVm.delete(playlist, page.account) },
        onReorder = { shownOrder, newOrder -> playlistsVm.reorder(playlist, shownOrder, newOrder, page.account) },
        onSetPublic = { playlistsVm.setPublic(playlist, it, page.account) },
        onAddToEnd = actions.onAddToEnd,
        accountName = accountName,
        ops = playlistsVm.supports(page.account),
        showLike = page.account.provider == Provider.YANDEX
    )
    }
}
