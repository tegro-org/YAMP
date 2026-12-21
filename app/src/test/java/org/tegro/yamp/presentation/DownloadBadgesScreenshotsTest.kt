package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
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
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.DownloadStatus
import org.tegro.yamp.data.download.WaitReason
import org.tegro.yamp.data.folders.PinnedFolder
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Folder
import org.tegro.yamp.domain.media.FolderLevel
import org.tegro.yamp.domain.model.ViewMode
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.repository.SettingsRepository
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.catalog.BrowseGroups
import org.tegro.yamp.presentation.catalog.BrowseItem
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.BrowseList
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.catalog.FolderPage
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.catalog.completeItemKey
import org.tegro.yamp.presentation.folders.FolderActions
import org.tegro.yamp.presentation.folders.FolderPageScreen
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.presentation.main.components.DockBottomGap
import org.tegro.yamp.presentation.main.components.FloatingGlassBottomBar
import org.tegro.yamp.presentation.main.components.FloatingGlassDock
import org.tegro.yamp.presentation.media.LocalDownloadedItems
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5c step 1 (canvas section 24, boards `p5c-banner` and `p5c-badges`): the complete-download badge on the Albums, Artists and folder
 * rows and cards beside the 5b heart, the favourites groups folded, the download banner on the Library root in each state (the wheel on
 * either side on a side) and the Music tab with and without the dot.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class DownloadBadgesScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF5A3E8C), Color(0xFF2B1B4E))
    private val hearts = FakeItemHearts(FavKind.entries.toSet())

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun show(downloaded: Set<String> = emptySet(), content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        val items = mutableStateOf(downloaded)
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(
                    LocalArtworkTint provides tint, LocalItemHearts provides hearts,
                    LocalDownloadedItems provides items
                ) {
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

    // ── Albums / Artists with the badge and the fold (`p5c-badges`) ───────────────
    private val jellyfin = AccountId.jellyfin("srv1", "u1")
    private val server = "jellyfin@srv1"
    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private fun album(id: String, title: String, artist: String) =
        BrowseItem.OfAlbum(Album(MediaRef(server, "album", id), title, listOf(ArtistBrief(null, artist)), cover = null, year = null, trackCount = 6))

    private fun artist(id: String, name: String) = BrowseItem.OfArtist(Artist(MediaRef(server, "artist", id), name, cover = null))

    /** The board's rows: three favourites (Night Drive and Tidewater downloaded), then «All» with Glasshouse downloaded and Small Hours partial. */
    private val albums = listOf(
        album("1", "Night Drive", "Lumen Lane"), album("2", "Paper Lanterns", "The Quiet Coast"), album("3", "Tidewater", "Harbor Lights"),
        album("4", "Small Hours", "North Fields"), album("5", "Glasshouse", "Static Bloom"), album("6", "Low Orbit", "Static Bloom"),
        album("7", "Field Notes", "Field Notes"), album("8", "Copper Sky", "Hollow Pines")
    )
    private val artists = listOf("Lumen Lane", "The Quiet Coast", "Harbor Lights", "North Fields", "Static Bloom", "Hollow Pines")
        .mapIndexed { i, name -> artist("ar$i", name) }

    private val completeAlbums = setOf("1", "3", "5").map { completeItemKey(jellyfin.value, Downloads.ALBUM, "$server:album:$it") }.toSet()
    private val completeArtists = setOf("ar0", "ar4").map { completeItemKey(jellyfin.value, Downloads.ARTIST, "$server:artist:$it") }.toSet()

    private fun page(kind: BrowseKind, items: List<BrowseItem>, favourites: Int) = CatalogPageState(
        page = CatalogPage.Browse(kind, if (kind == BrowseKind.ALBUMS) "Albums" else "Artists", jellyfin),
        browse = BrowseList(items, next = null, groups = BrowseGroups(favourites, items.size - favourites)),
        isLoading = false, serverName = "Home Media"
    )

    private fun fold(kind: BrowseKind, vararg groups: String) = groups.map { SettingsRepository.groupFoldKey(jellyfin.value, kind.name, it) }.toSet()

    private fun browse(state: CatalogPageState, downloaded: Set<String>, mode: ViewMode = ViewMode.LIST, folded: Set<String> = emptySet()) {
        // The badge set goes in through the page's own parameter, as MainScreen passes it
        val items = mutableStateOf(downloaded)
        show(downloaded) { CatalogPageScreen(state, null, false, emptySet(), 0.dp, actions, downloadedItems = items, foldedGroups = folded, viewMode = mode) }
    }

    @Test
    fun albumsListBadgeAndHeart() {
        browse(page(BrowseKind.ALBUMS, albums, 3), completeAlbums)
        snap("dlbadge_albums_jf")
    }

    @Test
    fun albumsGridBadgeAndHeart() {
        browse(page(BrowseKind.ALBUMS, albums, 2), completeAlbums, ViewMode.GRID)
        snap("dlbadge_albums_jf_grid")
    }

    /** `p5c-badges`: «All · N» folded, its count stays in the header. */
    @Test
    fun albumsListAllFolded() {
        browse(page(BrowseKind.ALBUMS, albums, 3), completeAlbums, folded = fold(BrowseKind.ALBUMS, "all"))
        snap("dlbadge_albums_jf_all_folded")
    }

    @Test
    fun albumsGridAllFolded() {
        browse(page(BrowseKind.ALBUMS, albums, 2), completeAlbums, ViewMode.GRID, fold(BrowseKind.ALBUMS, "all"))
        snap("dlbadge_albums_jf_grid_all_folded")
    }

    @Test
    fun albumsListFavouritesFolded() {
        browse(page(BrowseKind.ALBUMS, albums, 3), completeAlbums, folded = fold(BrowseKind.ALBUMS, "favourites"))
        snap("dlbadge_albums_jf_favourites_folded")
    }

    /** Round artist covers: the badge moves in with the heart so both sit on the circle. */
    @Test
    fun artistsGridBadgeAndHeart() {
        browse(page(BrowseKind.ARTISTS, artists, 2), completeArtists, ViewMode.GRID)
        snap("dlbadge_artists_jf_grid")
    }

    @Test
    fun artistsListBadgeAndHeart() {
        browse(page(BrowseKind.ARTISTS, artists, 2), completeArtists)
        snap("dlbadge_artists_jf")
    }

    /** The head unit: three columns, a header spans them, the badge and the heart per row. */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun albumsListHeadUnit() {
        browse(page(BrowseKind.ALBUMS, albums, 3), completeAlbums)
        snap("dlbadge_albums_jf_head")
    }

    // ── Folders ──────────────────────────────────────────────────────────────────
    private val account = jellyfin
    private val jfTag = AccountTag(account.value, "Home Media", "H", Color(0xFF8E6BD8))
    private val folderActions = FolderActions(onPlay = { _, _, _ -> }, onOpen = {}, onJump = {}, onPlayTracks = { _, _, _ -> })
    private fun folder(id: String, name: String, tracks: Int) = Folder(MediaRef(server, "folder", id), name, null, childCount = 3, trackCount = tracks)

    private val albumsLevel = listOf(
        folder("a1", "2003 — Перевал", 12), folder("a2", "2005 — Зов крови", 14), folder("a3", "2006 — Зов крови (live)", 9),
        folder("a4", "2009 — Дикие травы", 13), folder("a5", "2012 — Ангелофрения", 12), folder("a6", "2015 — Алхимия", 14)
    )
    private val level = CatalogPageState(
        page = FolderPage(null, "Folders", account).child("11", "Мельница & Хелависа - альбомы"),
        folder = FolderLevel(albumsLevel, emptyList()), isLoading = false
    )

    /** One folder downloaded whole, one that is only partly on the device (no mark), a pinned one downloaded. */
    private val completeFolders = setOf("a2", "a4").map { completeItemKey(account.value, Downloads.FOLDER, "$server:folder:$it") }.toSet()

    @Test
    fun folderLevelBadge() {
        show(completeFolders) { FolderPageScreen(level, listOf(PinnedFolder("a4", "2009 — Дикие травы")), jfTag, 160.dp, actions, folderActions) }
        snap("dlbadge_folders_level")
    }

    @Test
    fun folderLevelGridBadge() {
        show(completeFolders) { FolderPageScreen(level, emptyList(), jfTag, 160.dp, actions, folderActions, viewMode = ViewMode.GRID) }
        snap("dlbadge_folders_level_grid")
    }

    // ── The Library root with the banner (`p5c-banner`) and the Music tab's dot ───
    private val yandex = AccountId.yandex("100")
    private val annaTag = AccountTag(yandex.value, "Anna", "A", Color(0xFFE0A050))
    private val jfSection = AccountLibrary(
        jellyfin, "Home Media", "Jellyfin",
        mapOf(LibraryRow.LIKED to 87, LibraryRow.PLAYLISTS to 9, LibraryRow.ALBUMS to 486, LibraryRow.ARTISTS to 212, LibraryRow.DOWNLOADED to 64, LibraryRow.FOLDERS to 34)
    )
    private val ySection = AccountLibrary(yandex, "Anna", "Yandex", mapOf(LibraryRow.ALBUMS to 140, LibraryRow.ARTISTS to 58), inContext = true)

    @Composable
    private fun Library(status: DownloadStatus, controlsOnLeft: Boolean = false, tabs: Boolean = true) {
        Box(Modifier.fillMaxSize()) {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = emptyList(), controlsOnLeft = controlsOnLeft, isLoading = false, downloadStatus = status,
                downloadedTrackIds = emptySet(), onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {},
                onDownloadAllClick = {}, onCancelDownload = {}, sections = listOf(ySection, jfSection), accountTags = listOf(annaTag, jfTag),
                yandex = true, historyCount = 12
            )
            if (tabs) {
                Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).fillMaxWidth()) {
                    FloatingGlassBottomBar(currentRoute = "library", onNavigate = {}, downloadDot = status is DownloadStatus.Downloading || status is DownloadStatus.Waiting)
                }
            }
        }
    }

    private val downloading = DownloadStatus.Downloading(12, 40, "Night Drive")

    @Test
    fun bannerDownloading() {
        show { Library(downloading) }
        snap("dlbanner_downloading")
    }

    @Test
    fun bannerWaitingForTheNetwork() {
        show { Library(DownloadStatus.Waiting(WaitReason.NETWORK)) }
        snap("dlbanner_waiting_network")
    }

    @Test
    fun bannerWaitingForPlayback() {
        show { Library(DownloadStatus.Waiting(WaitReason.PLAYBACK)) }
        snap("dlbanner_waiting_playback")
    }

    @Test
    fun bannerFailed() {
        show { Library(DownloadStatus.Failed(3)) }
        snap("dlbanner_failed")
    }

    @Test
    fun bannerIdleIsNotThere() {
        show { Library(DownloadStatus.Idle) }
        snap("dlbanner_idle")
    }

    /** Between files the title is not known yet: «Downloading 12 of 40». */
    @Test
    fun bannerDownloadingWithoutATitle() {
        show { Library(DownloadStatus.Downloading(12, 40, "")) }
        snap("dlbanner_downloading_no_title")
    }

    /** A long title is cut, Cancel stays. */
    @Test
    fun bannerDownloadingALongTitle() {
        show { Library(DownloadStatus.Downloading(12, 40, "Fleur - Дискография (2000-2026) - Очень длинное название трека")) }
        snap("dlbanner_downloading_long")
    }

    /** The head unit with the wheel on the left: the bar on the driver's (left) half, Cancel at the far right edge. */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun bannerHeadUnitWheelLeft() {
        show { Library(downloading, controlsOnLeft = true, tabs = false) }
        snap("dlbanner_head_wheel_left")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun bannerHeadUnitWheelRight() {
        show { Library(downloading, controlsOnLeft = false, tabs = false) }
        snap("dlbanner_head_wheel_right")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun bannerHeadUnitWaitingWheelLeft() {
        show { Library(DownloadStatus.Waiting(WaitReason.NETWORK), controlsOnLeft = true, tabs = false) }
        snap("dlbanner_head_waiting_wheel_left")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun bannerHeadUnitFailedWheelRight() {
        show { Library(DownloadStatus.Failed(3), controlsOnLeft = false, tabs = false) }
        snap("dlbanner_head_failed_wheel_right")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun bannerPhoneLandscapeWheelLeft() {
        show { Library(downloading, controlsOnLeft = true, tabs = false) }
        snap("dlbanner_land_wheel_left")
    }

    // The Music tab with and without the dot, in the bar and in the landscape dock
    @Test
    fun tabBarWithTheDot() {
        show { Box(Modifier.fillMaxSize().padding(16.dp), Alignment.BottomCenter) { FloatingGlassBottomBar("library", {}, downloadDot = true) } }
        snap("dltab_bar_dot")
    }

    @Test
    fun tabBarWithoutTheDot() {
        show { Box(Modifier.fillMaxSize().padding(16.dp), Alignment.BottomCenter) { FloatingGlassBottomBar("library", {}) } }
        snap("dltab_bar_nodot")
    }

    /** The dot belongs to the Music tab whichever tab is open. */
    @Test
    fun tabBarWithTheDotOnAnotherTab() {
        show { Box(Modifier.fillMaxSize().padding(16.dp), Alignment.BottomCenter) { FloatingGlassBottomBar("home", {}, downloadDot = true) } }
        snap("dltab_bar_dot_home")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun dockWithTheDot() {
        show {
            Box(Modifier.fillMaxSize()) {
                FloatingGlassDock(
                    "library", {}, Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = DockBottomGap),
                    downloadDot = true, player = {}
                )
            }
        }
        snap("dltab_dock_dot")
    }
}
