package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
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
import org.tegro.yamp.data.folders.PinnedFolder
import org.tegro.yamp.data.provider.local.LocalOverview
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Folder
import org.tegro.yamp.domain.media.FolderAlbum
import org.tegro.yamp.domain.media.FolderLevel
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.catalog.FolderPage
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.folders.FolderActions
import org.tegro.yamp.presentation.folders.FolderPageScreen
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.HomeJellyfinActions
import org.tegro.yamp.presentation.main.HomeJellyfinGroup
import org.tegro.yamp.presentation.main.HomeJellyfinGroupView
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaMenuContent
import org.tegro.yamp.presentation.media.MediaMenuLauncher
import org.tegro.yamp.presentation.media.MediaMenuRow
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.media.mediaMenuRows
import org.tegro.yamp.presentation.queues.QueueRowState
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 4b folders (canvas `pf-*`, `cf-*`, `pf-land`), (e) Library per account and Home's Jellyfin group (`hj-lib*`,
 * `hj-home-c-scroll`) and (f) the car Library (`ca-albums-*`, `ca-menu-*`, `ca-add-*`): phone portrait, phone
 * landscape and the 1760×720 unit with both hands.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class FoldersLibraryCarScreenshotsTest {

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

    // ── Sample data (the canvas' folders.jsx / carbrowse.jsx) ────────────────────
    private val account = AccountId.jellyfin("srv1", "u1")
    private val yandexAccount = AccountId.yandex("100")
    private val server = "jellyfin@srv1"
    private val jfTag = AccountTag(account.value, "Home Media", "H", Color(0xFF8E6BD8))
    private val annaTag = AccountTag(yandexAccount.value, "Anna", "A", Color(0xFFE0A050))
    private fun folder(id: String, name: String, tracks: Int) = Folder(MediaRef(server, "folder", id), name, null, childCount = 3, trackCount = tracks)

    private val rootFolders = listOf(
        folder("1", "Fleur - Дискография (2000-2026)", 168), folder("2", "Lindemann - Discography - 2015 - 2026", 61), folder("3", "Louna", 104),
        folder("4", "Metallica (mp3)", 151), folder("5", "Pink Floyd", 182), folder("6", "Queen", 224), folder("7", "RC - Sorted", 912),
        folder("8", "The Beatles", 211), folder("9", "Аквариум и БГ (mp3)", 402), folder("10", "Детские", 88),
        folder("11", "Мельница & Хелависа - альбомы", 97), folder("12", "Мельница & Хелависа - концерты", 71), folder("13", "Сплин", 190),
        folder("14", "Чайф", 143)
    )
    private val pins = listOf(PinnedFolder("5", "Pink Floyd"), PinnedFolder("11", "Мельница & Хелависа - альбомы"), PinnedFolder("7", "RC - Sorted"))
    private val albumsLevel = listOf(
        folder("a1", "2003 — Перевал", 12), folder("a2", "2005 — Зов крови", 14), folder("a3", "2006 — Зов крови (live)", 9),
        folder("a4", "2009 — Дикие травы", 13), folder("a5", "2012 — Ангелофрения", 12), folder("a6", "2015 — Алхимия", 14)
    )
    private fun track(id: String, title: String, artist: String) =
        Track(TrackRef.of(server, id), title, listOf(ArtistBrief(null, artist)), null, 250_000L, null, explicit = false)

    private val folderActions = FolderActions(onPlay = { _, _, _, _ -> }, onOpen = {}, onJump = {}, onPlayTracks = { _, _, _ -> })
    private val actions = testCatalogActions(onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> })

    private fun rootState() = CatalogPageState(page = FolderPage(null, "Folders", account), folder = FolderLevel(rootFolders, emptyList()), isLoading = false)

    private val melnitsa = FolderPage(null, "Folders", account).child("11", "Мельница & Хелависа - альбомы")
    private val levelState = CatalogPageState(
        page = melnitsa,
        folder = FolderLevel(albumsLevel, listOf(track("t1", "Белая кобыла (демо)", "Мельница"), track("t2", "Ночная кобыла (акустика)", "Мельница"))),
        isLoading = false
    )

    private val albumTracks = listOf(track("w1", "Shine On You Crazy Diamond", "Pink Floyd"), track("w2", "Wish You Were Here", "Pink Floyd"))
    private val albumFolder = FolderPage(null, "Folders", account).child("a7", "Pink Floyd - Wish You Were Here (1975) [FLAC]")
    private val albumLevel = CatalogPageState(
        page = albumFolder,
        folder = FolderLevel(
            folders = listOf(folder("a8", "Extras", 3)),
            tracks = albumTracks,
            album = FolderAlbum("Wish You Were Here (2011 Remastered Deluxe Edition)", 1975)
        ),
        isLoading = false
    )
    private val albumSameNameLevel = CatalogPageState(
        page = albumFolder.copy(title = "Wish You Were Here"),
        folder = FolderLevel(emptyList(), albumTracks, album = FolderAlbum("Wish You Were Here", 1975)),
        isLoading = false
    )

    // ── Phone: folders ───────────────────────────────────────────────────────────
    @Test
    fun foldersRoot() {
        show { FolderPageScreen(rootState(), pins, jfTag, 160.dp, actions, folderActions) }
        snap("folders_root")
    }

    @Test
    fun foldersLevel() {
        show { FolderPageScreen(levelState, listOf(PinnedFolder("a4", "2009 — Дикие травы")), jfTag, 160.dp, actions, folderActions) }
        snap("folders_level")
    }

    /** A folder of one album: the album's name under the folder's, the year in the counts line. */
    @Test
    fun foldersLevelOneAlbum() {
        show { FolderPageScreen(albumLevel, emptyList(), jfTag, 160.dp, actions, folderActions) }
        snap("folders_level_album")
    }

    /** The folder is named after the album: no duplicate line, the year still shows. */
    @Test
    fun foldersLevelOneAlbumNamedAfterIt() {
        show { FolderPageScreen(albumSameNameLevel, emptyList(), jfTag, 160.dp, actions, folderActions) }
        snap("folders_level_album_same_name")
    }

    /** S4 · the root in Grid: folder cards with the monogram plates. */
    @Test
    fun foldersRootGrid() {
        show { FolderPageScreen(rootState(), pins, jfTag, 160.dp, actions, folderActions, viewMode = org.tegro.yamp.domain.model.ViewMode.GRID) }
        snap("folders_root_grid")
    }

    /** S4 · a level in Grid: the head, then the subfolders as cards. */
    @Test
    fun foldersLevelGrid() {
        show { FolderPageScreen(levelState, listOf(PinnedFolder("a4", "2009 — Дикие травы")), jfTag, 160.dp, actions, folderActions, viewMode = org.tegro.yamp.domain.model.ViewMode.GRID) }
        snap("folders_level_grid")
    }

    @Test
    fun folderMenu() {
        val target = MediaTarget(MediaRef(server, "folder", "12"), "Мельница & Хелависа - концерты", "Folder · 71 tracks", null, isArtist = false, account = account)
        show { Column(Modifier.statusBarsPadding().padding(top = 300.dp)) { MediaMenuContent(org.tegro.yamp.presentation.hifi.rememberMenuSheetLayout(), target, mediaMenuRows(target, fitsActiveQueue = true), null) {} } }
        snap("folders_menu")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun foldersRootLandscape() {
        show { FolderPageScreen(rootState(), pins, jfTag, 80.dp, actions, folderActions, landscape = true) }
        snap("folders_root_land")
    }

    /** Inside a folder, landscape (canvas `pf-land-level`, 2026-11-22): the top row carries the folder menu's ⋮. */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun foldersLevelLandscape() {
        show {
            CompositionLocalProvider(LocalMediaMenu provides MediaMenuLauncher { }) {
                FolderPageScreen(
                    levelState, listOf(PinnedFolder("a4", "2009 — Дикие травы")), jfTag, 80.dp, actions, folderActions,
                    landscape = true
                )
            }
        }
        snap("folders_level_land")
    }

    // ── Phone: Library per account, Home's group ─────────────────────────────────
    private val jfSection = AccountLibrary(
        account, "Home Media", "Jellyfin",
        mapOf(LibraryRow.LIKED to 87, LibraryRow.PLAYLISTS to 9, LibraryRow.ALBUMS to 486, LibraryRow.ARTISTS to 212, LibraryRow.DOWNLOADED to 64, LibraryRow.FOLDERS to 34)
    )
    private val ySection = AccountLibrary(yandexAccount, "Anna", "Yandex", mapOf(LibraryRow.LIKED to 312, LibraryRow.PLAYLISTS to 6, LibraryRow.ALBUMS to 140, LibraryRow.ARTISTS to 58, LibraryRow.DOWNLOADED to 24))
    /** A second Yandex account, out of context: its rows carry its own counts (likes, playlists, downloads too). */
    private val y2Tag = AccountTag(AccountId.yandex("200").value, "Boris", "B", Color(0xFF3FA88A))
    private val y2Section = AccountLibrary(
        AccountId.yandex("200"), "Boris", "Yandex",
        mapOf(LibraryRow.LIKED to 412, LibraryRow.PLAYLISTS to 7, LibraryRow.ALBUMS to 33, LibraryRow.ARTISTS to 21, LibraryRow.DOWNLOADED to 18)
    )

    @Composable
    private fun Library(sections: List<AccountLibrary>) = LibraryScreen(
        settingsWindow = SettingsWindow(), accounts = accountsUi(),
        tracks = emptyList(), isLoading = false,
        onTrackClick = {}, onPlayAccount = { _, _ -> },
        onDownloadAllClick = {}, onCancelDownload = {}, sections = sections, accountTags = listOf(annaTag, y2Tag, jfTag),
        historyCount = 12
    )

    @Test
    fun libraryBothAccounts() {
        show { Library(listOf(ySection, jfSection)) }
        snap("library_accounts_both")
    }

    @Test
    fun libraryEveryAccount() {
        // Two Yandex accounts and a Jellyfin one: a section each, the second Yandex account's with its own counts
        show { Library(listOf(ySection, y2Section, jfSection)) }
        snap("library_accounts_every")
    }

    @Test
    fun libraryYandexOnly() {
        show { Library(listOf(ySection)) }
        snap("library_accounts_yandex")
    }

    @Test
    fun libraryJellyfinOnly() {
        show { Library(listOf(jfSection)) }
        snap("library_accounts_jellyfin")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun libraryLandscape() {
        show { Library(listOf(ySection, jfSection)) }
        snap("library_accounts_land")
    }

    /** A larger system font: the landscape Play pill must grow with it, not clip «Слушать» (screenshot 2026-11-28). */
    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun libraryLandscapeWithALargerFont() {
        show {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.4f)) {
                Library(listOf(ySection, jfSection))
            }
        }
        snap("library_accounts_land_font140")
    }

    /** D90: three accounts in a custom order (Anna · Home Media · Boris), the Y / J badge in every section header. */
    @Test
    fun libraryInACustomOrder() {
        show { Library(listOf(ySection, jfSection, y2Section)) }
        snap("library_accounts_order")
    }

    /** The head unit's Music: a column per account in the custom order; Shuffle keeps its label (≥ 960 dp). */
    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun headLibraryInACustomOrder() {
        show { Library(listOf(ySection, jfSection, y2Section)) }
        snap("head_library_accounts_order")
    }

    /** A foldable cover screen on its side (2316×904 px): Shuffle is icon-only, the names get the room. */
    @Test
    @Config(qualifiers = "w882dp-h344dp-land-420dpi")
    fun libraryOnAFoldableCoverInLandscape() {
        show { Library(listOf(ySection, jfSection, y2Section)) }
        snap("library_accounts_foldable_cover")
    }

    // ── §3.6 (D116): each section header has its own round Play and Shuffle; Boris has nothing liked, so his pair is dimmed ──
    private val borisNothing = y2Section.copy(counts = y2Section.counts + (LibraryRow.LIKED to 0))

    @Test
    fun librarySectionButtonsInPortrait() {
        show { Library(listOf(ySection, borisNothing)) }
        snap("library_sections_two")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun librarySectionButtonsInTwoColumns() {
        show { Library(listOf(ySection, jfSection)) }
        snap("library_sections_land_two")
    }

    /** A phone on its side: three columns of about 240 dp, 44 dp buttons, the name cut first. */
    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun librarySectionButtonsInThreeColumns() {
        show { Library(listOf(ySection, borisNothing, jfSection)) }
        snap("library_sections_land_three")
    }

    /** The head unit at 100 % interface scale (1920×720 dp): 56 dp buttons. */
    @Test
    @Config(qualifiers = "w1920dp-h720dp-land-mdpi")
    fun librarySectionButtonsOnTheHeadUnitAt100() {
        show { Library(listOf(ySection, borisNothing, jfSection)) }
        snap("head_library_sections_100")
    }

    /** The head unit at 150 % (1173×480 dp). */
    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun librarySectionButtonsOnTheHeadUnitAt150() {
        show { Library(listOf(ySection, borisNothing, jfSection)) }
        snap("head_library_sections_150")
    }

    // ── Narrow columns: six accounts on the head unit, four on a phone on its side; every name keeps its room ──
    private val sixAccounts = listOf(
        ySection.copy(name = "Alexandra"), y2Section.copy(name = "Boris"), jfSection,
        AccountLibrary(AccountId.yandex("300"), "Family Plus", "Yandex", mapOf(LibraryRow.LIKED to 54, LibraryRow.PLAYLISTS to 2, LibraryRow.ALBUMS to 17, LibraryRow.ARTISTS to 9)),
        AccountLibrary(AccountId.local(), "This device", "This device", mapOf(LibraryRow.ALBUMS to 18, LibraryRow.ARTISTS to 8, LibraryRow.FOLDERS to 2), local = LocalOverview(tracks = 120)),
        AccountLibrary(AccountId.jellyfin("srv2", "u2"), "Studio Server", "Jellyfin", mapOf(LibraryRow.LIKED to 2, LibraryRow.PLAYLISTS to 1, LibraryRow.ALBUMS to 938, LibraryRow.ARTISTS to 1190, LibraryRow.FOLDERS to 4))
    )
    private val sixTags = listOf(
        annaTag.copy(name = "Alexandra", initial = "A"), y2Tag, jfTag,
        AccountTag(AccountId.yandex("300").value, "Family Plus", "F", Color(0xFFD9627F)),
        AccountTag(AccountId.local().value, "This device", "D", Color(0xFF8A8A8A)),
        AccountTag(AccountId.jellyfin("srv2", "u2").value, "Studio Server", "S", Color(0xFF4F8EE0))
    )

    @Composable
    private fun LibraryOf(sections: List<AccountLibrary>) = LibraryScreen(
        settingsWindow = SettingsWindow(), accounts = accountsUi(),
        tracks = emptyList(), isLoading = false,
        onTrackClick = {}, onPlayAccount = { _, _ -> },
        onDownloadAllClick = {}, onCancelDownload = {}, sections = sections, accountTags = sixTags,
        historyCount = 12
    )

    /** The head unit at 150 % (1173×480 dp): six columns of about 165 dp — 40 dp buttons, no badge, no mark, the names whole. */
    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun librarySixAccountsOnTheHeadUnitAt150() {
        show { LibraryOf(sixAccounts) }
        snap("head_library_six_150")
    }

    /** The head unit at 100 % (1920×720 dp): six columns of about 290 dp — 56 dp buttons, badges and marks. */
    @Test
    @Config(qualifiers = "w1920dp-h720dp-land-mdpi")
    fun librarySixAccountsOnTheHeadUnitAt100() {
        show { LibraryOf(sixAccounts) }
        snap("head_library_six_100")
    }

    /** A phone on its side (800 dp): four columns of about 170 dp. */
    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun librarySectionButtonsInFourColumns() {
        show { LibraryOf(sixAccounts.take(4)) }
        snap("library_sections_land_four")
    }

    @Test
    fun homeJellyfinGroup() {
        val album = { id: String, t: String, a: String -> Album(MediaRef(server, "album", id), t, listOf(ArtistBrief(null, a)), null, 2021, 10) }
        val group = HomeJellyfinGroup(
            account, "Home Media", pins = pins + PinnedFolder("10", "Детские"),
            recent = listOf(album("r1", "Night Drive", "Lumen Lane"), album("r2", "Field Notes", "Field Notes"), album("r3", "Copper Sky", "Hollow Pines")),
            favourites = listOf(track("f1", "Paper Lanterns", "The Quiet Coast"), track("f2", "Night Drive", "Lumen Lane"), track("f3", "Copper Sky", "Hollow Pines")),
            favouriteCount = 87
        )
        show {
            Column(Modifier.statusBarsPadding().padding(top = 70.dp).verticalScroll(rememberScrollState())) {
                HomeJellyfinGroupView(group, jfTag, header = true, HomeJellyfinActions({}, { _, _, _, _ -> }, { _, _, _ -> }, { _, _ -> }))
            }
        }
        snap("home_jellyfin_group")
    }

    /** The phone menu's rows keep their order with the new ones: nothing else moved. */
    @Test
    fun menuRowOrderIsStable() {
        val album = MediaTarget(
            MediaRef("yandex", "album", "1"), "A", "Album", null, isArtist = false, account = org.tegro.yamp.domain.account.AccountId.yandex("1001")
        )
        org.junit.Assert.assertEquals(MediaMenuRow.PLAY_NOW, mediaMenuRows(album, true).first())
    }

    // ── Sign in again (D126, canvas section 28) ──
    private fun signInAgain(locked: AccountId) =
        org.tegro.yamp.presentation.account.SignInAgainUi(setOf(locked.value), onSignIn = {}, onRemove = {})

    @Composable
    private fun LockedLibrary(sections: List<AccountLibrary>) = CompositionLocalProvider(
        org.tegro.yamp.presentation.account.LocalSignInAgain provides signInAgain(yandexAccount)
    ) { Library(sections) }

    @Test
    fun libraryWithALockedAccount() {
        show { LockedLibrary(listOf(ySection, jfSection)) }
        snap("library_sign_in_again")
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun libraryWithALockedAccountOnTheHeadUnitAt150() {
        show { LockedLibrary(listOf(ySection, y2Section, jfSection)) }
        snap("head_library_sign_in_again_150")
    }

    @Test
    fun theRefusalMessage() {
        show { org.tegro.yamp.presentation.account.SignInAgainDialog("Anna", onSignIn = {}, onDismiss = {}) }
        snap("sign_in_again_message")
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun theRefusalMessageOnTheHeadUnitAt150() {
        show { org.tegro.yamp.presentation.account.SignInAgainDialog("Anna", onSignIn = {}, onDismiss = {}) }
        snap("head_sign_in_again_message_150")
    }
}
