package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.R
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.player.fakes.FakeSettingsRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Folder
import org.tegro.yamp.domain.media.FolderLevel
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
import org.tegro.yamp.presentation.catalog.FolderPage
import org.tegro.yamp.presentation.catalog.completeItemKey
import org.tegro.yamp.presentation.folders.FolderActions
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5c-1 wiring (found on b443: the fold and the badge did nothing in the real app because the tests passed state in directly and
 * the parameters defaulted to a no-op). These tests go through [CatalogPageScreen]'s parameters the way `MainScreen` fills them: the
 * folded keys come from a settings flow, a tap writes back through the same `groupFoldKey(account.value, ...)` shape the view model
 * uses, and the badge appears only from `downloadedItems`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class CatalogPageWiringTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val collapse = context.getString(R.string.browse_group_collapse)
    private val expand = context.getString(R.string.browse_group_expand)
    private val downloadedLabel = context.getString(R.string.cd_skachan)
    private val jellyfin = AccountId.jellyfin("srv1", "u1")
    private val server = "jellyfin@srv1"

    private fun album(id: String, title: String) =
        BrowseItem.OfAlbum(Album(MediaRef(server, "album", id), title, listOf(ArtistBrief(null, "Band")), cover = null, year = null, trackCount = 6))

    private val items = listOf(album("1", "Night Drive"), album("2", "Paper Lanterns"), album("3", "Tidewater"), album("4", "Glasshouse"), album("5", "Low Orbit"))

    private val albumsPage = CatalogPageState(
        page = CatalogPage.Browse(BrowseKind.ALBUMS, "Albums", jellyfin),
        browse = BrowseList(items, next = null, groups = BrowseGroups(2, 3)), isLoading = false, serverName = "Home Media"
    )

    private fun hasClickLabel(label: String) =
        SemanticsMatcher("click label $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun count(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size

    private fun badges() = compose.onAllNodes(hasContentDescription(downloadedLabel)).fetchSemanticsNodes().size

    private fun actions(onSetGroupFolded: (AccountId, String, String, Boolean) -> Unit) = CatalogActions(
        onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> },
        onSetGroupFolded = onSetGroupFolded
    )

    /** MainScreen's shape: the keys are read from the settings flow, the tap writes `account.value` / kind / group back to it. */
    @Test
    fun theFoldedKeysOfTheSettingsFlowFoldThePageAndATapOnTheHeaderWritesBackToIt() {
        val settings = FakeSettingsRepository()
        runBlocking { settings.setGroupFolded(jellyfin.value, "ALBUMS", "favourites", true) }
        val written = mutableListOf<List<Any>>()
        val acts = actions { account, kind, group, folded ->
            written += listOf(account, kind, group, folded)
            runBlocking { settings.setGroupFolded(account.value, kind, group, folded) }
        }
        compose.setContent {
            val folded by settings.foldedGroups.collectAsState()
            YandexMusicTheme {
                CatalogPageScreen(albumsPage, null, false, emptySet(), 0.dp, acts, downloadedItems = NoDownloadedItems, foldedGroups = folded)
            }
        }
        idle()
        // The favourites group is folded: its header stays with the count and the expand label, its rows are gone, «All» is open
        assertEquals(0, count("Night Drive"))
        assertEquals(0, count("Paper Lanterns"))
        assertEquals(1, count("Glasshouse"))
        compose.onNode(hasText("FAVOURITES · 2")).assertExists()
        compose.onNode(hasClickLabel(expand)).assertExists()
        assertEquals(1, compose.onAllNodes(hasClickLabel(collapse)).fetchSemanticsNodes().size)

        compose.onNode(hasText("FAVOURITES · 2")).performClick()
        idle()
        // The tap named this account, the page's kind and the group, and the flow it wrote to opened the rows again
        assertEquals(listOf(listOf<Any>(jellyfin, "ALBUMS", "favourites", false)), written)
        assertEquals(emptySet<String>(), settings.foldedGroups.value)
        assertEquals(1, count("Night Drive"))
        assertEquals(2, compose.onAllNodes(hasClickLabel(collapse)).fetchSemanticsNodes().size)

        compose.onNode(hasText("ALL · 3")).performClick()
        idle()
        assertEquals(listOf(jellyfin, "ALBUMS", "all", true), written.last())
        assertEquals(setOf(SettingsRepository.groupFoldKey(jellyfin.value, "ALBUMS", "all")), settings.foldedGroups.value)
        assertEquals(0, count("Glasshouse"))
        assertEquals(1, count("Night Drive"))
    }

    @Test
    fun anAlbumShowsItsBadgeOnlyFromTheDownloadedItemsParameter() {
        val complete = mutableStateOf(emptySet<String>())
        compose.setContent {
            YandexMusicTheme {
                CatalogPageScreen(albumsPage, null, false, emptySet(), 0.dp, actions { _, _, _, _ -> }, downloadedItems = complete, foldedGroups = emptySet())
            }
        }
        idle()
        assertEquals(0, badges())
        // A download completes: the State changes, the row shows the badge; the key is account|type|ref of the origin
        complete.value = setOf(completeItemKey(jellyfin.value, Downloads.ALBUM, "$server:album:3"))
        idle()
        assertEquals(1, badges())
        // The same item downloaded by another account is another origin: no badge here
        complete.value = setOf(completeItemKey(AccountId.jellyfin("srv1", "u2").value, Downloads.ALBUM, "$server:album:3"))
        idle()
        assertEquals(0, badges())
    }

    @Test
    fun aFolderShowsItsBadgeOnlyFromTheDownloadedItemsParameter() {
        fun folder(id: String) = Folder(MediaRef(server, "folder", id), "Folder $id", null, childCount = 3, trackCount = 10)
        val level = CatalogPageState(
            page = FolderPage(null, "Folders", jellyfin).child("11", "Albums"),
            folder = FolderLevel(listOf(folder("a1"), folder("a2")), emptyList()), isLoading = false
        )
        val complete = mutableStateOf(setOf(completeItemKey(jellyfin.value, Downloads.FOLDER, "$server:folder:a2")))
        compose.setContent {
            YandexMusicTheme {
                CatalogPageScreen(
                    level, null, false, emptySet(), 0.dp, actions { _, _, _, _ -> }, downloadedItems = complete, foldedGroups = emptySet(),
                    folderActions = FolderActions(onPlay = { _, _, _ -> }, onOpen = {}, onJump = {}, onPlayTracks = { _, _, _ -> })
                )
            }
        }
        idle()
        assertEquals(1, badges())
        complete.value = emptySet()
        idle()
        assertEquals(0, badges())
    }
}
