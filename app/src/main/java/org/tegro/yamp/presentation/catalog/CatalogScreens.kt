package org.tegro.yamp.presentation.catalog

import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.RadioSeed
import org.tegro.yamp.presentation.common.LibraryPageHeader
import org.tegro.yamp.presentation.common.autoScrollTitle
import org.tegro.yamp.presentation.hifi.HiFiWideHeader
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import org.tegro.yamp.utils.cover
import org.tegro.yamp.utils.CoverSize
import org.tegro.yamp.presentation.hifi.HiFiSectionHeader
import androidx.compose.ui.semantics.Role
import org.tegro.yamp.presentation.hifi.hifiPress
import androidx.compose.foundation.lazy.itemsIndexed
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.queues.AddToQueueMenu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.appearOnce
import org.tegro.yamp.presentation.hifi.rememberAppearance
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.rememberPredictiveBack
import org.tegro.yamp.presentation.hifi.HiFi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.tegro.yamp.presentation.hifi.GlassPillButton
import org.tegro.yamp.presentation.hifi.MetalPillButton
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.main.components.LocalTrackAccount
import org.tegro.yamp.presentation.media.LocalDownloadedItems
import org.tegro.yamp.presentation.main.components.TrackItem
import org.tegro.yamp.utils.russianQuantityString

/** What every catalog page needs from the main screen. */
class CatalogActions(
    val onBack: () -> Unit,
    val onRetry: () -> Unit,
    val onOpenArtist: (id: String, name: String) -> Unit,
    val onOpenAlbum: (id: String, title: String) -> Unit,
    val onPlay: (tracks: List<Track>, trackId: String?, shuffle: Boolean) -> Unit,
    /** The heart of a row on a page of [AccountId] (5a-5): that account's like. */
    val onToggleLike: (Track, AccountId?) -> Unit,
    /** A group header of an Albums / Artists / Playlists page was tapped (5c-1): [account]'s [kind] page's [group] is folded or opened. Required: a no-op default hid the unwired call in 5c-1. */
    val onSetGroupFolded: (account: AccountId, kind: String, group: String, folded: Boolean) -> Unit,
    val onAddToEnd: (List<Track>) -> Unit = {},
    /** Any page of the stack — a Jellyfin page names its account (step 22). */
    val onOpen: (CatalogPage) -> Unit = {},
    /** The browse list on top wants its next page. */
    val onLoadMore: () -> Unit = {},
    /** What [account]'s playlists support (its `PlaylistEdit.supports`): the Playlists page's «+», row menu and hint. */
    val playlistOps: (AccountId) -> Set<org.tegro.yamp.domain.provider.PlaylistOp> = { org.tegro.yamp.domain.provider.PlaylistOp.entries.toSet() },
    /** Whether [playlist] of [account] is the account's to edit (false: another user's playlist it only liked): its row menu offers no rename / delete. */
    val playlistEditable: (AccountId, org.tegro.yamp.domain.queue.MediaRef) -> Boolean = { _, _ -> true },
    /** Why [account]'s playlist editing is off (the capability's `unavailableReason`): picks the page's hint. */
    val playlistReason: (AccountId) -> org.tegro.yamp.domain.provider.PlaylistUnavailableReason? = { null },
    /** The Playlists page's «+»: a new playlist on that page's account. */
    val onCreatePlaylist: (AccountId, String) -> Unit = { _, _ -> },
    /** The Liked page's download button and its progress dialog's Cancel: that account's downloads only (5a-5). */
    val onDownloadLikes: (AccountId) -> Unit = {},
    val onCancelDownload: (AccountId) -> Unit = {},
    /** The Downloaded page's Songs section and its Play / Shuffle: exactly these tracks, in the page's account (5a-6). */
    val onPlaySection: (tracks: List<Track>, trackId: String?, shuffle: Boolean) -> Unit = { _, _, _ -> }
)

/** The page on top of the catalog stack: an artist or an album. Back returns to the previous page. */
@Composable
fun CatalogPageScreen(
    state: CatalogPageState,
    currentTrackId: String?,
    isPlaying: Boolean,
    /** The liked ids of the page's account. */
    likedTrackIds: Set<String>,
    contentBottom: Dp,
    actions: CatalogActions,
    /**
     * The complete downloaded items (`account|type|ref`, [completeItemKey]) for the folder / album / artist / playlist badge (5c-1). Required
     * (a [State], so a finished download redraws only the rows that read it): a default hid the unwired badge in 5c-1.
     */
    downloadedItems: State<Set<String>>,
    /** The folded favourites groups of the Albums / Artists / Playlists pages (5c-1). Required, like [downloadedItems]. */
    foldedGroups: Set<String>,
    /** Pinned folders per account key (Phase 4b). */
    folderPins: Map<String, List<org.tegro.yamp.data.folders.PinnedFolder>> = emptyMap(),
    accountTags: List<org.tegro.yamp.presentation.account.AccountTag> = emptyList(),
    folderActions: org.tegro.yamp.presentation.folders.FolderActions? = null,
    /** The Music library's List / Grid look (S4). */
    viewMode: org.tegro.yamp.domain.model.ViewMode = org.tegro.yamp.domain.model.ViewMode.LIST,
    /** The files on the device, for the downloaded badge of the library lists. */
    downloadedTrackIds: Set<String> = emptySet()
) {
    // Whatever is held or tapped on this page acts on the page's account (5a-5); its rows badge the complete downloads
    CompositionLocalProvider(LocalTrackAccount provides state.page.account, LocalDownloadedItems provides downloadedItems) {
        CatalogPageContent(state, currentTrackId, isPlaying, likedTrackIds, contentBottom, actions, folderPins, accountTags, folderActions, viewMode, downloadedTrackIds, foldedGroups)
    }
}

@Composable
private fun CatalogPageContent(
    state: CatalogPageState,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    contentBottom: Dp,
    actions: CatalogActions,
    folderPins: Map<String, List<org.tegro.yamp.data.folders.PinnedFolder>>,
    accountTags: List<org.tegro.yamp.presentation.account.AccountTag>,
    folderActions: org.tegro.yamp.presentation.folders.FolderActions?,
    viewMode: org.tegro.yamp.domain.model.ViewMode,
    downloadedTrackIds: Set<String>,
    foldedGroups: Set<String>
) {
    if (state.page is CatalogPage.Browse) {
        val tag = accountTags.firstOrNull { it.key == state.page.account?.value }
        if (state.page.kind == BrowseKind.DOWNLOADED) {
            DownloadedPage(state, contentBottom, actions, currentTrackId, isPlaying, tag?.name, tag?.takeIf { accountTags.size > 1 }, likedTrackIds)
            return
        }
        BrowsePageScreen(
            state, contentBottom, actions, currentTrackId, isPlaying, viewMode, tag?.name,
            // Markers only with more than one account (D58)
            accountTag = tag?.takeIf { accountTags.size > 1 },
            likedTrackIds = likedTrackIds,
            downloadedTrackIds = downloadedTrackIds,
            foldedGroups = foldedGroups
        )
        return
    }
    if (state.page is FolderPage && folderActions != null) {
        val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        org.tegro.yamp.presentation.folders.FolderPageScreen(
            state = state,
            pins = folderPins[state.page.account.value].orEmpty(),
            accountTag = accountTags.firstOrNull { it.key == state.page.account.value },
            contentBottom = contentBottom,
            actions = actions,
            folderActions = folderActions,
            currentTrackId = currentTrackId,
            isPlaying = isPlaying,
            landscape = landscape,
            viewMode = viewMode,
            likedTrackIds = likedTrackIds
        )
        return
    }
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val isArtist = state.page is CatalogPage.Artist
    val jellyfin = state.page.isOtherService
    val hearts = org.tegro.yamp.presentation.main.components.LocalTrackHearts.current
    val tracks = state.artist?.popularTracks ?: state.album?.tracks ?: state.playlist?.tracks.orEmpty()
    // A Jellyfin page opens its artists and albums on the same server; a Yandex page as before
    val openArtist: (String, String) -> Unit = { id, name ->
        state.page.account?.let { actions.onOpen(CatalogPage.Artist(id, name, it)) } ?: actions.onOpenArtist(id, name)
    }
    val openAlbum: (String, String) -> Unit = { id, title ->
        state.page.account?.let { actions.onOpen(CatalogPage.Album(id, title, it)) } ?: actions.onOpenAlbum(id, title)
    }
    val pageTitle = state.artist?.artist?.name?.ifEmpty { null } ?: state.album?.title?.ifEmpty { null }
        ?: state.playlist?.title?.ifEmpty { null } ?: state.page.title
    // "Album" / "Artist" / "Playlist" above the title (user, 2026-11-30): what kind of page this is
    val accountName = state.page.account?.let { acc -> accountTags.firstOrNull { it.key == acc.value }?.name }
    val headerCount = state.album?.let { it.tracks.size.takeIf { n -> n > 0 } ?: it.trackCount }
        ?: state.playlist?.let { it.tracks.size.takeIf { n -> n > 0 } ?: it.trackCount }
    val pageKind = stringResource(
        when {
            isArtist -> R.string.media_artist_word
            state.playlist != null -> R.string.media_playlist_word
            else -> R.string.media_album_word
        }
    )
    val coverKey = if (isArtist) state.artist?.artist?.cover?.key else state.album?.cover?.key ?: state.playlist?.cover?.key
    val appearance = rememberAppearance(state.page)
    // The ⋮ of an album or artist page opens its actions (canvas am-album-page-menu / am-artist-page-menu), both
    // providers; a playlist page keeps its list menu
    val mediaMenu = org.tegro.yamp.presentation.media.LocalMediaMenu.current
    val albumWord = stringResource(R.string.media_album_word)
    val artistWord = stringResource(R.string.media_artist_word)
    val pageAccount = state.page.account
    val pageTarget = state.album?.let { org.tegro.yamp.presentation.media.MediaTarget.of(it, albumWord, pageAccount) }
        ?: state.artist?.artist?.let { org.tegro.yamp.presentation.media.MediaTarget.of(it, artistWord, pageAccount) }
    // 5b: the heart left of the ⋮ — the page's own account's favourite of this album / artist / playlist, only where that account can
    val favourite = org.tegro.yamp.presentation.media.rememberItemFavourite(
        pageAccount,
        when {
            isArtist -> org.tegro.yamp.domain.provider.FavKind.ARTIST
            state.playlist != null -> org.tegro.yamp.domain.provider.FavKind.PLAYLIST
            else -> org.tegro.yamp.domain.provider.FavKind.ALBUM
        },
        state.artist?.artist?.ref ?: state.album?.ref ?: state.playlist?.ref
    )
    val holdAlbum: (Album) -> (() -> Unit)? = { album -> mediaMenu?.let { m -> { m.open(org.tegro.yamp.presentation.media.MediaTarget.of(album, albumWord, pageAccount)) } } }
    val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val trackColumns = org.tegro.yamp.presentation.common.ListColumns.of(
        (org.tegro.yamp.utils.currentWindowSizeDp().widthDp - 32).dp
    )

    LazyColumn(
        contentPadding = PaddingValues(bottom = contentBottom),
        modifier = Modifier
            .fillMaxSize()
            .predictiveBack(back)
            .navigationBarsPadding()
    ) {
        item(key = "header") {
            if (isLandscape) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    LibraryPageHeader(
                        title = pageKind,
                        subtitle = headerSubtitle(accountName, headerCount),
                        backLabel = stringResource(R.string.cd_nazad),
                        inline = true,
                        onBack = actions.onBack,
                        horizontalPadding = 0.dp,
                        trailing = {
                            HeaderButtons(favourite) {
                                if (pageTarget != null && mediaMenu != null) MediaMenuButton { mediaMenu.open(pageTarget) }
                                else if (tracks.isNotEmpty() && !jellyfin) ListMenuButton(tracks, state.page.title, actions.onAddToEnd, radioSeedOf(state.page))
                            }
                        }
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Cover(
                            uri = coverKey,
                            placeholder = if (isArtist) Icons.Default.Person else Icons.Default.Album,
                            shape = if (isArtist) CircleShape else RoundedCornerShape(12.dp),
                            size = 88.dp
                        )
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = pageTitle,
                                style = HiFiType.LargeTitle.copy(fontSize = 26.sp, lineHeight = 32.sp),
                                maxLines = 1, overflow = TextOverflow.Clip,
                                modifier = Modifier.fillMaxWidth().autoScrollTitle()
                            )
                            state.album?.let { album -> AlbumSubtitle(album, openArtist) }
                            state.playlist?.let { playlist -> TrackCountLine(playlist.tracks.size.takeIf { it > 0 } ?: playlist.trackCount) }
                        }
                        if (tracks.isNotEmpty()) {
                            Spacer(Modifier.width(16.dp))
                            org.tegro.yamp.presentation.hifi.MetalPillButton(
                                stringResource(R.string.cd_slushat), { actions.onPlay(tracks, null, false) },
                                Modifier.widthIn(min = 150.dp), icon = Icons.Default.PlayArrow, height = 44.dp
                            )
                            Spacer(Modifier.width(10.dp))
                            org.tegro.yamp.presentation.hifi.GlassPillButton(
                                stringResource(R.string.cd_peremeshat), { actions.onPlay(tracks, null, true) },
                                Modifier.widthIn(min = 170.dp), icon = Icons.Default.Shuffle, height = 44.dp
                            )
                        }
                    }
                }
            } else Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(vertical = 8.dp)
            ) {
                LibraryPageHeader(
                    title = pageKind,
                    subtitle = headerSubtitle(accountName, headerCount),
                    backLabel = stringResource(R.string.cd_nazad),
                    onBack = actions.onBack,
                    trailing = {
                        HeaderButtons(favourite) {
                            if (pageTarget != null && mediaMenu != null) MediaMenuButton { mediaMenu.open(pageTarget) }
                            else if (tracks.isNotEmpty() && !jellyfin) ListMenuButton(tracks, state.page.title, actions.onAddToEnd, radioSeedOf(state.page))
                        }
                    }
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Cover(
                        uri = coverKey,
                        placeholder = if (isArtist) Icons.Default.Person else Icons.Default.Album,
                        shape = if (isArtist) CircleShape else RoundedCornerShape(12.dp),
                        size = 112.dp
                    )
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(
                            text = pageTitle,
                            style = HiFiType.LargeTitle.copy(fontSize = 26.sp, lineHeight = 32.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.fillMaxWidth().autoScrollTitle()
                        )
                        state.album?.let { album -> AlbumSubtitle(album, openArtist) }
                        state.playlist?.let { playlist -> TrackCountLine(playlist.tracks.size.takeIf { it > 0 } ?: playlist.trackCount) }
                    }
                }
                Spacer(Modifier.height(14.dp))
                if (tracks.isNotEmpty()) {
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PlayButton(Icons.Default.PlayArrow, stringResource(R.string.cd_slushat), primary = true, Modifier.weight(1f)) {
                            actions.onPlay(tracks, null, false)
                        }
                        PlayButton(Icons.Default.Shuffle, stringResource(R.string.cd_peremeshat), primary = false, Modifier.weight(1f)) {
                            actions.onPlay(tracks, null, true)
                        }
                    }
                }
            }
        }

        if (state.offline) item(key = "offline") { OfflineBanner(state.serverName, actions.onRetry) }
        when {
            state.isLoading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(top = 20.dp), count = 6) }
            state.failed -> item(key = "failed") {
                HiFiErrorState(
                    onRetry = actions.onRetry,
                    message = stringResource(if (state.refused) R.string.playlist_msg_unavailable else R.string.catalog_load_failed)
                )
            }
            else -> {
                if (isArtist && tracks.isNotEmpty()) {
                    item(key = "popular_title") { SectionTitle(stringResource(R.string.catalog_popular_tracks)) }
                }
                // S4 / 5a-2: every track list — an opened playlist, an album, an artist's popular tracks — flows in as many
                // columns as the page's width takes (ListColumns; portrait phone: one). The head sits above the list, so
                // the plain rule applies, not the beside-a-panel one.
                itemsIndexed(tracks.chunked(trackColumns), key = { _, row -> row.joinToString("|") { "t" + it.id } }, contentType = { _, _ -> "track_row" }) { index, row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        row.forEach { track ->
                            Box(Modifier.weight(1f).padding(horizontal = 8.dp).appearOnce(appearance, track.id, index)) {
                                // The heart follows the track's own account's favourites (5b); a provider without them: none
                                TrackItem(
                                    track = track,
                                    isPlaying = isPlaying && track.id == currentTrackId,
                                    isLiked = track.id in likedTrackIds,
                                    onToggleLike = { actions.onToggleLike(track, state.page.account) },
                                    onClick = { actions.onPlay(tracks, track.id, false) },
                                    showLike = hearts.canHeart(track, state.page.account)
                                )
                            }
                        }
                        if (row.size < trackColumns) repeat(trackColumns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                val albums = state.artist?.albums.orEmpty()
                if (albums.isNotEmpty()) {
                    item(key = "albums") {
                        Column {
                            SectionTitle(stringResource(R.string.catalog_albums))
                            AlbumsRow(albums, onOpen = { album -> openAlbum(album.ref.id, album.title) }, onHold = holdAlbum)
                        }
                    }
                }
            }
        }
    }
}

/** The header's second line: the account (or the server) and the track count, like the library pages. */
private fun headerSubtitle(account: String?, count: Int?): String? =
    listOfNotNull(account, count?.let { "$it tracks" }).joinToString(" · ").ifEmpty { null }

@Composable
private fun AlbumSubtitle(album: Album, onOpenArtist: (id: String, name: String) -> Unit) {
    val artist = album.artists.firstOrNull { it.ref != null }
    if (artist != null) {
        Text(
            text = album.artists.joinToString { it.name },
            color = Color.White.copy(alpha = 0.88f),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable(role = Role.Button) { artist.ref?.id?.let { onOpenArtist(it, artist.name) } }
        )
    }
    Text(
        text = listOfNotNull(
            album.year?.toString(),
            russianQuantityString(album.tracks.size.takeIf { it > 0 } ?: album.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
        ).joinToString(" · "),
        color = Color.White.copy(alpha = 0.7f),
        fontSize = 13.sp
    )
}

/** "22 tracks" under a playlist's title. */
@Composable
private fun TrackCountLine(count: Int) {
    Text(
        text = russianQuantityString(count, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
        color = Color.White.copy(alpha = 0.7f),
        fontSize = 13.sp
    )
}

/** A horizontal row of album covers, used on artist pages and in search results. */
@Composable
fun AlbumsRow(
    albums: List<Album>,
    onOpen: (Album) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
    /** A long press: the album's actions (canvas am-artist-album-menu); null = none. */
    onHold: (Album) -> (() -> Unit)? = { null }
) {
    LazyRow(contentPadding = contentPadding, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(albums, key = { it.ref.value }) { album ->
            Column(
                modifier = Modifier
                    .width(120.dp)
                    .hifiPress({ onOpen(album) }, onLongClick = onHold(album))
            ) {
                Cover(album.cover?.key, Icons.Default.Album, RoundedCornerShape(12.dp), 120.dp)
                Spacer(Modifier.height(6.dp))
                Text(album.title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = album.year?.toString() ?: album.artists.joinToString { it.name },
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    // The section caps of every other page
    HiFiSectionHeader(text, Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp))
}

@Composable
internal fun Cover(uri: String?, placeholder: ImageVector, shape: Shape, size: Dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(HiFi.SteelLight, HiFi.SteelDark))),
        contentAlignment = Alignment.Center
    ) {
        Icon(placeholder, contentDescription = null, tint = Color.White.copy(alpha = 0.35f), modifier = Modifier.size(size / 3))
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).cover(uri, CoverSize.Medium).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** "Слушать" is the Hi-Fi metal capsule, "Перемешать" glass — the same pair as on "Моя музыка". */
@Composable
private fun PlayButton(icon: ImageVector, label: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    if (primary) MetalPillButton(label, onClick, modifier, icon = icon, height = 48.dp)
    else GlassPillButton(label, onClick, modifier, icon = icon, height = 48.dp)
}

/** The header's buttons: the favourite heart (when there is one) left of the page's ⋮ (canvas `p5-album-heart`). */
@Composable
internal fun HeaderButtons(favourite: org.tegro.yamp.presentation.media.ItemFavourite?, menu: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        favourite?.let { org.tegro.yamp.presentation.media.FavouriteHeartButton(it) }
        menu()
    }
}

/** "⋮" in the header: the whole list to the end of the queue, or to a chosen queue. */
@Composable
private fun ListMenuButton(tracks: List<Track>, title: String, onAddToEnd: (List<Track>) -> Unit, radioSeed: RadioSeed? = null) {
    var open by remember { mutableStateOf(false) }
    Box {
        GlassCircleButton(onClick = { open = true }, contentDescription = stringResource(R.string.cd_playlist_menu)) {
            Icon(Icons.Default.MoreVert, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
        }
        AddToQueueMenu(expanded = open, onDismiss = { open = false }, tracks = tracks, title = title, onAddToEnd = onAddToEnd, radioSeed = radioSeed)
    }
}

/** "⋮" of an album or artist page: the album / artist actions. */
@Composable
private fun MediaMenuButton(onClick: () -> Unit) {
    GlassCircleButton(onClick = onClick, contentDescription = stringResource(R.string.cd_media_menu)) {
        Icon(Icons.Default.MoreVert, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}

/** An album's or artist's radio (docs/phase-2-radio.md): the page's ref and title. */
private fun radioSeedOf(page: CatalogPage): RadioSeed = RadioSeed(
    MediaRef(MediaRef.PROVIDER_YANDEX, if (page is CatalogPage.Artist) "artist" else "album", page.id),
    page.title
)
