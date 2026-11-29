package org.tegro.yamp.presentation.catalog

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.presentation.common.adaptiveGridLayout
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiActivityIndicator
import org.tegro.yamp.presentation.hifi.HiFiEmptyState
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.utils.russianQuantityString

/**
 * A Jellyfin library list (docs/phase-3-providers.md step 22, canvas section 11b): albums as tiles, artists,
 * playlists and genres as rows. Pages load as the end comes into view; while the server is away the last visit
 * shows under the banner (canvas `jf-unreachable`).
 */
@Composable
fun BrowsePageScreen(state: CatalogPageState, contentBottom: Dp, actions: CatalogActions, currentTrackId: String? = null, isPlaying: Boolean = false) {
    val page = state.page as CatalogPage.Browse
    if (page.kind == BrowseKind.FAVOURITES || page.kind == BrowseKind.DOWNLOADED) {
        TrackListPage(state, page, contentBottom, actions, currentTrackId, isPlaying)
        return
    }
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val list = rememberLazyListState()
    val items = state.browse?.items.orEmpty()
    val tiles = page.kind == BrowseKind.ALBUMS || page.kind == BrowseKind.GENRE_ALBUMS

    BoxWithConstraints(Modifier.fillMaxSize()) {
    val grid = remember(maxWidth) { adaptiveGridLayout(maxWidth - 32.dp, gap = 12.dp) }
    val columns = if (tiles) grid.columns else 1
    val rows = remember(items, tiles, columns) { if (tiles) items.chunked(columns) else items.map { listOf(it) } }

    // The next page once the last row is near
    val nearEnd by remember(rows) {
        derivedStateOf { (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= list.layoutInfo.totalItemsCount - 3 }
    }
    LaunchedEffect(nearEnd, state.browse?.next) { if (nearEnd && state.browse?.next != null) actions.onLoadMore() }

    LazyColumn(
        state = list,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = contentBottom),
        modifier = Modifier.fillMaxSize().predictiveBack(back).navigationBarsPadding()
    ) {
        item(key = "header") {
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(vertical = 8.dp)) {
                GlassCircleButton(onClick = actions.onBack, contentDescription = stringResource(R.string.cd_nazad)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.height(12.dp))
                Text(page.title, style = HiFiType.LargeTitle.copy(fontSize = 28.sp, lineHeight = 34.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                state.serverName?.let {
                    Text(it, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
        if (state.offline) item(key = "offline") { OfflineBanner(state.serverName, actions.onRetry) }
        when {
            state.isLoading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(top = 12.dp), count = 6) }
            state.failed && items.isEmpty() -> item(key = "failed") {
                HiFiErrorState(onRetry = actions.onRetry, message = stringResource(R.string.catalog_load_failed))
            }
            items.isEmpty() -> item(key = "empty") {
                HiFiEmptyState(icon = Icons.Rounded.LibraryMusic, title = stringResource(R.string.jellyfin_list_empty))
            }
            else -> {
                items(rows, key = { row -> row.joinToString("|") { it.key } }) { row ->
                    if (tiles) {
                        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { item -> Box(Modifier.weight(1f)) { BrowseTile(item, page, actions, grid.cardWidth) } }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    } else {
                        BrowseRow(row.single(), page, actions)
                    }
                }
                if (state.browse?.loadingMore == true) item(key = "more") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) { HiFiActivityIndicator() }
                }
            }
        }
    }
    }
}

/**
 * A Jellyfin account's Favourites or Downloaded (gap (e), Library per account): Play / Shuffle and the tracks, played
 * in the account's own queue.
 */
@Composable
private fun TrackListPage(state: CatalogPageState, page: CatalogPage.Browse, contentBottom: Dp, actions: CatalogActions, currentTrackId: String?, isPlaying: Boolean) {
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val tracks = state.tracks.orEmpty()
    LazyColumn(
        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = contentBottom),
        modifier = Modifier.fillMaxSize().predictiveBack(back).navigationBarsPadding()
    ) {
        item(key = "header") {
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
                GlassCircleButton(onClick = actions.onBack, contentDescription = stringResource(R.string.cd_nazad)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.height(12.dp))
                Text(page.title, style = HiFiType.LargeTitle.copy(fontSize = 28.sp, lineHeight = 34.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(state.serverName, russianQuantityString(tracks.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many))
                        .joinToString(" · "),
                    color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp)
                )
                if (tracks.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        org.tegro.yamp.presentation.hifi.MetalPillButton(
                            stringResource(R.string.cd_slushat), { actions.onPlay(tracks, null, false) }, Modifier.weight(1f),
                            icon = Icons.Rounded.PlayArrow, height = 48.dp
                        )
                        org.tegro.yamp.presentation.hifi.GlassPillButton(
                            stringResource(R.string.media_shuffle), { actions.onPlay(tracks, null, true) }, Modifier.weight(1f),
                            icon = Icons.Rounded.Shuffle, height = 48.dp
                        )
                    }
                }
            }
        }
        if (state.offline) item(key = "offline") { OfflineBanner(state.serverName, actions.onRetry) }
        when {
            state.isLoading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(top = 12.dp), count = 6) }
            state.failed && tracks.isEmpty() -> item(key = "failed") {
                HiFiErrorState(onRetry = actions.onRetry, message = stringResource(R.string.catalog_load_failed))
            }
            tracks.isEmpty() -> item(key = "empty") {
                HiFiEmptyState(
                    icon = if (page.kind == BrowseKind.DOWNLOADED) Icons.Rounded.DownloadDone else Icons.Rounded.FavoriteBorder,
                    title = stringResource(if (page.kind == BrowseKind.DOWNLOADED) R.string.library_downloaded_jellyfin_empty else R.string.jellyfin_list_empty)
                )
            }
            else -> items(tracks, key = { it.ref.value }) { track ->
                org.tegro.yamp.presentation.main.components.TrackItem(
                    track = track,
                    isPlaying = isPlaying && track.ref.id == currentTrackId,
                    isLiked = false,
                    onToggleLike = {},
                    onClick = { actions.onPlay(tracks, track.ref.id, false) },
                    showLike = false
                )
            }
        }
    }
}

/** A long press on an album or an artist: its actions (canvas am-search-album-jf); null for playlists and genres. */
@Composable
private fun mediaHold(item: BrowseItem): (() -> Unit)? {
    val menu = org.tegro.yamp.presentation.media.LocalMediaMenu.current ?: return null
    val target = when (item) {
        is BrowseItem.OfAlbum -> org.tegro.yamp.presentation.media.MediaTarget.of(item.album, stringResource(R.string.media_album_word))
        is BrowseItem.OfArtist -> org.tegro.yamp.presentation.media.MediaTarget.of(item.artist, stringResource(R.string.media_artist_word))
        else -> return null
    }
    return { menu.open(target) }
}

/** An album tile of a browse list. */
@Composable
private fun BrowseTile(item: BrowseItem, page: CatalogPage.Browse, actions: CatalogActions, width: Dp) {
    val album = (item as? BrowseItem.OfAlbum)?.album ?: return
    val hold = mediaHold(item)
    // A local album: its volume when the same album is on two (per volume, decided after the boards); dimmed while
    // that volume is not connected (D96)
    val notConnected = stringResource(R.string.local_not_connected_short)
    Column(
        Modifier.fillMaxWidth().graphicsLayer { alpha = if (album.available) 1f else 0.42f }
            .hifiPress({ actions.onOpen(CatalogPage.Album(album.ref.id, album.title, page.account)) }, onLongClick = hold)
    ) {
        Box(Modifier.fillMaxWidth()) { Cover(album.cover?.key, Icons.Rounded.Album, RoundedCornerShape(14.dp), width) }
        Spacer(Modifier.height(6.dp))
        Text(album.title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            listOfNotNull(
                album.artists.joinToString { it.name }.ifEmpty { album.year?.toString().orEmpty() }.ifEmpty { null },
                if (!album.available) notConnected else album.qualifier
            ).joinToString(" · "),
            color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

/** An artist, playlist or genre row of a browse list. */
@Composable
private fun BrowseRow(item: BrowseItem, page: CatalogPage.Browse, actions: CatalogActions) {
    val account = page.account
    val (title, subtitle, open) = when (item) {
        is BrowseItem.OfArtist -> Triple(item.artist.name, null) { actions.onOpen(CatalogPage.Artist(item.artist.ref.id, item.artist.name, account)) }
        is BrowseItem.OfPlaylist -> Triple(
            item.playlist.title,
            russianQuantityString(item.playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
        ) { actions.onOpen(CatalogPage.Playlist(item.playlist.ref.id, item.playlist.title, account)) }
        is BrowseItem.OfGenre -> Triple(item.genre.name, null) {
            actions.onOpen(CatalogPage.Browse(BrowseKind.GENRE_ALBUMS, item.genre.name, account, item.genre.ref.id))
        }
        is BrowseItem.OfAlbum -> Triple(item.album.title, null) { actions.onOpen(CatalogPage.Album(item.album.ref.id, item.album.title, account)) }
    }
    val hold = mediaHold(item)
    Row(
        Modifier.fillMaxWidth().height(64.dp).hifiPress(open, onLongClick = hold),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (item) {
            is BrowseItem.OfArtist -> Cover(item.artist.cover?.key, Icons.Rounded.Person, CircleShape, ROW_COVER)
            is BrowseItem.OfPlaylist -> Cover(item.playlist.cover?.key, Icons.AutoMirrored.Rounded.PlaylistPlay, RoundedCornerShape(10.dp), ROW_COVER)
            is BrowseItem.OfGenre -> Cover(item.genre.cover?.key, Icons.Rounded.LibraryMusic, RoundedCornerShape(10.dp), ROW_COVER)
            is BrowseItem.OfAlbum -> Cover(item.album.cover?.key, Icons.Rounded.Album, RoundedCornerShape(10.dp), ROW_COVER)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, maxLines = 1) }
        }
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Color.White.copy(alpha = 0.4f), modifier = Modifier.size(22.dp))
    }
}

/** "Home Media isn't reachable…" over a Jellyfin page shown from the last visit; Retry asks at once. */
@Composable
internal fun OfflineBanner(serverName: String?, onRetry: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 0.dp, vertical = 8.dp)
            .clip(shape)
            .background(HiFi.Danger.copy(alpha = 0.10f))
            .border(1.dp, HiFi.Danger.copy(alpha = 0.35f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = HiFi.Danger, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.jellyfin_page_offline, serverName ?: "Jellyfin"),
            color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.state_retry), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.hifiPress(onRetry).padding(6.dp)
        )
    }
}

private val ROW_COVER = 48.dp
