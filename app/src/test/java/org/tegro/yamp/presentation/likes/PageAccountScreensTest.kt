package org.tegro.yamp.presentation.likes

import org.tegro.yamp.presentation.NoDownloadedItems
import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertCountEquals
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
import org.tegro.yamp.data.history.HistoryEntity
import org.tegro.yamp.data.history.HistoryItem
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.provider.ComposedSearch
import org.tegro.yamp.data.provider.Sourced
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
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
import org.tegro.yamp.presentation.history.historyRowOf
import org.tegro.yamp.presentation.main.SearchTab
import org.tegro.yamp.presentation.main.NowPlaying
import org.tegro.yamp.presentation.main.RecentSearches
import org.tegro.yamp.presentation.main.SearchCharts
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.testSettingsActions
import org.tegro.yamp.presentation.account.removedAccountTag
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.main.components.LocalTrackMenu
import org.tegro.yamp.presentation.main.components.TrackMenuLauncher
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaMenuLauncher
import org.tegro.yamp.presentation.media.MediaTarget

/**
 * docs/one-page-per-section.md rows 11–13, 21, 22: what a row of a page, of History or of Search hands on — the heart,
 * the track menu and the album / artist menu carry the account even when a different account plays.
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

    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpen = {}, onPlay = { _, _, _, _ -> }, onPlaySection = { _, _, _, _ -> },
        onToggleLike = { t, account -> hearts += t.ref.id to account }
    )

    private fun heart() = compose.onNodeWithContentDescription(context.getString(R.string.cd_nravitsya)).performClick()

    private fun trackMenu() = compose.onNodeWithContentDescription(context.getString(R.string.cd_track_menu)).performClick()

    @Test
    @Config(qualifiers = "w1100dp-h720dp-land-xhdpi")
    fun eachLibraryColumnPlaysOnlyItsOwnAccount() {
        val alex = AccountId.jellyfin("srv", "alex")
        val sam = AccountId.jellyfin("srv", "sam")
        val plays = mutableListOf<Pair<AccountId, Boolean>>()
        show {
            LibraryScreen(
                sections = listOf(AccountLibrary(alex, "Alex", "Home"), AccountLibrary(sam, "Sam", "Home")),
                accountTags = listOf(removedAccountTag(alex.value, "Alex"), removedAccountTag(sam.value, "Sam")),
                onOpenPage = {}, settingsActions = testSettingsActions(), onCancelDownload = {}, onDownloadAllClick = {},
                onRecentTrackClick = { _, _, _ -> }, onPlayFavourites = { account, shuffle -> plays += account to shuffle }
            )
        }
        val play = compose.onAllNodesWithText(context.getString(R.string.library_listen))
        val shuffle = compose.onAllNodesWithText(context.getString(R.string.library_shuffle))
        play.assertCountEquals(2)
        shuffle.assertCountEquals(2)
        play[1].performClick()
        shuffle[0].performClick()
        assertEquals(listOf(sam to false, alex to true), plays)
    }

    @Test
    fun theSingleLibraryPairUsesItsRealOwner() {
        val plays = mutableListOf<AccountId>()
        show {
            LibraryScreen(
                sections = listOf(AccountLibrary(b, "Rock", "Yandex", liked = listOf(track))), accountTags = emptyList(),
                onOpenPage = {}, settingsActions = testSettingsActions(), onCancelDownload = {}, onDownloadAllClick = {},
                onRecentTrackClick = { _, _, _ -> }, onPlayFavourites = { account, _ -> plays += account }
            )
        }
        compose.onNodeWithText(context.getString(R.string.library_listen)).performClick()
        assertEquals(listOf(b), plays)
    }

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

    private fun item(account: String?) = HistoryItem(
        HistoryEntity(id = 1, ref = track.ref.value, trackId = "5", title = "Song", artist = "Band", startedAt = 0, account = account),
        track
    )

    @Test
    fun aSignedOutHistoryRowKeepsItsAccountButHasNoActionsUntilSignIn() {
        val signedIn = mapOf(a.value to removedAccountTag(a.value, "Anna"))
        val unavailable = historyRowOf(item(b.value), signedIn)
        assertEquals(b, unavailable.account)
        assertEquals(false, unavailable.signedIn)
        assertEquals(null, historyRowOf(item(null), signedIn).account)
        assertEquals(true, historyRowOf(item(b.value), signedIn + (b.value to removedAccountTag(b.value, "Rock"))).signedIn)
        show {
            HistoryScreen(
                state = HistoryUiState(days = listOf(DaySection(DayKey.Today, listOf(unavailable))), loading = false),
                currentTrackId = "5", playingAccount = a, isPlaying = true, likedIdsByAccount = mapOf(a.value to setOf("5")),
                contentBottom = 0.dp, onBack = {}, onOpened = {}, onSelectFilter = {},
                onTrackClick = { _, _ -> error("No playback") }, onToggleLike = { _, _ -> error("No heart") }, onClear = {}
            )
        }
        compose.onNodeWithText("Song").assertExists()
        compose.onNode(hasText("Song") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.cd_track_menu)).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.cd_nravitsya)).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.history_clear)).assertExists()
    }

    @Test
    fun aHistoryRowsHeartAndMenuAreItsAccounts() {
        val tapped = mutableListOf<AccountId?>()
        val state = HistoryUiState(days = listOf(DaySection(DayKey.Today, listOf(HistoryRow(1, track, null, b, true)))), loading = false)
        show {
            HistoryScreen(
                state = state, currentTrackId = null, isPlaying = false, playingAccount = a,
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

    @Test
    fun searchResultsOfTwoUsersOnOneServerShowAndCarryTheirAccount() = sameServerSearch()

    @Test
    @Config(qualifiers = "w1100dp-h720dp-land-xhdpi")
    fun wideSearchKeepsUsersApart() = sameServerSearch()

    private fun sameServerSearch() {
        val alex = AccountId.jellyfin("srv", "alex")
        val sam = AccountId.jellyfin("srv", "sam")
        val shared = song(TrackRef.of("jellyfin@srv", "t1"), "Shared song")
        val sharedAlbum = Album(MediaRef("jellyfin@srv", "album", "al"), "Shared record", emptyList(), cover = null, year = null, trackCount = 1)
        val sharedArtist = Artist(MediaRef("jellyfin@srv", "artist", "ar"), "Shared band", cover = null)
        val plays = mutableListOf<Pair<AccountId, List<Track>>>()
        val found = ComposedSearch(
            tracks = listOf(Sourced(shared, alex), Sourced(shared, sam)),
            artists = listOf(Sourced(sharedArtist, alex), Sourced(sharedArtist, sam)),
            albums = listOf(Sourced(sharedAlbum, alex), Sourced(sharedAlbum, sam))
        )
        show {
            CompositionLocalProvider(LocalTrackHearts provides object : TrackHearts {
                override fun canHeart(track: Track, account: AccountId?) = account == sam
                override fun canHeartIn(account: AccountId?) = account == sam
            }) {
                SearchTab(
                    now = NowPlaying(shared, true, false, PlaylistSource.SEARCH, emptySet(), alex),
                    query = "shared", found = found, charts = null, history = RecentSearches(null, emptyList()), isSearching = false,
                    accountTags = listOf(removedAccountTag(alex.value, "Alex"), removedAccountTag(sam.value, "Sam")),
                    likedIdsByAccount = mapOf(sam.value to setOf(shared.ref.id)), onQueryChange = {}, onSubmit = {},
                    onPlay = { _, list, _, owner -> plays += owner to list },
                    onToggleLike = { t, owner -> hearts += t.ref.id to owner }, onOpenPage = {},
                    onLoadMoreHits = {}, onLoadMoreTrends = {}, onRemoveFromHistory = { _, _ -> }, onClearHistory = {}
                )
            }
        }
        compose.onNode(hasText(context.getString(R.string.search_filter_tracks)) and hasClickAction()).performClick()
        compose.onNodeWithText("ALEX").assertExists()
        compose.onNodeWithText("SAM").assertExists()
        heart()
        compose.onAllNodesWithText("Shared song")[1].performClick()
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_track_menu))[1].performClick()
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_track_menu)).onFirst().performClick()
        compose.waitForIdle()
        assertEquals(listOf(sam as AccountId?, alex as AccountId?), menus)
        assertEquals(listOf("t1" to sam as AccountId?), hearts)
        assertEquals(listOf(sam to listOf(shared)), plays)
    }

    @Test
    fun chartPagingAndPlaybackUseTheDisplayedAccount() {
        val pages = mutableListOf<AccountId>()
        val plays = mutableListOf<Pair<AccountId, PlaylistSource>>()
        val trend = song(TrackRef.yandex("8"), "Trending")
        show {
            SearchTab(
                now = NowPlaying(track, true, false, PlaylistSource.LIBRARY, emptySet(), b),
                query = "", found = ComposedSearch(), charts = SearchCharts(a, listOf(track), listOf(trend)),
                history = RecentSearches(a, emptyList()), isSearching = false,
                accountTags = listOf(removedAccountTag(a.value, "Anna"), removedAccountTag(b.value, "Rock")),
                likedIdsByAccount = emptyMap(), onQueryChange = {}, onSubmit = {},
                onPlay = { _, _, source, owner -> plays += owner to source }, onToggleLike = { _, _ -> }, onOpenPage = {},
                onLoadMoreHits = { pages += it }, onLoadMoreTrends = { pages += it },
                onRemoveFromHistory = { _, _ -> }, onClearHistory = {}
            )
        }
        compose.onNodeWithText("ANNA").assertExists()
        compose.onNodeWithText("Song").performClick()
        assertEquals(listOf(a to PlaylistSource.TRENDS), plays)
        assertEquals(setOf(a), pages.toSet())
    }

    @Test
    fun bestTrackStartsOnlyTheResultOwnersListNotThePlayers() {
        val alex = AccountId.jellyfin("srv", "alex")
        val sam = AccountId.jellyfin("srv", "sam")
        val shared = song(TrackRef.of("jellyfin@srv", "t1"), "Shared song")
        val next = song(TrackRef.of("jellyfin@srv", "t2"), "Second song")
        val plays = mutableListOf<Pair<AccountId, List<Track>>>()
        show {
            SearchTab(
                now = NowPlaying(shared, true, false, PlaylistSource.SEARCH, emptySet(), sam),
                query = "shared", charts = null, history = RecentSearches(null, emptyList()), isSearching = false,
                found = ComposedSearch(tracks = listOf(Sourced(shared, alex), Sourced(next, alex), Sourced(shared, sam))),
                accountTags = emptyList(), likedIdsByAccount = emptyMap(), onQueryChange = {}, onSubmit = {},
                onPlay = { _, list, _, owner -> plays += owner to list },
                onToggleLike = { _, _ -> }, onOpenPage = {},
                onLoadMoreHits = {}, onLoadMoreTrends = {}, onRemoveFromHistory = { _, _ -> }, onClearHistory = {}
            )
        }
        compose.onAllNodesWithText("Shared song").onFirst().performClick()
        assertEquals(listOf(alex to listOf(shared, next)), plays)
    }

    @Test
    fun aYandexResultOpensItsPageAndBothMenusInItsOwnAccount() {
        val artist = Artist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "7"), "Found band", cover = null)
        val opened = mutableListOf<AccountId?>()
        show {
            SearchTab(
                now = NowPlaying(track, true, false, PlaylistSource.SEARCH, emptySet(), b),
                query = "found", onQueryChange = {}, charts = null, history = RecentSearches(a, emptyList()),
                found = ComposedSearch(tracks = listOf(Sourced(track, a)), artists = listOf(Sourced(artist, a))),
                isSearching = false, accountTags = emptyList(), likedIdsByAccount = emptyMap(), onSubmit = {},
                onPlay = { _, _, _, _ -> }, onToggleLike = { _, _ -> }, onOpenPage = { opened += it.account },
                onLoadMoreHits = {}, onLoadMoreTrends = {}, onRemoveFromHistory = { _, _ -> }, onClearHistory = {}
            )
        }
        // The best result's card is the artist: its click, then its long press
        val card = compose.onAllNodes(androidx.compose.ui.test.hasText("Found band") and androidx.compose.ui.test.hasClickAction()).onFirst()
        card.performClick()
        card.performSemanticsAction(SemanticsActions.OnLongClick)
        trackMenu()
        compose.waitForIdle()
        assertEquals(listOf(a as AccountId?), opened)
        assertEquals(a, held.single().account)
        assertEquals(listOf(a as AccountId?), menus)
    }
}
