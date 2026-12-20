package org.tegro.yamp.presentation.likes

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
import org.tegro.yamp.data.history.HistoryEntity
import org.tegro.yamp.data.history.HistoryItem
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
import org.tegro.yamp.presentation.main.SearchAccounts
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

    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> },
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

    private fun item(account: String?) = HistoryItem(
        HistoryEntity(id = 1, ref = track.ref.value, trackId = "5", title = "Song", artist = "Band", startedAt = 0, account = account),
        track
    )

    @Test
    fun aHistoryRowKeepsItsAccountWhileThatIsSignedIn() {
        assertEquals(b, historyRowOf(item(b.value), setOf(a.value, b.value)).account)
        assertEquals(null, historyRowOf(item(b.value), setOf(a.value)).account)
        assertEquals(null, historyRowOf(item(null), setOf(a.value)).account)
    }

    @Test
    fun aHistoryRowsHeartAndMenuAreItsAccounts() {
        val tapped = mutableListOf<AccountId?>()
        val state = HistoryUiState(days = listOf(DaySection(DayKey.Today, listOf(HistoryRow(1, track, null, b)))), loading = false)
        show {
            HistoryScreen(
                state = state, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(), downloadedTrackIds = emptySet(),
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
    fun searchResultsOfTwoUsersOnOneServerShowAndCarryTheirAccount() {
        val alex = AccountId.jellyfin("srv", "alex")
        val sam = AccountId.jellyfin("srv", "sam")
        val shared = song(TrackRef.of("jellyfin@srv", "t1"), "Shared song")
        val sharedAlbum = Album(MediaRef("jellyfin@srv", "album", "al"), "Shared record", emptyList(), cover = null, year = null, trackCount = 1)
        val sharedArtist = Artist(MediaRef("jellyfin@srv", "artist", "ar"), "Shared band", cover = null)
        show {
            SearchScreen(
                query = "shared", onQueryChange = {}, results = listOf(shared, shared), weeklyHits = emptyList(), trendTracks = emptyList(),
                isSearching = false, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
                // The same refs twice: a list keyed by the ref alone would crash here
                onTrackClick = { _, _, _ -> }, onToggleLike = {},
                artists = listOf(sharedArtist, sharedArtist), albums = listOf(sharedAlbum, sharedAlbum),
                accounts = SearchAccounts(listOf(alex, sam), listOf(alex, sam), listOf(alex, sam))
            )
        }
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_track_menu))[1].performClick()
        compose.onAllNodesWithContentDescription(context.getString(R.string.cd_track_menu)).onFirst().performClick()
        compose.waitForIdle()
        assertEquals(listOf(sam as AccountId?, alex as AccountId?), menus)
    }

    @Test
    fun aYandexResultOpensItsPageInItsAccountButItsMenuStaysTheContexts() {
        val artist = Artist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "7"), "Found band", cover = null)
        val opened = mutableListOf<AccountId?>()
        show {
            SearchScreen(
                query = "found", onQueryChange = {}, results = listOf(track), weeklyHits = emptyList(), trendTracks = emptyList(),
                isSearching = false, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
                onTrackClick = { _, _, _ -> }, onToggleLike = {}, artists = listOf(artist),
                onArtistClick = { _, account -> opened += account },
                accounts = SearchAccounts(tracks = listOf(a), artists = listOf(a))
            )
        }
        // The best result's card is the artist: its click, then its long press
        val card = compose.onAllNodes(androidx.compose.ui.test.hasText("Found band") and androidx.compose.ui.test.hasClickAction()).onFirst()
        card.performClick()
        card.performSemanticsAction(SemanticsActions.OnLongClick)
        trackMenu()
        compose.waitForIdle()
        assertEquals(listOf(a as AccountId?), opened)
        assertEquals(null, held.single().account)
        assertEquals(listOf(null as AccountId?), menus)
    }
}
