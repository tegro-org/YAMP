package org.tegro.yamp.presentation.likes

import org.tegro.yamp.presentation.NoDownloadedItems
import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.history.DayKey
import org.tegro.yamp.presentation.history.DaySection
import org.tegro.yamp.presentation.history.HistoryRow
import org.tegro.yamp.presentation.history.HistoryScreen
import org.tegro.yamp.presentation.history.HistoryUiState
import org.tegro.yamp.presentation.main.HomeJellyfinActions
import org.tegro.yamp.presentation.main.HomeJellyfinGroup
import org.tegro.yamp.presentation.main.HomeJellyfinGroupView
import org.tegro.yamp.presentation.main.SearchAccounts
import org.tegro.yamp.presentation.main.SearchScreen
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.main.components.TrackContextMenu

/**
 * docs/favourites.md §7, step 2: where a screen shows a heart is decided by [LocalTrackHearts] (the track's own account's
 * provider), not by the track's service. A Jellyfin row gets its heart the moment its provider says so; a Yandex row
 * loses it when its account's provider says no; the heart carries the row's account on the way out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class HeartsByCapabilityScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val yandex = AccountId.yandex("301")
    private val jellyfin = AccountId.jellyfin("srv", "alex")

    private fun song(ref: TrackRef, title: String) =
        Track(ref, title, emptyList(), album = null, durationMs = null, cover = null, explicit = false)

    private val yandexSong = song(TrackRef.yandex("5"), "Yandex song")
    private val jellyfinSong = song(TrackRef.of("jellyfin@srv", "t1"), "Jellyfin song")

    /** What the providers say: [accounts] can heart tracks; a track is asked as its [owner] names it. */
    private class Says(private val accounts: Set<AccountId>, private val owner: (Track, AccountId?) -> AccountId?) : TrackHearts {
        override fun canHeart(track: Track, account: AccountId?) = owner(track, account) in accounts
        override fun canHeartIn(account: AccountId?) = account in accounts
    }

    private fun says(accounts: Set<AccountId> = emptySet()) = Says(accounts) { track, given ->
        given ?: if (track.ref.provider.startsWith("jellyfin")) jellyfin else yandex
    }

    private val hearts = mutableListOf<Pair<String, AccountId?>>()
    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> },
        onToggleLike = { t, account -> hearts += t.ref.id to account }
    )

    private fun show(says: TrackHearts, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = true
        compose.setContent { CompositionLocalProvider(LocalTrackHearts provides says) { content() } }
    }

    private fun heartCount() = compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya)).fetchSemanticsNodes().size

    private fun search(results: List<Track>, accounts: SearchAccounts, liked: Map<String, Set<String>> = emptyMap(), onLike: (Track) -> Unit = {}) = @Composable {
        SearchScreen(
            query = "song", onQueryChange = {}, results = results, weeklyHits = emptyList(), trendTracks = emptyList(),
            isSearching = false, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
            onTrackClick = { _, _, _ -> }, onToggleLike = onLike, accounts = accounts, likedIdsByAccount = liked
        )
    }

    @Test
    fun aJellyfinSearchResultGetsAHeartWhenItsProviderSaysSoAndNoneWhenItDoesNot() {
        val accounts = SearchAccounts(tracks = listOf(jellyfin))
        show(says(setOf(jellyfin)), search(listOf(jellyfinSong), accounts))
        assertEquals(1, heartCount())
    }

    @Test
    fun aJellyfinSearchResultWithoutTrackFavouritesHasNoHeart() {
        show(says(), search(listOf(jellyfinSong), SearchAccounts(tracks = listOf(jellyfin))))
        assertEquals(0, heartCount())
    }

    @Test
    fun aYandexSearchResultStillActsOnTheContextAndGoesOutWithoutAnAccount() {
        val tapped = mutableListOf<Track>()
        show(says(setOf(yandex)), search(listOf(yandexSong), SearchAccounts(tracks = listOf(yandex)), onLike = { tapped += it }))
        assertEquals(1, heartCount())
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya)).onFirst().performClick()
        assertEquals(listOf(yandexSong), tapped)
    }

    private fun history() = @Composable {
        val state = HistoryUiState(days = listOf(DaySection(DayKey.Today, listOf(HistoryRow(1, jellyfinSong, null, jellyfin)))), loading = false)
        HistoryScreen(
            state = state, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(), downloadedTrackIds = emptySet(),
            contentBottom = 0.dp, onBack = {}, onOpened = {}, onSelectFilter = {}, onTrackClick = { _, _ -> },
            onToggleLike = { t, account -> hearts += t.ref.id to account }, onClear = {}
        )
    }

    @Test
    fun aHistoryRowsHeartCarriesItsAccount() {
        show(says(setOf(jellyfin)), history())
        assertEquals(1, heartCount())
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya)).onFirst().performClick()
        assertEquals(listOf("t1" to jellyfin as AccountId?), hearts)
    }

    @Test
    fun aHistoryRowOfAProviderWithoutTrackFavouritesHasNoHeart() {
        show(says(), history())
        assertEquals(0, heartCount())
    }

    @Test
    fun aCataloguePagesRowsFollowThePagesAccountsProvider() {
        val album = Album(MediaRef("jellyfin@srv", "album", "al"), "Record", emptyList(), cover = null, year = null, trackCount = 1, tracks = listOf(jellyfinSong))
        val page = CatalogPageState(CatalogPage.Album("al", "Record", jellyfin), album = album, isLoading = false)
        show(says(setOf(jellyfin))) { CatalogPageScreen(page, null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        assertEquals(1, heartCount())
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya)).onFirst().performClick()
        assertEquals(listOf("t1" to jellyfin as AccountId?), hearts)
    }

    @Test
    fun aCataloguePageOfAProviderWithoutTrackFavouritesHidesTheHeartEvenForYandex() {
        val album = Album(MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5"), "Record", emptyList(), cover = null, year = null, trackCount = 1, tracks = listOf(yandexSong))
        show(says()) { CatalogPageScreen(CatalogPageState(CatalogPage.Album("5", "Record", yandex), album = album, isLoading = false), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        assertEquals(0, heartCount())
    }

    @Test
    fun aHomeFavouritesRowGetsItsHeartAndItGoesToTheGroupsAccount() {
        val group = HomeJellyfinGroup(jellyfin, "Home Media", favourites = listOf(jellyfinSong), favouriteCount = 1)
        val liked = mutableListOf<Pair<String, AccountId>>()
        show(says(setOf(jellyfin))) {
            HomeJellyfinGroupView(
                group, null, header = false,
                HomeJellyfinActions({}, { _, _, _ -> }, { _, _, _ -> }, onToggleLike = { t, a -> liked += t.ref.id to a })
            )
        }
        assertEquals(1, heartCount())
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya)).onFirst().performClick()
        assertEquals(listOf("t1" to jellyfin), liked)
    }

    @Test
    fun theTrackMenusLikeRowIsThereWhenItsAccountCanLike() {
        show(says(setOf(jellyfin))) {
            CompositionLocalProvider(org.tegro.yamp.presentation.main.components.LocalTrackAccount provides jellyfin) {
                TrackContextMenu(
                    track = jellyfinSong, inPlaylist = null, playlists = emptyList(), isLiked = false, startWithPlaylists = false,
                    onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {}
                )
            }
        }
        compose.waitForIdle()
        assertEquals("another provider's track says favourites, not Liked (5b)", 1, compose.onAllNodesWithText(context.getString(R.string.fav_add)).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText(context.getString(R.string.track_menu_like)).fetchSemanticsNodes().size)
    }

    @Test
    fun aYandexTracksMenuKeepsItsLikedWording() {
        show(says(setOf(yandex))) {
            TrackContextMenu(
                track = yandexSong, inPlaylist = null, playlists = emptyList(), isLiked = false, startWithPlaylists = false,
                onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {}
            )
        }
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithText(context.getString(R.string.track_menu_like)).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText(context.getString(R.string.fav_add)).fetchSemanticsNodes().size)
    }

    @Test
    fun theTrackMenuHasNoLikeRowWithoutTheCapability() {
        show(says()) {
            TrackContextMenu(
                track = yandexSong, inPlaylist = null, playlists = emptyList(), isLiked = false, startWithPlaylists = false,
                onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {}
            )
        }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText(context.getString(R.string.track_menu_like)).fetchSemanticsNodes().size)
    }
}
