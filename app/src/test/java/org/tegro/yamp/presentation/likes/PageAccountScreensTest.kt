package org.tegro.yamp.presentation.likes

import org.tegro.yamp.data.provider.Sourced
import androidx.compose.ui.test.onAllNodesWithText
import org.tegro.yamp.presentation.testCatalogActions
import org.tegro.yamp.presentation.NoDownloadedItems
import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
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
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.history.DayKey
import org.tegro.yamp.presentation.history.DaySection
import org.tegro.yamp.presentation.history.HistoryRow
import org.tegro.yamp.presentation.history.HistoryScreen
import org.tegro.yamp.presentation.history.HistoryUiState
import org.tegro.yamp.presentation.foundBy
import org.tegro.yamp.presentation.main.SearchScreen
import org.tegro.yamp.presentation.main.components.LocalTrackMenu
import org.tegro.yamp.presentation.main.components.TrackMenuLauncher
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaMenuLauncher
import org.tegro.yamp.presentation.media.MediaTarget

/**
 * docs/one-page-per-section.md rows 11–13, 21, 22: what a row of a page, of History or of Search hands on — the heart,
 * the track menu and the album / artist menu carry the account. A is in context, B is not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class PageAccountScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val a = AccountId.yandex("301")
    private val b = AccountId.yandex("302")

    private fun song(ref: TrackRef, title: String) =
        Track(ref, title, emptyList(), album = null, durationMs = null, cover = null, explicit = false)

    private val menus = mutableListOf<AccountId?>()
    private val hearts = mutableListOf<Pair<String, AccountId?>>()
    private val held = mutableListOf<MediaTarget>()

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = true
        compose.setContent {
            CompositionLocalProvider(
                LocalTrackMenu provides TrackMenuLauncher { _, _, account -> menus += account },
                LocalMediaMenu provides MediaMenuLauncher { held += it }
            ) { content() }
        }
    }

    private val track = song(TrackRef.yandex("5"), "Song")
    private val album = Album(MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5"), "Record", emptyList(), cover = null, year = null, trackCount = 1, tracks = listOf(track))

    private val actions = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> },
        onToggleLike = { t, account -> hearts += t.ref.id to account }
    )

    private fun heart() = compose.onNodeWithContentDescription(context.getString(R.string.cd_nravitsya)).performClick()

    private fun trackMenu() = compose.onNodeWithContentDescription(context.getString(R.string.cd_track_menu)).performClick()

    @Test
    fun anAlbumPagesHeartAndMenusAreThePagesAccounts() {
        show { CatalogPageScreen(CatalogPageState(CatalogPage.Album("5", "Record", b), album = album, isLoading = false), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        heart()
        trackMenu()
        compose.onNodeWithContentDescription(context.getString(R.string.cd_media_menu)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("5" to b as AccountId?), hearts)
        assertEquals(listOf(b as AccountId?), menus)
        assertEquals(b, held.single().account)
    }

    @Test
    fun anArtistPagesTrackMenuIsThePagesAccount() {
        val artist = org.tegro.yamp.presentation.catalog.ArtistPage(
            Artist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "7"), "Band", cover = null), listOf(track), emptyList()
        )
        show { CatalogPageScreen(CatalogPageState(CatalogPage.Artist("7", "Band", a), artist = artist, isLoading = false), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        heart()
        trackMenu()
        compose.waitForIdle()
        assertEquals(listOf("5" to a as AccountId?), hearts)
        assertEquals(listOf(a as AccountId?), menus)
    }

    @Test
    fun aHistoryRowsHeartAndMenuAreItsAccounts() {
        val tapped = mutableListOf<AccountId?>()
        val state = HistoryUiState(days = listOf(DaySection(DayKey.Today, listOf(HistoryRow(1, track, null, b)))), loading = false)
        show {
            HistoryScreen(
                state = state, currentTrackId = null, isPlaying = false, downloadedTrackIds = emptySet(),
                contentBottom = 0.dp, onBack = {}, onOpened = {}, onSelectFilter = {},
                onTrackClick = { _, account -> tapped += account },
                onToggleLike = { t, account -> hearts += t.ref.id to account },
                onClear = {}, likedIdsByAccount = mapOf(b.value to setOf("5"))
            )
        }
        heart()
        trackMenu()
        compose.onNodeWithText("Song").performClick()
        compose.waitForIdle()
        assertEquals(listOf("5" to b as AccountId?), hearts)
        assertEquals(listOf(b as AccountId?), menus)
        assertEquals(listOf(b as AccountId?), tapped)
    }

    /** B7: a list header's "Add to end" shows only when the active queue can take the list; "Add to queue…" stays. */
    private fun headerMenu(fits: Boolean, content: @Composable (org.tegro.yamp.presentation.catalog.CatalogActions) -> Unit) {
        val asked = mutableListOf<List<Track>>()
        compose.mainClock.autoAdvance = true
        compose.setContent { content(testCatalogActions(fitsActiveQueue = { tracks, _ -> asked += tracks; fits })) }
        compose.onNodeWithContentDescription(context.getString(R.string.cd_playlist_menu)).performClick()
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithText(context.getString(R.string.track_menu_add_to_queue)).fetchSemanticsNodes().size)
        assertEquals(if (fits) 1 else 0, compose.onAllNodesWithText(context.getString(R.string.track_menu_add_to_end)).fetchSemanticsNodes().size)
        assertEquals(listOf(track), asked.last())
    }

    private fun albumHeader(fits: Boolean) = headerMenu(fits) { actions ->
        // No album menu is provided: the header's ⋮ is the plain list menu
        CatalogPageScreen(CatalogPageState(CatalogPage.Album("5", "Record", b), album = album, isLoading = false), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet())
    }

    private fun playlistHeader(fits: Boolean) = headerMenu(fits) { actions ->
        org.tegro.yamp.presentation.main.PlaylistScreen(
            opened = org.tegro.yamp.presentation.main.OpenedPlaylist(
                org.tegro.yamp.domain.media.Playlist(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "p"), "Road", 1, null, false), listOf(track), isLoading = false
            ),
            account = b, fitsActiveQueue = actions.fitsActiveQueue, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
            downloadedTrackIds = emptySet(), contentBottom = 0.dp, onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {},
            onRetry = {}, onRename = {}, onDelete = {}, onAddToEnd = { actions.onAddToEnd(it, b) }
        )
    }

    @Test
    fun anAlbumHeaderHidesAddToEndWhenTheQueueCannotTakeIt() = albumHeader(fits = false)

    @Test
    fun anAlbumHeaderOffersAddToEndWhenTheQueueTakesIt() = albumHeader(fits = true)

    @Test
    fun aPlaylistHeaderHidesAddToEndWhenTheQueueCannotTakeIt() = playlistHeader(fits = false)

    @Test
    fun aPlaylistHeaderOffersAddToEndWhenTheQueueTakesIt() = playlistHeader(fits = true)

    @Test
    fun searchResultsOfTwoUsersOnOneServerShowAndCarryTheirAccount() {
        val alex = AccountId.jellyfin("srv", "alex")
        val sam = AccountId.jellyfin("srv", "sam")
        val shared = song(TrackRef.of("jellyfin@srv", "t1"), "Shared song")
        val sharedAlbum = Album(MediaRef("jellyfin@srv", "album", "al"), "Shared record", emptyList(), cover = null, year = null, trackCount = 1)
        val sharedArtist = Artist(MediaRef("jellyfin@srv", "artist", "ar"), "Shared band", cover = null)
        val tapped = mutableListOf<Pair<Int, AccountId>>()
        // Both users' servers can favourite tracks
        val everyHeart = object : org.tegro.yamp.data.favourites.TrackHearts {
            override fun canHeart(track: Track, account: AccountId) = true
            override fun canHeartIn(account: AccountId) = true
            override fun canHeartByRef(track: Track) = true
        }
        show {
            CompositionLocalProvider(org.tegro.yamp.presentation.main.components.LocalTrackHearts provides everyHeart) {
            SearchScreen(
                query = "shared", onQueryChange = {}, results = listOf(Sourced(shared, alex), Sourced(shared, sam)),
                weeklyHits = emptyList(), trendTracks = emptyList(), isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, list, account -> tapped += list.size to account }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> },
                onToggleLike = { _, account -> hearts += "t1" to account },
                // The same refs twice: a list keyed by the ref alone would crash here
                artists = listOf(Sourced(sharedArtist, alex), Sourced(sharedArtist, sam)),
                albums = listOf(Sourced(sharedAlbum, alex), Sourced(sharedAlbum, sam)),
                onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap()
            )
            }
        }
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_track_menu))[1].performClick()
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_track_menu)).onFirst().performClick()
        compose.waitForIdle()
        assertEquals(listOf(sam as AccountId?, alex as AccountId?), menus)
        // The second user's row: its heart and its tap are that user's, and it queues that user's results only
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_nravitsya))[1].performClick()
        compose.onAllNodesWithText("Shared song")[1].performClick()
        compose.waitForIdle()
        assertEquals(listOf("t1" to sam as AccountId?), hearts)
        assertEquals(listOf(1 to sam), tapped)
    }

    @Test
    fun aYandexResultOpensItsPageAndItsMenusInTheAccountThatFoundIt() {
        val artist = Artist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "7"), "Found band", cover = null)
        val opened = mutableListOf<AccountId?>()
        show {
            SearchScreen(
                query = "found", onQueryChange = {}, results = listOf(track).foundBy(a), weeklyHits = emptyList(), trendTracks = emptyList(),
                isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, account -> hearts += "5" to account },
                artists = listOf(artist).foundBy(a),
                onArtistClick = { _, account -> opened += account }, onAlbumClick = { _, _ -> },
                likedIdsByAccount = emptyMap()
            )
        }
        // The best result's card is the artist: its click, then its long press
        val card = compose.onAllNodes(androidx.compose.ui.test.hasText("Found band") and androidx.compose.ui.test.hasClickAction()).onFirst()
        card.performClick()
        card.performSemanticsAction(SemanticsActions.OnLongClick)
        heart()
        trackMenu()
        compose.waitForIdle()
        assertEquals(listOf(a as AccountId?), opened)
        assertEquals(a, held.single().account)
        assertEquals(listOf("5" to a as AccountId?), hearts)
        assertEquals(listOf(a as AccountId?), menus)
    }
}
