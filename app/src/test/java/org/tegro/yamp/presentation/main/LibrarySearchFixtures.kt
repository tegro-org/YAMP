package org.tegro.yamp.presentation.main

import androidx.compose.runtime.Composable
import org.tegro.yamp.data.download.DownloadStatus
import org.tegro.yamp.data.provider.ComposedSearch
import org.tegro.yamp.data.provider.Sourced
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.account.providerAccountTags
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.testSettingsActions

private val anna = AccountId.yandex("1")
private val alex = AccountId.jellyfin("srv1", "u1")

/** Shared screenshots describe a single sample collection, or supply their own sections. */
@Composable
internal fun LibraryScreen(
    tracks: List<Track>,
    isLoading: Boolean,
    downloadedTrackIds: Set<String>,
    onTrackClick: (String) -> Unit,
    onPlayAllClick: () -> Unit,
    onShuffleClick: () -> Unit,
    onDownloadAllClick: () -> Unit,
    onCancelDownload: () -> Unit,
    controlsOnLeft: Boolean = false,
    downloadStatus: DownloadStatus = DownloadStatus.Idle,
    playlists: List<Playlist> = emptyList(),
    sections: List<AccountLibrary> = emptyList(),
    accountTags: List<AccountTag> = emptyList(),
    yandex: Boolean = true,
    historyCount: Int = 0
) {
    val sample = AccountLibrary(
        anna, "Anna", "Yandex",
        mapOf(
            LibraryRow.LIKED to tracks.size, LibraryRow.PLAYLISTS to playlists.size,
            LibraryRow.DOWNLOADED to tracks.count { it.ref.id in downloadedTrackIds }
        ),
        liked = tracks, loading = isLoading
    )
    LibraryScreen(
        sections = if (yandex && sections.isEmpty()) listOf(sample) else sections,
        controlsOnLeft = controlsOnLeft, accountTags = accountTags, historyCount = historyCount,
        settingsActions = testSettingsActions(), downloadStatus = downloadStatus, onOpenPage = {},
        onDownloadAllClick = onDownloadAllClick, onCancelDownload = onCancelDownload,
        onRecentTrackClick = { id, _, _ -> onTrackClick(id) },
        onPlayFavourites = { _, shuffle -> if (shuffle) onShuffleClick() else onPlayAllClick() }
    )
}

/** The merged screenshot alternates Anna and Alex; other screenshots show only Anna's catalogue. */
@Composable
internal fun SearchScreen(
    query: String,
    onQueryChange: (String) -> Unit,
    results: List<Track>,
    weeklyHits: List<Track>,
    trendTracks: List<Track>,
    isSearching: Boolean,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    onTrackClick: (String, List<Track>, AccountId) -> Unit,
    onToggleLike: (Track) -> Unit,
    history: List<String> = emptyList(),
    initiallyShowHistory: Boolean = false,
    artists: List<Artist> = emptyList(),
    albums: List<Album> = emptyList(),
    badges: Boolean = false
) {
    val accounts = listOfNotNull(
        ProviderAccount(Provider.YANDEX, anna, "Anna", null, true),
        if (badges) ProviderAccount(Provider.JELLYFIN, alex, "Alex · Home Media", null, false) else null
    )
    fun <T> fromSample(index: Int, item: T) = Sourced(item, accounts[index % accounts.size].id)
    SearchScreen(
        query = query, onQueryChange = onQueryChange, history = history, initiallyShowHistory = initiallyShowHistory,
        found = ComposedSearch(results.mapIndexed(::fromSample), artists.mapIndexed(::fromSample), albums.mapIndexed(::fromSample)),
        charts = SearchCharts(anna, weeklyHits, trendTracks), isSearching = isSearching, currentTrackId = currentTrackId,
        isPlaying = isPlaying, playingAccount = anna, likedIdsByAccount = mapOf(anna.value to likedTrackIds),
        accountTags = providerAccountTags(accounts), onTrackClick = onTrackClick, onToggleLike = { track, _ -> onToggleLike(track) },
        onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, onLoadMoreHits = {}, onLoadMoreTrends = {},
        onSubmit = {}, onRemoveFromHistory = {}, onClearHistory = {}
    )
}
