package org.tegro.yamp.presentation

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistUnavailableReason
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage

/**
 * [CatalogActions] for a test that draws a page: the app's own class has no defaults (an unwired call site must not
 * compile), so what a test does not look at is filled here.
 */
internal fun testCatalogActions(
    onBack: () -> Unit = {},
    onRetry: () -> Unit = {},
    onPlay: (List<Track>, String?, Boolean) -> Unit = { _, _, _ -> },
    onToggleLike: (Track, AccountId) -> Unit = { _, _ -> },
    onSetGroupFolded: (AccountId, String, String, Boolean) -> Unit = { _, _, _, _ -> },
    onAddToEnd: (List<Track>, org.tegro.yamp.domain.account.AccountId) -> Unit = { _, _ -> },
    fitsActiveQueue: (List<Track>, AccountId) -> Boolean = { _, _ -> true },
    onOpen: (CatalogPage) -> Unit = {},
    onLoadMore: () -> Unit = {},
    playlistOps: (AccountId) -> Set<PlaylistOp> = { PlaylistOp.entries.toSet() },
    playlistEditable: (AccountId, MediaRef) -> Boolean = { _, _ -> true },
    playlistReason: (AccountId) -> PlaylistUnavailableReason? = { null },
    onCreatePlaylist: (AccountId, String) -> Unit = { _, _ -> },
    onDownloadLikes: (AccountId) -> Unit = {},
    onCancelDownload: (AccountId) -> Unit = {},
    onPlaySection: (List<Track>, String?, Boolean) -> Unit = { _, _, _ -> }
): CatalogActions = CatalogActions(
    onBack = onBack, onRetry = onRetry, onPlay = onPlay, onToggleLike = onToggleLike, onSetGroupFolded = onSetGroupFolded,
    onAddToEnd = onAddToEnd, fitsActiveQueue = fitsActiveQueue, onOpen = onOpen, onLoadMore = onLoadMore, playlistOps = playlistOps,
    playlistEditable = playlistEditable, playlistReason = playlistReason, onCreatePlaylist = onCreatePlaylist,
    onDownloadLikes = onDownloadLikes, onCancelDownload = onCancelDownload, onPlaySection = onPlaySection
)

/** Search results as the app gets them: each with the account that found it. */
internal fun <T> List<T>.foundBy(account: AccountId): List<org.tegro.yamp.data.provider.Sourced<T>> =
    map { org.tegro.yamp.data.provider.Sourced(it, account) }
