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
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.model.ViewMode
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
 * Phase 5b step 6a: the Albums and Artists pages of Jellyfin and This device with «Favourites · N» above «All · N» (canvas section 21,
 * `p5-albums-*`, `p5-artists-*`), the page of an account without favourites (no headers) and the Yandex pages (liked only, no header).
 * The pages without groups are the plain lists of `jellyfin_browse_*`: these goldens pin that the headers are the only difference.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class BrowseGroupsScreenshotsTest {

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
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private fun album(provider: String, id: String, title: String, artist: String) =
        BrowseItem.OfAlbum(Album(MediaRef(provider, "album", id), title, listOf(ArtistBrief(null, artist)), cover = null, year = null, trackCount = 6))

    private fun artist(provider: String, id: String, name: String) = BrowseItem.OfArtist(Artist(MediaRef(provider, "artist", id), name, cover = null))

    /** The board's data: the favourites first (Night Drive, Paper Lanterns), then the rest. */
    private fun albums(provider: String) = listOf(
        album(provider, "1", "Night Drive", "Lumen Lane"), album(provider, "2", "Paper Lanterns", "The Quiet Coast"),
        album(provider, "3", "Tidewater", "Harbor Lights"), album(provider, "4", "Small Hours", "North Fields"),
        album(provider, "5", "Glasshouse", "Static Bloom"), album(provider, "6", "Low Orbit", "Static Bloom"),
        album(provider, "7", "Field Notes", "Field Notes"), album(provider, "8", "Copper Sky", "Hollow Pines")
    )

    private fun artists(provider: String) = listOf("Lumen Lane", "The Quiet Coast", "Harbor Lights", "North Fields", "Static Bloom", "Hollow Pines", "Field Notes")
        .mapIndexed { i, name -> artist(provider, "ar$i", name) }

    private fun page(
        kind: BrowseKind, account: AccountId, items: List<BrowseItem>, favourites: Int, server: String? = null
    ) = CatalogPageState(
        page = CatalogPage.Browse(kind, if (kind == BrowseKind.ALBUMS) "Albums" else "Artists", account),
        browse = BrowseList(items, next = null, groups = if (favourites > 0) BrowseGroups(favourites, items.size - favourites) else null),
        isLoading = false, serverName = server
    )

    private val tags = listOf(
        AccountTag(AccountId.local().value, "This device", "T", Color(0xFF3FA88A)),
        AccountTag(AccountId.yandex("301").value, "Anna", "A", Color(0xFF5B86DD))
    )

    /** One signed-in account, named in the header ("This device", "Anna"); a Jellyfin page names its server itself. */
    private fun screen(state: CatalogPageState, mode: ViewMode = ViewMode.LIST) = show {
        CatalogPageScreen(state, null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), accountTags = tags.filter { it.key == state.page.account?.value }, viewMode = mode)
    }

    private val jfAlbums get() = albums("jellyfin@srv1")
    private val deviceAlbums get() = albums("local")

    @Test
    fun albumsJellyfinList() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums, 2, "Home Media"))
        snap("browse_groups_albums_jf")
    }

    @Test
    fun albumsJellyfinGrid() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums, 2, "Home Media"), ViewMode.GRID)
        snap("browse_groups_albums_jf_grid")
    }

    @Test
    fun artistsJellyfinList() {
        screen(page(BrowseKind.ARTISTS, jellyfin, artists("jellyfin@srv1"), 2, "Home Media"))
        snap("browse_groups_artists_jf")
    }

    @Test
    fun artistsJellyfinGrid() {
        screen(page(BrowseKind.ARTISTS, jellyfin, artists("jellyfin@srv1"), 2, "Home Media"), ViewMode.GRID)
        snap("browse_groups_artists_jf_grid")
    }

    @Test
    fun albumsDeviceList() {
        screen(page(BrowseKind.ALBUMS, device, deviceAlbums, 2))
        snap("browse_groups_albums_lo")
    }

    @Test
    fun albumsDeviceGrid() {
        screen(page(BrowseKind.ALBUMS, device, deviceAlbums, 2), ViewMode.GRID)
        snap("browse_groups_albums_lo_grid")
    }

    /** Phone landscape: 2 columns, the headers span them. */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun albumsJellyfinLandscape() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums, 3, "Home Media"))
        snap("browse_groups_albums_jf_land")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun albumsJellyfinLandscapeGrid() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums, 3, "Home Media"), ViewMode.GRID)
        snap("browse_groups_albums_jf_land_grid")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun artistsDeviceLandscape() {
        screen(page(BrowseKind.ARTISTS, device, artists("local"), 3))
        snap("browse_groups_artists_lo_land")
    }

    /** The head unit: 3 columns in List, 6 cards in Grid. */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun albumsJellyfinHeadUnit() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums + jfAlbums.map { (it as BrowseItem.OfAlbum).let { a -> album("jellyfin@srv1", a.album.ref.id + "b", a.album.title + " II", "Band") } }, 3, "Home Media"))
        snap("browse_groups_albums_jf_head")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun albumsJellyfinHeadUnitGrid() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums, 3, "Home Media"), ViewMode.GRID)
        snap("browse_groups_albums_jf_head_grid")
    }

    /** An account with no favourites yet: no group headers, the page as it was. */
    @Test
    fun albumsJellyfinWithoutFavourites() {
        screen(page(BrowseKind.ALBUMS, jellyfin, jfAlbums, 0, "Home Media"))
        snap("browse_groups_albums_jf_nofav")
    }

    /** Yandex: the liked albums and artists only, no header (a cloud library has no "all albums"). */
    @Test
    fun albumsYandex() {
        screen(page(BrowseKind.ALBUMS, yandex, albums("yandex"), 0))
        snap("browse_groups_albums_yandex")
    }

    @Test
    fun artistsYandex() {
        screen(page(BrowseKind.ARTISTS, yandex, artists("yandex"), 0))
        snap("browse_groups_artists_yandex")
    }
}
