package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.model.ViewMode
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.BrowseGroups
import org.tegro.yamp.presentation.catalog.BrowseItem
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.BrowseList
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5b step 6b: the Playlists page with «Favourites · N» above «All · N» for Jellyfin and This device and above «My playlists · N» for
 * Yandex (canvas section 21, `p5-playlists-jf-list` / `-grid` / `-head`, `p5-playlists-lo-list` / `-grid`, `p5-playlists-y-list`), with the
 * «+» in the header as the section 20 boards have it. The pages without groups are the existing `playlists_page_*` goldens.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class PlaylistGroupsScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF5A3E8C), Color(0xFF2B1B4E))
    private val hearts = FakeItemHearts(FavKind.entries.toSet())

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                // Every account can favourite: the hearts are decided by the group (5b step 8), the pages without a group show none
                CompositionLocalProvider(LocalArtworkTint provides tint, LocalItemHearts provides hearts) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        content()
                    }
                }
            }
        }
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    private val jellyfin = AccountId.jellyfin("srv1", "u1")
    private val device = AccountId.local()
    private val yandex = AccountId.yandex("301")
    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> },
        playlistOps = { PlaylistOp.entries.toSet() }
    )

    private fun list(provider: String, id: String, title: String, tracks: Int) =
        BrowseItem.OfPlaylist(Playlist(MediaRef(provider, "playlist", id), title, tracks, cover = null, isPublic = false))

    /** The boards' data: the favourites first (Road trip, Evening at home), then the rest. */
    private fun jfLists(provider: String = "jellyfin@srv1") = listOf(
        list(provider, "1", "Road trip", 42), list(provider, "2", "Evening at home", 28),
        list(provider, "3", "Discover weekly", 30), list(provider, "4", "Long drives", 64),
        list(provider, "5", "Sunday morning", 18), list(provider, "6", "Focus", 50)
    )

    private fun page(account: AccountId, items: List<BrowseItem>, groups: BrowseGroups?, server: String? = null) = CatalogPageState(
        page = CatalogPage.Browse(BrowseKind.PLAYLISTS, "Playlists", account),
        browse = BrowseList(items, next = null, groups = groups),
        isLoading = false, serverName = server
    )

    private val tags = listOf(
        AccountTag(AccountId.local().value, "This device", "T", Color(0xFF3FA88A)),
        AccountTag(AccountId.yandex("301").value, "Anna", "A", Color(0xFF5B86DD))
    )

    private fun screen(state: CatalogPageState, mode: ViewMode = ViewMode.LIST) = show {
        CatalogPageScreen(state, null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), accountTags = tags.filter { it.key == state.page.account?.value }, viewMode = mode)
    }

    private val jfPage get() = page(jellyfin, jfLists(), BrowseGroups(favourites = 2, all = 4), "Home Media")

    @Test
    fun playlistsJellyfinList() {
        screen(jfPage)
        snap("playlist_groups_jf")
    }

    @Test
    fun playlistsJellyfinGrid() {
        screen(jfPage, ViewMode.GRID)
        snap("playlist_groups_jf_grid")
    }

    /** The head unit: 3 columns of rows, the headers span them (`p5-playlists-jf-head`). */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun playlistsJellyfinHeadUnit() {
        val items = jfLists() + listOf(list("jellyfin@srv1", "7", "Rainy days", 22), list("jellyfin@srv1", "8", "Workout", 35))
        screen(page(jellyfin, items, BrowseGroups(favourites = 2, all = 6), "Home Media"))
        snap("playlist_groups_jf_head")
    }

    private val deviceItems get() = listOf(list("local", "1", "Commute", 24), list("local", "2", "Weekend", 47), list("local", "3", "Quiet hours", 19))

    @Test
    fun playlistsDeviceList() {
        screen(page(device, deviceItems, BrowseGroups(favourites = 1, all = 2)))
        snap("playlist_groups_lo")
    }

    @Test
    fun playlistsDeviceGrid() {
        screen(page(device, deviceItems, BrowseGroups(favourites = 1, all = 2)), ViewMode.GRID)
        snap("playlist_groups_lo_grid")
    }

    /** Yandex: the playlists of other users the account liked, then its own under «My playlists» (`p5-playlists-y-list`). */
    @Test
    fun playlistsYandexBothGroups() {
        val items = listOf(
            list("yandex", "999:7", "Chill", 37), list("yandex", "888:3", "Indie mix", 50),
            list("yandex", "301:1", "Road trip", 42), list("yandex", "301:2", "Evening at home", 28),
            list("yandex", "301:4", "Discover weekly", 30), list("yandex", "301:5", "Long drives", 64)
        )
        screen(page(yandex, items, BrowseGroups(favourites = 2, all = 4, own = true)))
        snap("playlist_groups_yandex")
    }
}
