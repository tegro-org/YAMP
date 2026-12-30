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
import androidx.compose.ui.test.onNodeWithText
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
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.BrowseItem
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.BrowseList
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** Phase 4 step 22: the Jellyfin library — Library rows, browse lists, an album page and the "not reachable" banner. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class JellyfinLibraryScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF5A3E8C), Color(0xFF2B1B4E))

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint) {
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

    private val account = AccountId.jellyfin("srv1", "u1")
    private val server = "jellyfin@srv1"
    private val lumen = ArtistBrief(MediaRef(server, "artist", "ar1"), "Lumen Lane")
    private val actions = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private fun album(id: String, title: String, artist: String, year: Int) =
        Album(MediaRef(server, "album", id), title, listOf(ArtistBrief(null, artist)), cover = null, year = year, trackCount = 6)

    private val albums = listOf(
        album("a1", "Night Drive", "Lumen Lane", 2021), album("a2", "Paper Lanterns", "The Quiet Coast", 2019),
        album("a3", "Tidewater", "Harbor Lights", 2020), album("a4", "Small Hours", "Lumen Lane", 2018),
        album("a5", "Glasshouse", "North Fields", 2022), album("a6", "Long Way Round", "The Quiet Coast", 2017)
    )

    private fun browse(kind: BrowseKind, title: String, items: List<BrowseItem>, offline: Boolean = false) = CatalogPageState(
        page = CatalogPage.Browse(kind, title, account), browse = BrowseList(items, next = null),
        isLoading = false, offline = offline, serverName = "Home Media"
    )

    @Test
    fun libraryRows() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = emptyList(), isLoading = false,
                onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(
                    AccountLibrary(
                        account, "yamp-dev", "Home Media",
                        mapOf(LibraryRow.LIKED to 87, LibraryRow.PLAYLISTS to 9, LibraryRow.ALBUMS to 486, LibraryRow.ARTISTS to 212, LibraryRow.DOWNLOADED to 64, LibraryRow.FOLDERS to 34)
                    )
                )
            )
        }
        snap("jellyfin_library_rows")
    }

    /** «Недавно добавленные» in the account section: one horizontal shelf in portrait. */
    @Test
    fun libraryRecentlyAdded() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = emptyList(), isLoading = false,
                onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(
                    AccountLibrary(
                        account, "yamp-dev", "Home Media",
                        mapOf(LibraryRow.LIKED to 87, LibraryRow.PLAYLISTS to 9, LibraryRow.ALBUMS to 486, LibraryRow.ARTISTS to 212, LibraryRow.DOWNLOADED to 64, LibraryRow.FOLDERS to 34),
                        recent = albums.take(6)
                    )
                )
            )
        }
        snap("library_recent_shelf")
    }

    /** Two accounts in landscape: each column keeps its own 2 × 3 «Недавно добавленные» block. */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun libraryRecentlyAddedLandscape() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = emptyList(), isLoading = false,
                onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(
                    AccountLibrary(account, "yamp-dev", "Home Media", mapOf(LibraryRow.LIKED to 87, LibraryRow.ALBUMS to 486), recent = albums.take(6)),
                    AccountLibrary(AccountId.jellyfin("srv2", "u2"), "second", "Second", mapOf(LibraryRow.LIKED to 5, LibraryRow.ALBUMS to 12), recent = albums.take(3))
                )
            )
        }
        snap("library_recent_columns")
    }

    @Test
    fun browseAlbums() {
        show { CatalogPageScreen(browse(BrowseKind.ALBUMS, "Albums", albums.map(BrowseItem::OfAlbum)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        snap("jellyfin_browse_albums")
    }

    /** The albums grid on a phone on its side: more columns, the same card width band (adaptive grid). */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun browseAlbumsLandscape() {
        show { CatalogPageScreen(browse(BrowseKind.ALBUMS, "Albums", albums.map(BrowseItem::OfAlbum)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        snap("jellyfin_browse_albums_land")
    }

    /** The albums grid on the head unit: columns fill the width, no empty right side. */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun browseAlbumsHeadUnit() {
        show { CatalogPageScreen(browse(BrowseKind.ALBUMS, "Albums", albums.map(BrowseItem::OfAlbum)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        snap("jellyfin_browse_albums_head")
    }

    /** S4 · the same albums in Grid: cards with centred captions. */
    @Test
    fun browseAlbumsGrid() {
        show { CatalogPageScreen(browse(BrowseKind.ALBUMS, "Albums", albums.map(BrowseItem::OfAlbum)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), viewMode = org.tegro.yamp.domain.model.ViewMode.GRID) }
        snap("jellyfin_browse_albums_grid")
    }

    /** S4 · the head unit in Grid: six cards a row. */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun browseAlbumsHeadUnitGrid() {
        show { CatalogPageScreen(browse(BrowseKind.ALBUMS, "Albums", albums.map(BrowseItem::OfAlbum)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), viewMode = org.tegro.yamp.domain.model.ViewMode.GRID) }
        snap("jellyfin_browse_albums_head_grid")
    }

    @Test
    fun browseArtistsAndGenres() {
        val artists = listOf("Harbor Lights", "Lumen Lane", "North Fields", "The Quiet Coast")
            .mapIndexed { i, name -> BrowseItem.OfArtist(Artist(MediaRef(server, "artist", "ar$i"), name, cover = null)) }
        show { CatalogPageScreen(browse(BrowseKind.ARTISTS, "Artists", artists), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        snap("jellyfin_browse_artists")
    }

    @Test
    fun browseArtistsGrid() {
        val artists = listOf("Harbor Lights", "Lumen Lane", "North Fields", "The Quiet Coast")
            .mapIndexed { i, name -> BrowseItem.OfArtist(Artist(MediaRef(server, "artist", "ar$i"), name, cover = null)) }
        show { CatalogPageScreen(browse(BrowseKind.ARTISTS, "Artists", artists), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), viewMode = org.tegro.yamp.domain.model.ViewMode.GRID) }
        snap("jellyfin_browse_artists_grid")
    }

    @Test
    fun browseGenres() {
        val genres = listOf("Ambient", "Celtic", "Electronica", "Folk", "Jazz")
            .mapIndexed { i, name -> BrowseItem.OfGenre(Genre(MediaRef(server, "genre", "g$i"), name, cover = null)) }
        show { CatalogPageScreen(browse(BrowseKind.GENRES, "Genres", genres), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        snap("jellyfin_browse_genres")
    }

    private val favTracks = listOf("Coastal Road", "Night Drive", "Sodium Lights", "Overpass", "Last Exit", "Home Before Dawn").mapIndexed { i, title ->
        Track(TrackRef.of(server, "ft$i"), title, listOf(lumen), AlbumBrief(albums[0].ref, "Night Drive"), 241_000L + i * 13_000L, null, false)
    }
    private val playlists = listOf("Road trip" to 42, "Evening at home" to 28, "Discover weekly" to 30, "Long drives" to 64)
        .mapIndexed { i, (title, n) -> Playlist(MediaRef(server, "playlist", "p$i"), title, n, cover = null, isPublic = false) }

    /** As of 5a-5 (canvas `p5-one-fav-jf`): the download button and the downloaded badge; no heart until 5b. */
    private fun favouritesState() = CatalogPageState(
        page = CatalogPage.Browse(BrowseKind.FAVOURITES, "Favourites", account), tracks = favTracks, isLoading = false, serverName = "Home Media",
        download = org.tegro.yamp.presentation.catalog.PageDownload()
    )

    private val saved = setOf("ft0", "ft1", "ft4")

    @Test
    fun browseFavourites() {
        show { CatalogPageScreen(favouritesState(), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), downloadedTrackIds = saved) }
        snap("jellyfin_favourites")
    }

    @Test
    fun browseFavouritesGrid() {
        show { CatalogPageScreen(favouritesState(), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), viewMode = org.tegro.yamp.domain.model.ViewMode.GRID, downloadedTrackIds = saved) }
        snap("jellyfin_favourites_grid")
    }

    /** S4 · the account's Favourites in landscape: the one-line header and two columns of rows. */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun browseFavouritesLandscape() {
        show { CatalogPageScreen(favouritesState(), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), downloadedTrackIds = saved) }
        snap("jellyfin_favourites_land")
    }

    @Test
    fun browsePlaylists() {
        show { CatalogPageScreen(browse(BrowseKind.PLAYLISTS, "Playlists", playlists.map(BrowseItem::OfPlaylist)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()) }
        snap("jellyfin_playlists")
    }

    @Test
    fun browsePlaylistsGrid() {
        show { CatalogPageScreen(browse(BrowseKind.PLAYLISTS, "Playlists", playlists.map(BrowseItem::OfPlaylist)), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), viewMode = org.tegro.yamp.domain.model.ViewMode.GRID) }
        snap("jellyfin_playlists_grid")
    }

    private val nightDrive = albums[0].copy(
        artists = listOf(lumen),
        tracks = listOf("Coastal Road", "Night Drive", "Sodium Lights", "Overpass", "Last Exit", "Home Before Dawn").mapIndexed { i, title ->
            Track(TrackRef.of(server, "t$i"), title, listOf(lumen), AlbumBrief(albums[0].ref, "Night Drive"), 241_000L + i * 13_000L, null, false)
        }
    )

    @Test
    fun albumPage() {
        show {
            CatalogPageScreen(
                CatalogPageState(CatalogPage.Album("a1", "Night Drive", account), album = nightDrive, isLoading = false, serverName = "Home Media"),
                null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
            )
        }
        snap("jellyfin_album_page")
    }

    @Test
    @Config(qualifiers = "ru-rRU-w411dp-h860dp-port-420dpi")
    fun russianAlbumHeaderAndCardAgreeOnTheCount() {
        val album = nightDrive.copy(trackCount = 51, tracks = emptyList())
        show {
            CatalogPageScreen(
                CatalogPageState(CatalogPage.Album("a1", album.title, account), album = album, isLoading = false),
                null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(),
                accountTags = listOf(AccountTag(account.value, "Home Media", "H", Color.White))
            )
        }
        compose.onNodeWithText("Home Media · 51 трек", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("2021 · 51 трек", useUnmergedTree = true).assertExists()
    }

    @Test
    fun albumPageWhileTheServerIsAway() {
        show {
            CatalogPageScreen(
                CatalogPageState(CatalogPage.Album("a1", "Night Drive", account), album = nightDrive, isLoading = false, offline = true, serverName = "Home Media"),
                null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
            )
        }
        snap("jellyfin_page_offline")
    }
}
