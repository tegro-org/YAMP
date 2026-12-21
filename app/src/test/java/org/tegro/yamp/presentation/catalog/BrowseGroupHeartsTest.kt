package org.tegro.yamp.presentation.catalog

import org.tegro.yamp.presentation.testCatalogActions
import org.tegro.yamp.presentation.NoDownloadedItems
import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.model.ViewMode
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.media.LocalItemHearts

/**
 * 5b step 8 (docs/favourites.md decision 7, canvas `p5-group-heart-detail`): a filled, clickable heart on every row and card of the
 * «Favourites» group of the browse pages, and nowhere else. It is decided by the item's group, then by the item's own account's
 * capability; a tap removes the favourite through `ItemHearts.remove` and does not open the item.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class BrowseGroupHeartsTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val jellyfin = AccountId.jellyfin("srv1", "u1")
    private val device = AccountId.local()
    private val yandex = AccountId.yandex("301")
    private val opened = mutableListOf<CatalogPage>()
    private val actions = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> },
        onOpen = { opened += it }
    )

    private val remove get() = context.getString(R.string.fav_remove)
    private fun hearts() = compose.onAllNodesWithContentDescription(remove).fetchSemanticsNodes().size

    private fun album(provider: String, id: String) =
        BrowseItem.OfAlbum(Album(MediaRef(provider, "album", id), "Album $id", listOf(ArtistBrief(null, "Band")), cover = null, year = null, trackCount = 6))

    private fun artist(provider: String, id: String) = BrowseItem.OfArtist(Artist(MediaRef(provider, "artist", id), "Artist $id", cover = null))

    private fun playlist(provider: String, id: String) =
        BrowseItem.OfPlaylist(Playlist(MediaRef(provider, "playlist", id), "List $id", 10, cover = null, isPublic = false))

    private fun albums(provider: String) = (1..6).map { album(provider, "$it") }

    private fun page(kind: BrowseKind, account: AccountId, items: List<BrowseItem>, groups: BrowseGroups?) = CatalogPageState(
        page = CatalogPage.Browse(kind, "Page", account),
        browse = BrowseList(items, next = null, groups = groups),
        isLoading = false
    )

    private fun show(hearts: FakeItemHearts, state: () -> CatalogPageState, mode: ViewMode = ViewMode.LIST) {
        compose.mainClock.autoAdvance = true
        compose.setContent {
            CompositionLocalProvider(LocalItemHearts provides hearts) {
                CatalogPageScreen(state(), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), viewMode = mode)
            }
        }
    }

    private val everything = FakeItemHearts(FavKind.entries.toSet())

    @Test
    fun onlyTheRowsOfTheFavouritesGroupHaveAHeartInList() {
        show(everything, { page(BrowseKind.ALBUMS, jellyfin, albums("jellyfin@srv1"), BrowseGroups(favourites = 2, all = 4)) })
        assertEquals("two favourites, four rows of «All» without", 2, hearts())
    }

    @Test
    fun onlyTheCardsOfTheFavouritesGroupHaveAHeartInGrid() {
        show(everything, { page(BrowseKind.ALBUMS, jellyfin, albums("jellyfin@srv1"), BrowseGroups(favourites = 3, all = 3)) }, ViewMode.GRID)
        assertEquals(3, hearts())
    }

    @Test
    fun aRoundArtistCoverHasItToo() {
        val artists = (1..5).map { artist("local", "$it") }
        show(everything, { page(BrowseKind.ARTISTS, device, artists, BrowseGroups(favourites = 2, all = 3)) }, ViewMode.GRID)
        assertEquals(2, hearts())
    }

    @Test
    fun aPageWithoutFavouritesHasNoHeart() {
        show(everything, { page(BrowseKind.ALBUMS, jellyfin, albums("jellyfin@srv1"), groups = null) })
        assertEquals(0, hearts())
    }

    @Test
    fun theYandexAlbumsAndArtistsPagesHaveNoHeartEvenThoughTheAccountCanFavouriteThem() {
        // Liked only, no groups: every row is a favourite already, the heart would say nothing (decision 7)
        show(everything, { page(BrowseKind.ALBUMS, yandex, albums("yandex"), groups = null) })
        assertEquals(0, hearts())
    }

    @Test
    fun theYandexLikedPlaylistsGroupHasTheHeartAndMyPlaylistsHasNone() {
        val items = listOf(playlist("yandex", "999:7"), playlist("yandex", "888:3"), playlist("yandex", "301:1"), playlist("yandex", "301:2"))
        show(everything, { page(BrowseKind.PLAYLISTS, yandex, items, BrowseGroups(favourites = 2, all = 2, own = true)) })
        assertEquals(2, hearts())
    }

    @Test
    fun theDevicesPlaylistsGroupHasTheHeart() {
        val items = listOf(playlist("local", "1"), playlist("local", "2"), playlist("local", "3"))
        show(everything, { page(BrowseKind.PLAYLISTS, device, items, BrowseGroups(favourites = 1, all = 2)) })
        assertEquals(1, hearts())
    }

    @Test
    fun aKindTheItemsAccountCannotFavouriteHasNoHeart() {
        // Only albums can be favourited: the grouped artists and playlists show none
        val albumsOnly = FakeItemHearts(setOf(FavKind.ALBUM))
        show(albumsOnly, { page(BrowseKind.ARTISTS, jellyfin, (1..4).map { artist("jellyfin@srv1", "$it") }, BrowseGroups(favourites = 2, all = 2)) })
        assertEquals(0, hearts())
    }

    @Test
    fun anotherAccountsCapabilityDoesNotGiveThisPageAHeart() {
        val onlyJellyfin = FakeItemHearts(setOf(FavKind.ALBUM), only = setOf(jellyfin))
        show(onlyJellyfin, { page(BrowseKind.ALBUMS, device, albums("local"), BrowseGroups(favourites = 2, all = 4)) })
        assertEquals(0, hearts())
    }

    @Test
    fun noProviderHeartsMeansNoHeart() {
        // The default (a preview, a screenshot test): nothing is drawn
        compose.setContent {
            CatalogPageScreen(page(BrowseKind.ALBUMS, jellyfin, albums("jellyfin@srv1"), BrowseGroups(2, 4)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet())
        }
        assertEquals(0, hearts())
    }

    @Test
    fun aTapRemovesThroughTheAccountAndDoesNotOpenTheItem() {
        val hearts = FakeItemHearts(setOf(FavKind.ALBUM), favourites = setOf(MediaRef("jellyfin@srv1", "album", "1"), MediaRef("jellyfin@srv1", "album", "2")))
        show(hearts, { page(BrowseKind.ALBUMS, jellyfin, albums("jellyfin@srv1"), BrowseGroups(favourites = 2, all = 4)) })
        compose.onAllNodesWithContentDescription(remove)[1].performClick()
        compose.waitForIdle()
        assertEquals(listOf(Triple<AccountId?, MediaRef, FavKind>(jellyfin, MediaRef("jellyfin@srv1", "album", "2"), FavKind.ALBUM)), hearts.removed)
        assertTrue("the row did not open", opened.isEmpty())
    }

    @Test
    fun aTapOnTheCardHeartDoesNotOpenTheItemEither() {
        val hearts = FakeItemHearts(setOf(FavKind.PLAYLIST))
        val items = listOf(playlist("local", "1"), playlist("local", "2"))
        show(hearts, { page(BrowseKind.PLAYLISTS, device, items, BrowseGroups(favourites = 1, all = 1)) }, ViewMode.GRID)
        compose.onAllNodesWithContentDescription(remove)[0].performClick()
        compose.waitForIdle()
        assertEquals(listOf(Triple<AccountId?, MediaRef, FavKind>(device, MediaRef("local", "playlist", "1"), FavKind.PLAYLIST)), hearts.removed)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun afterTheTapTheRowIsInAllAndTheLastFavouriteTakesTheGroupAway() {
        val items = albums("jellyfin@srv1")
        var members by mutableStateOf(setOf(items[0].key, items[1].key))
        val hearts = FakeItemHearts(setOf(FavKind.ALBUM))
        // The page's own derivation (the view model's `GroupSource.list` does the same) over the set the tap changes
        val state = {
            val grouped = groupBrowse(items, read = emptyList(), members = members, total = null, byName = false)
            page(BrowseKind.ALBUMS, jellyfin, grouped.items, grouped.groups)
        }
        show(hearts, state)
        assertEquals(2, hearts())
        compose.onAllNodesWithContentDescription(remove)[0].performClick()
        members = members - items[0].key
        compose.waitForIdle()
        assertEquals(1, hearts())
        compose.onAllNodesWithContentDescription(remove)[0].performClick()
        members = emptySet()
        compose.waitForIdle()
        assertEquals("no favourites: no group, no heart", 0, hearts())
    }

    @Test
    fun theHeartActionIsNullForAGenreAndForAnItemTheAccountRefuses() {
        val ok = FakeItemHearts(FavKind.entries.toSet())
        assertNull(favouriteHeartAction(BrowseItem.OfGenre(Genre(MediaRef("jellyfin@srv1", "genre", "g"), "Rock", cover = null)), jellyfin, ok))
        assertNotNull(favouriteHeartAction(album("jellyfin@srv1", "1"), jellyfin, ok))
        assertNull(favouriteHeartAction(album("jellyfin@srv1", "1"), jellyfin, FakeItemHearts(setOf(FavKind.ARTIST))))
        assertNull(favouriteHeartAction(album("local", "1"), device, FakeItemHearts(setOf(FavKind.ALBUM), only = setOf(jellyfin))))
    }
}
