package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.repository.SettingsRepository
import org.tegro.yamp.presentation.catalog.BrowseGroups
import org.tegro.yamp.presentation.catalog.BrowseItem
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.BrowseList
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5c step 1, the fold of the favourites groups (docs/phase-5c-download-covers-and-badges.md, "Favourites groups: collapse"):
 * the header is a button with its own label, a folded group keeps its header and count and lists no rows, the state is per account,
 * page kind and group, a page without groups has no button, and the 5b heart of a favourites row still removes the favourite.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class FoldedGroupsTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val collapse = context.getString(R.string.browse_group_collapse)
    private val expand = context.getString(R.string.browse_group_expand)
    private val jellyfin = AccountId.jellyfin("srv1", "u1")
    private val hearts = FakeItemHearts(FavKind.entries.toSet())

    private fun album(id: String, title: String) =
        BrowseItem.OfAlbum(Album(MediaRef("jellyfin@srv1", "album", id), title, listOf(ArtistBrief(null, "Band")), cover = null, year = null, trackCount = 6))

    private val items = listOf(album("1", "Night Drive"), album("2", "Paper Lanterns"), album("3", "Tidewater"), album("4", "Glasshouse"), album("5", "Low Orbit"))

    private fun state(groups: BrowseGroups?, kind: BrowseKind = BrowseKind.ALBUMS) = CatalogPageState(
        page = CatalogPage.Browse(kind, "Albums", jellyfin),
        browse = BrowseList(items, next = null, groups = groups), isLoading = false, serverName = "Home Media"
    )

    private fun hasClickLabel(label: String) =
        SemanticsMatcher("click label $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private class Taps {
        val calls = mutableListOf<List<Any>>()
    }

    @Test
    fun everyGroupHeaderIsAButtonThatSaysWhatItDoes() {
        compose.setContent {
            YandexMusicTheme { CatalogPageScreen(state(BrowseGroups(2, 3)), null, false, emptySet(), 0.dp, actions(), downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        }
        idle()
        compose.onAllNodes(hasClickLabel(collapse)).assertCountEquals(2)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountEquals(n: Int) =
        assertEquals(n, fetchSemanticsNodes().size)

    private fun actions(taps: Taps = Taps()) = CatalogActions(
        onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> },
        onSetGroupFolded = { account, kind, group, folded -> taps.calls += listOf(account, kind, group, folded) }
    )

    @Test
    fun aTapOnAHeaderAsksToFoldItsGroupOfThatAccountAndPage() {
        val taps = Taps()
        compose.setContent {
            YandexMusicTheme { CatalogPageScreen(state(BrowseGroups(2, 3)), null, false, emptySet(), 0.dp, actions(taps), downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        }
        idle()
        compose.onNode(hasText("ALL · 3")).performClick()
        compose.onNode(hasText("FAVOURITES · 2")).performClick()
        assertEquals(listOf(listOf<Any>(jellyfin, "ALBUMS", "all", true), listOf<Any>(jellyfin, "ALBUMS", "favourites", true)), taps.calls)
    }

    @Test
    fun aFoldedGroupKeepsItsHeaderAndCountAndShowsNoRowsAndTheOtherStaysOpen() {
        var folded by mutableStateOf(emptySet<String>())
        compose.setContent {
            YandexMusicTheme {
                CatalogPageScreen(
                    state(BrowseGroups(2, 3)), null, false, emptySet(), 0.dp,
                    CatalogActions(
                        onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> },
                        onSetGroupFolded = { account, kind, group, f ->
                            val key = SettingsRepository.groupFoldKey(account.value, kind, group)
                            folded = if (f) folded + key else folded - key
                        }
                    ),
                    downloadedItems = NoDownloadedItems,
                    foldedGroups = folded
                )
            }
        }
        idle()
        compose.onNode(hasText("Glasshouse")).assertExists()
        compose.onNode(hasText("ALL · 3")).performClick()
        idle()
        // «All» is folded: its rows are gone, its count and the open favourites stay
        assertEquals(0, compose.onAllNodes(hasText("Glasshouse")).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasText("Tidewater")).fetchSemanticsNodes().size)
        compose.onNode(hasText("ALL · 3")).assertExists()
        compose.onNode(hasText("Night Drive")).assertExists()
        compose.onNode(hasClickLabel(expand)).assertExists()
        // And open again
        compose.onNode(hasText("ALL · 3")).performClick()
        idle()
        compose.onNode(hasText("Glasshouse")).assertExists()
    }

    @Test
    fun theFoldIsKeptPerAccountPageKindAndGroup() {
        val mine = SettingsRepository.groupFoldKey(jellyfin.value, "ALBUMS", "all")
        compose.setContent {
            YandexMusicTheme {
                // Only this account's Albums «All» is folded: its Artists page and another account's Albums page are not
                CatalogPageScreen(state(BrowseGroups(2, 3)), null, false, emptySet(), 0.dp, actions(), downloadedItems = NoDownloadedItems, foldedGroups = setOf(mine))
            }
        }
        idle()
        assertEquals(0, compose.onAllNodes(hasText("Glasshouse")).fetchSemanticsNodes().size)
        compose.onNode(hasText("Night Drive")).assertExists()
    }

    @Test
    fun aFoldOfAnotherPageOrAccountDoesNotFoldThisOne() {
        val others = setOf(
            SettingsRepository.groupFoldKey(jellyfin.value, "ARTISTS", "all"),
            SettingsRepository.groupFoldKey(AccountId.jellyfin("srv1", "u2").value, "ALBUMS", "all"),
            SettingsRepository.groupFoldKey(jellyfin.value, "ALBUMS", "favourites").replace("favourites", "own")
        )
        compose.setContent {
            YandexMusicTheme { CatalogPageScreen(state(BrowseGroups(2, 3)), null, false, emptySet(), 0.dp, actions(), downloadedItems = NoDownloadedItems, foldedGroups = others) }
        }
        idle()
        compose.onNode(hasText("Glasshouse")).assertExists()
        compose.onNode(hasText("Night Drive")).assertExists()
    }

    @Test
    fun aPageWithoutGroupsHasNoChevronAndIgnoresAStoredFold() {
        val stale = setOf(SettingsRepository.groupFoldKey(jellyfin.value, "ALBUMS", "all"), SettingsRepository.groupFoldKey(jellyfin.value, "ALBUMS", "favourites"))
        compose.setContent {
            YandexMusicTheme { CatalogPageScreen(state(groups = null), null, false, emptySet(), 0.dp, actions(), downloadedItems = NoDownloadedItems, foldedGroups = stale) }
        }
        idle()
        assertEquals(0, compose.onAllNodes(hasClickLabel(collapse)).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasClickLabel(expand)).fetchSemanticsNodes().size)
        compose.onNode(hasText("Glasshouse")).assertExists()
        compose.onNode(hasText("Night Drive")).assertExists()
    }

    @Test
    fun theHeartOfAFavouriteRowStillRemovesTheFavouriteAlongsideTheFold() {
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalItemHearts provides hearts) {
                    Box(Modifier.fillMaxSize()) { CatalogPageScreen(state(BrowseGroups(2, 3)), null, false, emptySet(), 0.dp, actions(), downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
                }
            }
        }
        idle()
        val remove = context.getString(R.string.fav_remove)
        val nodes = compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(remove))
        // Two favourites, two hearts; none in «All»
        assertEquals(2, nodes.fetchSemanticsNodes().size)
        nodes[0].performClick()
        idle()
        assertEquals(1, hearts.removed.size)
        assertEquals(MediaRef("jellyfin@srv1", "album", "1"), hearts.removed.single().second)
        assertEquals(FavKind.ALBUM, hearts.removed.single().third)
        assertTrue(compose.onAllNodes(hasText("Night Drive")).fetchSemanticsNodes().isNotEmpty())
    }
}
