package org.tegro.yamp.presentation.catalog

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.AccountDownloads
import org.tegro.yamp.data.download.DownloadedGroup
import org.tegro.yamp.data.download.ordered
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.common.LibraryPageHeader
import org.tegro.yamp.presentation.common.ListColumns
import org.tegro.yamp.presentation.common.MediaRow
import org.tegro.yamp.presentation.hifi.HiFiEmptyState
import org.tegro.yamp.presentation.hifi.predictiveBack
import org.tegro.yamp.presentation.hifi.HiFiErrorState
import org.tegro.yamp.presentation.hifi.HiFiProgressBar
import org.tegro.yamp.presentation.hifi.HiFiSectionHeader
import org.tegro.yamp.presentation.hifi.HiFiSkeletonRows
import org.tegro.yamp.presentation.hifi.HiFiTextAction
import org.tegro.yamp.presentation.main.components.TrackItem
import org.tegro.yamp.utils.russianQuantityString

/** The Likes / Favourites section shows this many songs before «Все»: one column of four, or two rows of the column grid (docs/downloads.md). */
internal fun likesPreviewCount(columns: Int): Int = if (columns <= 1) 4 else 2 * columns

/** What the Downloaded page lists under its header, in its order: likes, songs, then the items by type (docs/downloads.md, "Downloaded page"). */
internal class DownloadedSections(
    val likes: List<Track>,
    val songs: List<Track>,
    val groups: List<Pair<String, List<DownloadedGroup>>>
) {
    val isEmpty: Boolean get() = likes.isEmpty() && songs.isEmpty() && groups.isEmpty()

    /** Every song of the account's downloads, each once, in the page's order: Play and Shuffle. */
    fun everything(): List<Track> = (likes + songs + groups.flatMap { (_, groups) -> groups.flatMap { it.tracks } }).distinctBy { it.ref.value }
}

/** [likes] are the account's liked songs that have a file; [downloaded] its songs and items. A song already under Likes is not listed twice. */
internal fun downloadedSections(likes: List<Track>, downloaded: AccountDownloads?): DownloadedSections {
    val liked = likes.mapTo(HashSet()) { it.ref.value }
    val all = downloaded ?: AccountDownloads.Empty
    val groups = AccountDownloads.PAGE_ORDER.mapNotNull { type ->
        val inType = all.groups.ordered(listOf(type))
        if (inType.isEmpty()) null else type to inType
    }
    return DownloadedSections(likes, all.songs.filter { it.ref.value !in liked }, groups)
}

/** The normal page of a downloaded item, the row's tap. */
internal fun pageOfItem(origin: org.tegro.yamp.data.cache.DownloadOriginEntity, account: org.tegro.yamp.domain.account.AccountId): CatalogPage? {
    val ref = MediaRef.parse(origin.itemRef) ?: return null
    return when (origin.type) {
        Downloads.ALBUM -> CatalogPage.Album(ref.id, origin.title, account)
        Downloads.ARTIST -> CatalogPage.Artist(ref.id, origin.title, account)
        Downloads.PLAYLIST -> CatalogPage.Playlist(ref.id, origin.title, account)
        Downloads.FOLDER -> FolderPage(ref.id, origin.title, account)
        else -> null
    }
}

/**
 * The Downloaded page of one account (canvas `p5-dld-*`): Play / Shuffle over all its downloads; the Likes / Favourites section as a
 * preview with «Все»; Songs as a list; Folders, Albums, Artists and Playlists as rows. Empty sections are left out. Every list uses the
 * columns rule. A tap on a song queues its section from it; a row opens the item's own page.
 */
@Composable
internal fun DownloadedPage(
    state: CatalogPageState,
    contentBottom: androidx.compose.ui.unit.Dp,
    actions: CatalogActions,
    currentTrackId: String?,
    isPlaying: Boolean,
    accountName: String?,
    accountTag: org.tegro.yamp.presentation.account.AccountTag?,
    likedTrackIds: Set<String>
) {
    val page = state.page as CatalogPage.Browse
    val account = page.account
    val back = org.tegro.yamp.presentation.hifi.rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val sections = remember(state.tracks, state.downloaded) { downloadedSections(state.tracks.orEmpty(), state.downloaded) }
    val everything = remember(sections) { sections.everything() }
    val subtitle = listOfNotNull(
        state.accountLabel ?: state.serverName ?: accountName,
        if (everything.isEmpty()) null
        else russianQuantityString(everything.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
    ).joinToString(" · ").ifEmpty { null }
    val mark: (@Composable () -> Unit)? = accountTag?.let { tag -> { org.tegro.yamp.presentation.account.AccountMark(tag, 16.dp) } }
    val list = rememberLazyListState()
    val likesTitle = stringResource(if (account.provider == Provider.JELLYFIN) R.string.downloaded_favourites_all_title else R.string.downloaded_likes_all_title)
    val likesCaps = stringResource(if (account.provider == Provider.JELLYFIN) R.string.downloaded_section_favourites else R.string.downloaded_section_likes)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = remember(maxWidth) { ListColumns.of(maxWidth - 32.dp) }
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(bottom = contentBottom),
            modifier = Modifier.fillMaxSize().predictiveBack(back).navigationBarsPadding()
        ) {
            item(key = "header") {
                Column(Modifier.statusBarsPadding().padding(horizontal = 0.dp, vertical = 8.dp)) {
                    val buttons: @Composable androidx.compose.foundation.layout.RowScope.(Boolean) -> Unit = { weighted ->
                        val play = if (weighted) Modifier.weight(1f) else Modifier.widthIn(min = 150.dp)
                        val shuffle = if (weighted) Modifier.weight(1f) else Modifier.widthIn(min = 170.dp)
                        org.tegro.yamp.presentation.hifi.MetalPillButton(
                            stringResource(R.string.library_listen), { actions.onPlaySection(everything, null, false) }, play,
                            icon = Icons.Rounded.PlayArrow, height = if (weighted) 48.dp else 44.dp
                        )
                        org.tegro.yamp.presentation.hifi.GlassPillButton(
                            stringResource(R.string.library_shuffle), { actions.onPlaySection(everything, null, true) }, shuffle,
                            icon = Icons.Rounded.Shuffle, height = if (weighted) 48.dp else 44.dp
                        )
                    }
                    LibraryPageHeader(
                        title = page.title,
                        subtitle = subtitle,
                        backLabel = stringResource(R.string.cd_nazad),
                        onBack = actions.onBack,
                        inline = landscape,
                        horizontalPadding = 16.dp,
                        account = mark,
                        actions = if (everything.isNotEmpty() && landscape) { { buttons(false) } } else null
                    )
                    if (everything.isNotEmpty() && !landscape) {
                        Spacer(Modifier.height(14.dp))
                        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { buttons(true) }
                    }
                }
            }
            when {
                state.isLoading && sections.isEmpty -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), count = 6) }
                state.failed && sections.isEmpty -> item(key = "failed") {
                    HiFiErrorState(
                        onRetry = actions.onRetry,
                        message = stringResource(if (state.refused) R.string.playlist_msg_unavailable else R.string.catalog_load_failed)
                    )
                }
                sections.isEmpty -> item(key = "empty") {
                    HiFiEmptyState(icon = Icons.Rounded.DownloadDone, title = stringResource(emptyDownloadedText(page)))
                }
                else -> {
                    if (sections.likes.isNotEmpty()) {
                        val shown = sections.likes.take(likesPreviewCount(columns))
                        val more = sections.likes.size > shown.size
                        item(key = "likes-head") {
                            HiFiSectionHeader(
                                "$likesCaps · ${sections.likes.size}",
                                Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                                action = if (more) { { HiFiTextAction(stringResource(R.string.downloaded_all), { actions.onOpen(CatalogPage.Browse(BrowseKind.DOWNLOADED_LIKES, likesTitle, account)) }) } } else null
                            )
                        }
                        trackRows("likes", account, shown, columns, state.hearts, likedTrackIds, currentTrackId, isPlaying, onToggleLike = { actions.onToggleLike(it, account) }) { id ->
                            actions.onPlay(state.tracks.orEmpty(), id, false)
                        }
                    }
                    if (sections.songs.isNotEmpty()) {
                        item(key = "songs-head") {
                            HiFiSectionHeader(
                                "${stringResource(R.string.downloaded_section_songs)} · ${sections.songs.size}",
                                Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                            )
                        }
                        trackRows("songs", account, sections.songs, columns, state.hearts, likedTrackIds, currentTrackId, isPlaying, onToggleLike = { actions.onToggleLike(it, account) }) { id ->
                            actions.onPlaySection(sections.songs, id, false)
                        }
                    }
                    sections.groups.forEach { (type, groups) ->
                        item(key = "$type-head") {
                            HiFiSectionHeader(
                                "${stringResource(sectionLabel(type))} · ${groups.size}",
                                Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                            )
                        }
                        groupRows(type, groups, columns) { group -> pageOfItem(group.origin, account)?.let(actions.onOpen) }
                    }
                }
            }
        }
    }
}

@androidx.annotation.StringRes
private fun sectionLabel(type: String): Int = when (type) {
    Downloads.FOLDER -> R.string.downloaded_section_folders
    Downloads.ALBUM -> R.string.downloaded_section_albums
    Downloads.ARTIST -> R.string.downloaded_section_artists
    else -> R.string.downloaded_section_playlists
}

@androidx.annotation.StringRes
internal fun emptyDownloadedText(page: CatalogPage.Browse): Int =
    if (page.account.provider == Provider.YANDEX) R.string.library_downloaded_empty else R.string.library_downloaded_jellyfin_empty

/** A section's songs, laid out by the columns rule; each row carries its section in its key (a song can stand in two). */
private fun LazyListScope.trackRows(
    section: String,
    account: org.tegro.yamp.domain.account.AccountId,
    tracks: List<Track>,
    columns: Int,
    hearts: Boolean,
    likedTrackIds: Set<String>,
    currentTrackId: String?,
    isPlaying: Boolean,
    onToggleLike: (Track) -> Unit,
    onTap: (String) -> Unit
) {
    val rows = tracks.chunked(columns)
    items(rows.size, key = { "$section:" + rows[it].joinToString("|") { t -> t.ref.value } }, contentType = { "track_row" }) { index ->
        val row = rows[index]
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            row.forEach { track ->
                Box(Modifier.weight(1f)) {
                    TrackItem(
                        track = track,
                        account = account,
                        isPlaying = isPlaying && track.ref.id == currentTrackId,
                        isLiked = hearts && track.ref.id in likedTrackIds,
                        isDownloaded = true,
                        onToggleLike = { onToggleLike(track) },
                        onClick = { onTap(track.ref.id) },
                        showLike = hearts
                    )
                }
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** The items of one type as rows with their counts (or their progress while they download), by the columns rule. */
private fun LazyListScope.groupRows(type: String, groups: List<DownloadedGroup>, columns: Int, onOpen: (DownloadedGroup) -> Unit) {
    val rows = groups.chunked(columns)
    items(rows.size, key = { "$type:" + rows[it].joinToString("|") { g -> g.key } }) { index ->
        val row = rows[index]
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            row.forEach { group -> Box(Modifier.weight(1f)) { GroupRow(group) { onOpen(group) } } }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun GroupRow(group: DownloadedGroup, onClick: () -> Unit) {
    val origin = group.origin
    val item = group.state
    val count = when {
        item == null -> russianQuantityString(group.tracks.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
        item.pending > 0 -> stringResource(R.string.download_row_progress, item.done, item.total)
        item.done < item.total -> stringResource(R.string.download_count_of, item.done, item.total)
        else -> russianQuantityString(item.total, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
    }
    val line = if ((item == null || item.pending == 0) && !origin.subtitle.isNullOrBlank()) stringResource(R.string.downloaded_item_tracks, origin.subtitle.orEmpty(), count) else count
    MediaRow(
        title = origin.title,
        subtitle = if (item != null && item.pending > 0) null else line,
        cover = origin.coverUrl,
        placeholder = when (origin.type) {
            Downloads.ARTIST -> Icons.Rounded.Person
            Downloads.PLAYLIST -> Icons.Rounded.QueueMusic
            Downloads.FOLDER -> Icons.Rounded.Folder
            else -> Icons.Rounded.Album
        },
        circle = origin.type == Downloads.ARTIST,
        subtitleContent = if (item != null && item.pending > 0) {
            {
                Column {
                    Text(count, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    HiFiProgressBar({ if (item.total == 0) 0f else item.done.toFloat() / item.total }, Modifier.fillMaxWidth(), height = 3.dp)
                }
            }
        } else null,
        onClick = onClick
    )
}
