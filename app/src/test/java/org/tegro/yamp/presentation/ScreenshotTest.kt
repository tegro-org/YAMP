package org.tegro.yamp.presentation

import org.tegro.yamp.R
import org.tegro.yamp.presentation.common.supportsDislikes
import org.tegro.yamp.data.provider.yandex.toArtist
import org.tegro.yamp.data.provider.yandex.toAlbum
import org.tegro.yamp.presentation.catalog.toArtistPage
import org.tegro.yamp.data.provider.yandex.toArtistParts
import org.tegro.yamp.data.provider.yandex.toPlaylist
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.presentation.main.components.DockScrim
import androidx.compose.ui.Alignment
import org.tegro.yamp.presentation.main.components.FloatingGlassDock
import org.tegro.yamp.presentation.main.components.DockClearance
import org.tegro.yamp.presentation.main.components.DockBottomGap
import org.tegro.yamp.presentation.hifi.LocalLinkState
import org.tegro.yamp.data.player.LinkState
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.geometry.Offset
import android.app.Application
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import org.tegro.yamp.presentation.main.components.DownloadDetails
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.tegro.yamp.data.dto.AlbumDto
import org.tegro.yamp.data.dto.ArtistBriefDto
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.model.RadioCategory
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.main.SearchScreen
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.presentation.main.OpenedPlaylist
import org.tegro.yamp.presentation.main.PlaylistScreen
import org.tegro.yamp.presentation.main.HomeScreen
import org.tegro.yamp.presentation.main.waveShelfOf
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.components.FloatingGlassBottomBar
import org.tegro.yamp.presentation.main.components.LocalTrackMenu
import org.tegro.yamp.presentation.main.components.MiniPlayer
import org.tegro.yamp.presentation.main.components.TrackContextMenu
import org.tegro.yamp.presentation.main.components.TrackItem
import org.tegro.yamp.presentation.main.components.TrackMenuLauncher
import org.tegro.yamp.presentation.player.FullScreenPlayer
import org.tegro.yamp.presentation.radio.RadioScreen
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.crossfade
import org.tegro.yamp.presentation.car.LocalCarClock
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Rule
import org.tegro.yamp.presentation.account.accountEntries
import java.util.TimeZone
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Reference screenshots of the main screens and components (Roborazzi on Robolectric). They catch
 * visual regressions the old source-text checks could not, like the "empty square" radio cards.
 * Images: app/src/test/screenshots. `./gradlew recordRoborazziDebug` re-records them after an intended
 * change, `./gradlew verifyRoborazziDebug` fails on any difference. A plain test run only renders.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class ScreenshotTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        // Images (bundled radio logos) load synchronously and without the crossfade, which runs on real
        // time and would leave them transparent in the frozen frames
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .coroutineContext(Dispatchers.Unconfined)
                .components {
                    add(Interceptor { chain -> chain.withRequest(chain.request.newBuilder().crossfade(false).build()).proceed() })
                }
                .build()
        )
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
    }

    private fun track(id: String, title: String, artist: String = "Исполнитель") =
        TrackDetailsDto(
            id = JsonPrimitive(id), title = title,
            artists = listOf(ArtistDto(id = JsonPrimitive("9"), name = artist)),
            albums = listOf(org.tegro.yamp.data.dto.TrackAlbumDto(id = JsonPrimitive("1"), title = "Album")),
            durationMs = 215_000
        )

    /** The fixture tracks as screens show them (phase 3 step 12–15). */
    private val shown get() = tracks.map { it.toTrack() }

    private val tracks = listOf(
        track("1", "Первая песня", "Группа"),
        track("2", "Очень длинное название трека, которое не помещается в одну строку", "Исполнитель с длинным именем"),
        track("3", "Третья песня")
    )

    private val playlists = listOf(
        UserPlaylistDto(kind = JsonPrimitive(1003), title = "В дорогу", trackCount = 42, revision = 7),
        UserPlaylistDto(kind = JsonPrimitive(1004), title = "Спокойное", trackCount = 1, revision = 2)
    ).mapNotNull { it.toPlaylist() }

    /** A fixed blue cover tint, so the living background is the same on every machine. */
    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))

    /** Renders [content] on the app's living background, with infinite animations frozen. */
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
        // Frames in steps: an image loaded meanwhile is laid out and drawn (crossfade included)
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle() // Coil delivers results on the main looper
        }
    }

    /**
     * Half scale keeps the references small in git and still shows layout and image regressions. A 0.5 %
     * pixel tolerance absorbs font antialiasing differences between Windows (recorded) and Linux (CI).
     */
    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun snap(name: String) = compose.onRoot().captureRoboImage("src/test/screenshots/$name.png", options)

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snapScreen(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    @Test
    fun trackItems() {
        show {
            Column(Modifier.padding(8.dp)) {
                TrackItem(account = pageAccount, track = shown[0], isPlaying = false, onClick = {})
                TrackItem(account = pageAccount, track = shown[1], isPlaying = true, isLiked = true, isDownloaded = true, onClick = {})
                // With a track menu, every row gets the "⋮" button
                CompositionLocalProvider(LocalTrackMenu provides TrackMenuLauncher { _, _, _ -> }) {
                    TrackItem(account = pageAccount, track = shown[2], isPlaying = false, isLiked = true, onClick = {})
                }
            }
        }
        snap("track_items")
    }

    @Test
    fun libraryWithPlaylists() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = shown, isLoading = false, onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(yandexOnly(likes = shown.size, playlists = playlists.size, downloaded = 1)),
                historyCount = 23
            )
        }
        snap("library")
    }

    /** Left-hand wheel side: the settings gear at the left edge, the title aligned to the right. */
    @Composable
    private fun LibraryLeftHand() {
        LibraryScreen(
            settingsWindow = SettingsWindow(), accounts = accountsUi(),
            tracks = shown, isLoading = false, onTrackClick = {}, onPlayAccount = { _, _ -> },
            onDownloadAllClick = {}, onCancelDownload = {},
            sections = listOf(yandexOnly(likes = shown.size, playlists = playlists.size, downloaded = 1)),
            historyCount = 23, controlsOnLeft = true
        )
    }

    @Test
    fun libraryLeftHand() {
        show { LibraryLeftHand() }
        snap("library_left_hand")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun libraryLeftHandHeadUnit() {
        show { LibraryLeftHand() }
        snap("head_library_left_hand")
    }

    /** Right-hand (the default) on the head unit: the title at the left, the gear at the right. */
    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun libraryRightHandHeadUnit() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = shown, isLoading = false, onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(yandexOnly(likes = shown.size, playlists = playlists.size, downloaded = 1)),
                historyCount = 23
            )
        }
        snap("head_library_right_hand")
    }

    @Test
    fun wavePlaying() {
        show {
            HomeScreen(
                waveTrack = shown[0], canDislike = shown[0].supportsDislikes, isPlaying = true, isLoading = false, isLiked = true, progress = { 70_000L },
                shelf = waveShelfOf(true, shown.drop(1), emptyList()), shimmer = false,
                onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {}
            )
        }
        snap("wave_playing")
    }

    @Test
    fun wavePaused() {
        show {
            HomeScreen(
                waveTrack = shown[0], canDislike = shown[0].supportsDislikes, isPlaying = false, isLoading = false, isLiked = false, progress = { 70_000L },
                shelf = waveShelfOf(true, shown.drop(1), emptyList()), shimmer = false,
                onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {}
            )
        }
        snap("wave_paused")
    }

    @Test
    fun waveIdle() {
        show {
            HomeScreen(
                waveTrack = null, canDislike = false, isPlaying = false, isLoading = false, isLiked = false, progress = { 0L },
                shelf = waveShelfOf(false, emptyList(), shown), shimmer = false,
                onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {}
            )
        }
        snap("wave_idle")
    }

    /** First launch: nothing saved yet — the shelf keeps its place with placeholders. */
    @Test
    fun waveLoading() {
        show {
            HomeScreen(
                waveTrack = null, canDislike = false, isPlaying = false, isLoading = true, isLiked = false, progress = { 0L },
                shelf = waveShelfOf(false, emptyList(), emptyList()), shimmer = false,
                onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {}
            )
        }
        snap("wave_loading")
    }

    @Test
    fun openedPlaylist() {
        show {
            PlaylistScreen(
                opened = OpenedPlaylist(playlists[0], shown, isLoading = false),
                currentTrackId = null, isPlaying = false, likedTrackIds = setOf("1"), downloadedTrackIds = emptySet(),
                contentBottom = 0.dp, onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {},
                account = pageAccount, fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
                onRename = {}, onDelete = {}
            )
        }
        snap("playlist")
    }

    /** 5a-6, boards `p5-dl-menu-track`, `p5-dl-track-song`, `p5-dl-track-held`, `p5-dl-track-held-likes`: the track menu's download rows. */
    private fun trackMenuWith(download: org.tegro.yamp.presentation.main.components.TrackDownloadMenu, liked: Boolean = false) = show {
        TrackContextMenu(
            accountTag = null,
            canLike = true,
            track = shown[0], inPlaylist = null, playlists = playlists, isLiked = liked,
            startWithPlaylists = false, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
            onCreatePlaylist = {}, onRemoveFromPlaylist = {}, onOpenArtist = {}, onOpenAlbum = {}, download = download
        )
    }

    @Test
    fun trackMenuDownload() {
        trackMenuWith(org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Start)
        snapScreen("track_menu_download")
    }

    @Test
    fun trackMenuRemoveDownload() {
        trackMenuWith(org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Remove)
        snapScreen("track_menu_download_song")
    }

    @Test
    fun trackMenuHeldByAnAlbum() {
        trackMenuWith(org.tegro.yamp.presentation.main.components.TrackDownloadMenu.Held("Downloaded with Album ‘Night Drive’ and Likes"), liked = true)
        snapScreen("track_menu_download_held")
    }

    @Test
    fun trackMenu() {
        show {
            TrackContextMenu(
                accountTag = null,
                canLike = true,
                track = shown[0], inPlaylist = playlists[0], playlists = playlists, isLiked = false,
                startWithPlaylists = false, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                onCreatePlaylist = {}, onRemoveFromPlaylist = {}, onOpenArtist = {}, onOpenAlbum = {}
            )
        }
        snapScreen("track_menu")
    }

    @Test
    fun playlistPicker() {
        show {
            TrackContextMenu(
                accountTag = null,
                canLike = true,
                track = shown[0], inPlaylist = null, playlists = playlists, isLiked = true,
                startWithPlaylists = true, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                onCreatePlaylist = {}, onRemoveFromPlaylist = {}
            )
        }
        snapScreen("playlist_picker")
    }

    @Test
    fun updateDialog() {
        show {
            org.tegro.yamp.presentation.update.UpdateDialog(
                updateInfo = org.tegro.yamp.data.updater.UpdateCheckResult.UpdateAvailable(
                    versionName = "1.9.3", title = "YAMP 1.9.3", changelog = "• Лайк и дизлайк в шторке\n• Пропуск версии\n• Обложки быстрее",
                    apkDownloadUrl = "", apkSizeBytes = 8_000_000
                ),
                downloadProgress = -1f, onStartDownload = {}, onInstall = {}, onDismiss = {}, onSkip = {}
            )
        }
        snapScreen("dialog_update")
    }

    @Test
    fun deletePlaylistDialog() {
        show {
            org.tegro.yamp.presentation.main.components.DeletePlaylistDialog(playlistTitle = "В дорогу", onConfirm = {}, onDismiss = {})
        }
        snapScreen("dialog_delete_playlist")
    }

    private val settingsState = org.tegro.yamp.presentation.main.components.SettingsUiState(
        crashReports = 0,
        crossfadeMs = 3000, cacheSizeBytes = 1_288_000_000L,
        equalizerAvailable = true,
        storage = org.tegro.yamp.data.download.StorageStatus(cardAvailable = true, onCard = false, cardFreeBytes = 21_400_000_000L)
    )

    // Settings → Accounts (D117): every provider counts, and the entry reads this list only
    private val oneAccount = accountsUi(accountEntries(listOf(testYandex(name = "Тестовый Аккаунт")), emptyList(), emptyList()))
    private val severalAccounts = accountsUi(
        accountEntries(listOf(testYandex()), listOf(testJellyfinRow()), emptyList(), testLocalRow())
    )

    private fun settings(
        name: String,
        page: org.tegro.yamp.presentation.main.components.SettingsPage? = null,
        state: org.tegro.yamp.presentation.main.components.SettingsUiState = settingsState,
        accounts: org.tegro.yamp.presentation.account.AccountsUi = oneAccount,
        signInAgain: org.tegro.yamp.presentation.account.SignInAgainUi? = null
    ) {
        show {
            // The real version comes from git and changes with every commit; the goldens need a fixed one.
            androidx.compose.runtime.CompositionLocalProvider(
                org.tegro.yamp.presentation.account.LocalSignInAgain provides signInAgain,
                org.tegro.yamp.presentation.main.components.LocalAppVersion provides "1.12.2"
            ) { SettingsAt(page, accounts, state) }
        }
        snapScreen(name)
    }

    /** The entry with one account: its name, its provider's icon, its Plus state. */
    @Test
    fun settingsSheet() = settings("settings")

    @Test
    fun settingsEntryOneJellyfin() = settings(
        "settings_entry_jellyfin",
        accounts = accountsUi(accountEntries(emptyList(), listOf(testJellyfinRow()), emptyList()))
    )

    @Test
    fun settingsEntryThisDeviceOnly() = settings(
        "settings_entry_local",
        accounts = accountsUi(accountEntries(emptyList(), emptyList(), emptyList(), testLocalRow()))
    )

    @Test
    fun settingsEntrySeveralAccounts() = settings("settings_entry_several", accounts = severalAccounts)

    /** Settings → Accounts with one account: no "Group queues", no handle. */
    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsAccount() = settings("settings_account", org.tegro.yamp.presentation.main.components.SettingsPage.ACCOUNT)

    /** With several, of any provider: the "Group" switch shows (D64). */
    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsAccountMulti() = settings(
        "accounts_settings_account",
        org.tegro.yamp.presentation.main.components.SettingsPage.ACCOUNT,
        accounts = severalAccounts
    )

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun settingsHeadUnitSeveralAccounts() = settings(
        "head_settings_entry_several", org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE, accounts = severalAccounts
    )

    /** Settings → Interface with several accounts, of any provider: the "Queues" group with "Group queues by account" (D58). */
    @Test
    @Config(qualifiers = "w411dp-h2400dp")
    fun settingsInterfaceSeveralAccounts() = settings(
        "settings_interface_several", org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE, accounts = severalAccounts
    )

    /** A foldable cover screen (~360 dp), Russian: the long hint of "Group queues by account" is shown whole, not cut. */
    @Test
    @Config(qualifiers = "ru-rRU-w360dp-h2400dp-port-xhdpi")
    fun settingsInterfaceSeveralAccountsRu() = settings(
        "settings_interface_several_ru", org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE, accounts = severalAccounts
    )

    /** The same on the head unit at 150 % (1173 x 480 dp): the page scrolls, and the new row is whole above the bottom edge. */
    @Test
    @Config(qualifiers = HEAD_UNIT_150)
    fun settingsHeadUnitInterfaceSeveralAccounts() {
        show {
            androidx.compose.runtime.CompositionLocalProvider(
                org.tegro.yamp.presentation.main.components.LocalAppVersion provides "1.12.2"
            ) { SettingsAt(org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE, severalAccounts, settingsState) }
        }
        val label = ApplicationProvider.getApplicationContext<Application>().getString(org.tegro.yamp.R.string.settings_group_queues)
        // The right pane is the second scroll; bring the row up by hand (performScrollTo does not come back on this layout)
        fun pane() = compose.onAllNodes(androidx.compose.ui.test.hasScrollAction(), useUnmergedTree = true).fetchSemanticsNodes()[1]
        fun row() = compose.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().single()
        val by = row().positionInRoot.y - pane().boundsInRoot.top - 200f
        compose.runOnUiThread { pane().config[androidx.compose.ui.semantics.SemanticsActions.ScrollBy].action?.invoke(0f, by) }
        repeat(5) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        // The page scrolled, and the row lies whole inside the pane: not clipped at the top, bottom or right
        val box = pane().boundsInRoot
        val top = row().positionInRoot.y
        val bottom = top + row().size.height
        val right = row().positionInRoot.x + row().size.width
        org.junit.Assert.assertTrue("row $top..$bottom inside pane ${box.top}..${box.bottom}", top >= box.top && bottom <= box.bottom)
        org.junit.Assert.assertTrue("row right $right inside pane ${box.right}", right <= box.right + 0.5f)
        snapScreen("head_settings_interface_several")
    }
    private fun languageAtEnd(name: String) {
        show {
            CompositionLocalProvider(org.tegro.yamp.presentation.main.components.LocalAppVersion provides "1.12.2") {
                SettingsAt(org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE, severalAccounts, settingsState)
            }
        }
        val pane = compose.onAllNodes(androidx.compose.ui.test.hasScrollAction(), useUnmergedTree = true)
            .fetchSemanticsNodes().last()
        compose.runOnUiThread { pane.config[androidx.compose.ui.semantics.SemanticsActions.ScrollBy].action?.invoke(0f, 6000f) }
        repeat(5) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        listOf("English", "Русский").forEach { label ->
            val option = compose.onAllNodes(androidx.compose.ui.test.hasText(label), useUnmergedTree = true).fetchSemanticsNodes().single()
            org.junit.Assert.assertTrue(label, option.boundsInRoot.height >= option.size.height - 1f)
        }
        snapScreen(name)
    }

    @Test @Config(qualifiers = HEAD_UNIT_150)
    fun settingsInterfaceLanguageHead() = languageAtEnd("language_head_150")

    @Test @Config(qualifiers = "ru-rRU-$HEAD_UNIT_150")
    fun settingsInterfaceLanguageHeadRu() = languageAtEnd("language_head_150_ru")

    @Test @Config(qualifiers = "w360dp-h720dp-port-xhdpi")
    fun settingsInterfaceLanguagePhone() = languageAtEnd("language_phone")

    @Test @Config(qualifiers = "ru-rRU-w360dp-h720dp-port-xhdpi")
    fun settingsInterfaceLanguagePhoneRu() = languageAtEnd("language_phone_ru")

    @Test @Config(qualifiers = "w829dp-h690dp-land-420dpi")
    fun settingsInterfaceLanguageFold() = languageAtEnd("language_fold")

    @Test @Config(qualifiers = "ru-rRU-w829dp-h690dp-land-420dpi")
    fun settingsInterfaceLanguageFoldRu() = languageAtEnd("language_fold_ru")


    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun settingsHeadUnitAccountsPageOne() = settings("head_settings_accounts_one", org.tegro.yamp.presentation.main.components.SettingsPage.ACCOUNT)

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun settingsHeadUnitAccountsPage() = settings(
        "head_settings_accounts", org.tegro.yamp.presentation.main.components.SettingsPage.ACCOUNT, accounts = severalAccounts
    )

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun settingsPhoneOnItsSideAccountsPage() = settings(
        "phone_side_settings_accounts", org.tegro.yamp.presentation.main.components.SettingsPage.ACCOUNT, accounts = severalAccounts
    )

    // Tall windows: the whole page in one picture, so nothing below the fold goes unchecked
    @Test
    @Config(qualifiers = "w411dp-h2400dp")
    fun settingsPlayback() = settings("settings_playback", org.tegro.yamp.presentation.main.components.SettingsPage.PLAYBACK)

    /** A foldable cover screen (~360 dp), Russian: segmented controls wrap or stack, never cut a label. */
    @Test
    @Config(qualifiers = "ru-rRU-w360dp-h2400dp-port-xhdpi")
    fun settingsPlaybackFoldCoverRu() = settings("settings_playback_foldable_cover_ru", org.tegro.yamp.presentation.main.components.SettingsPage.PLAYBACK)

    /** A foldable inner screen on its side, Russian: «Переход» shows «Затухание и нарастание» in full. */
    @Test
    @Config(qualifiers = "ru-rRU-w829dp-h690dp-land-420dpi")
    fun settingsPlaybackFoldInnerRu() = settings("settings_playback_foldable_inner_ru", org.tegro.yamp.presentation.main.components.SettingsPage.PLAYBACK)

    /** Settings → Storage (canvas board 15): the Playback cache at 5 GB (the default), the fill bar and "Used 2.1 GB of 5 GB". */
    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsStorage5Gb() = settings(
        "settings_storage_5gb", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = 5120, streamCacheUsedBytes = 2_254_857_830L)
    )

    /** Unlimited: "Grows until the storage runs out", no bar, "Used 7.4 GB". */
    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsStorageUnlimited() = settings(
        "settings_storage_unlimited", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = -1, streamCacheUsedBytes = 7_945_689_498L)
    )

    /** Off: only the size row, "The cache is off" and the note; nothing to fill, nothing to clear. */
    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsStorageOff() = settings(
        "settings_storage_off", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = 0)
    )

    /** A foldable cover screen (~360 dp), Russian: the six sizes on one row, Unlimited as «∞», nothing cut. */
    @Test
    @Config(qualifiers = "ru-rRU-w360dp-h1100dp-port-xhdpi")
    fun settingsStorageFoldCoverRu() = settings(
        "settings_storage_foldable_cover_ru", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = -1, streamCacheUsedBytes = 7_945_689_498L)
    )

    /** Russian on a phone (411 dp): the six sizes on one row, Unlimited as «∞». */
    @Test
    @Config(qualifiers = "ru-rRU-w411dp-h1100dp")
    fun settingsStorageRu() = settings(
        "settings_storage_ru", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = 5120, streamCacheUsedBytes = 2_254_857_830L)
    )

    /** The head unit: Storage in the landscape sheet (canvas `p5-st-head`). */
    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun settingsStorageHeadUnit() = settings(
        "head_settings_storage", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = 5120, streamCacheUsedBytes = 2_254_857_830L)
    )

    // region 5a-6, step 6 (boards `p5-st-*`): Settings → Storage → Downloads

    private fun dlItem(id: Long, account: String, type: String, ref: String, title: String, total: Int, done: Int, bytes: Long, subtitle: String? = null, pending: Int = 0, failed: Int = 0) =
        org.tegro.yamp.data.download.ItemState(
            origin = org.tegro.yamp.data.cache.DownloadOriginEntity(id, account, type, ref, null, title, subtitle, null, 0L),
            total = total, done = done, pending = pending, failed = failed, bytes = bytes,
            phase = if (pending > 0) org.tegro.yamp.data.download.ItemPhase.RUNNING else org.tegro.yamp.data.download.ItemPhase.IDLE,
            firstRunEnded = pending == 0
        )

    private val downloadsUi = org.tegro.yamp.presentation.main.components.DownloadsUi(
        rows = listOf(
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(1, "yandex:301", "LIKES", "", "", 168, 168, 1_200_000_000L), "Anna"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(2, "jellyfin@srv1:u1", "FAVOURITES", "", "", 64, 64, 600_000_000L), "Home Media"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(3, "yandex:301", "ALBUM", "yandex:album:1", "Night Drive", 6, 6, 58_000_000L, "Lumen Lane"), "Anna"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(4, "jellyfin@srv1:u1", "ALBUM", "jellyfin@srv1:album:2", "Paper Lanterns", 12, 11, 132_000_000L, failed = 1), "Home Media"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(5, "yandex:301", "PLAYLIST", "yandex:playlist:7", "Road trip", 42, 12, 140_000_000L, pending = 30), "Anna"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(6, "jellyfin@srv1:u1", "FOLDER", "jellyfin@srv1:folder:f", "Pink Floyd", 182, 182, 2_100_000_000L), "Home Media"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(7, "yandex:301", "ARTIST", "yandex:artist:9", "Мельница", 147, 147, 1_400_000_000L), "Anna"),
            org.tegro.yamp.presentation.main.components.DownloadRow(dlItem(8, "yandex:301", "SONG", "yandex:track:5", "Glasshouse", 1, 1, 11_000_000L, "Static Bloom"), "Anna")
        ),
        totalBytes = 5_400_000_000L, autoOffNames = listOf("Anna", "Home Media")
    )

    /** The Downloads section on the Storage page: today's rows, the total with «Remove all», one row per item (the whole page, taller than the screen). */
    @Test
    @Config(qualifiers = "w411dp-h1900dp")
    fun settingsStorageDownloads() = settings(
        "settings_storage_downloads", org.tegro.yamp.presentation.main.components.SettingsPage.STORAGE,
        settingsState.copy(streamCacheMb = 5120, streamCacheUsedBytes = 2_254_857_830L, downloads = downloadsUi)
    )

    /** An opened row: what it is, its songs with their sizes (read-only), the failed one with Retry, «Remove download» for the row. */
    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsDownloadDetails() {
        val songs = listOf("Paper Lanterns", "Harbour Wall", "Low Tide", "Lantern Row", "Driftwood", "Salt Air", "Grey Water", "Small Hours").mapIndexed { i, title ->
            org.tegro.yamp.presentation.main.components.DownloadTrackRow("$i", title, "The Quiet Coast", null, 12_000_000L + i * 1_000_000L, failed = title == "Driftwood", waiting = false)
        }
        show {
            androidx.compose.foundation.layout.Column(Modifier.padding(horizontal = 16.dp, vertical = 24.dp)) {
                DownloadDetails(
                    downloadsUi.rows[3],
                    org.tegro.yamp.presentation.main.components.SettingsActions(downloadTracks = { songs }),
                    onBack = null
                ) {}
            }
        }
        snapScreen("settings_download_details")
    }

    /** «Remove all»: the total freed and the accounts whose auto-download goes off. */
    @Test
    fun settingsDownloadsRemoveAll() {
        show { org.tegro.yamp.presentation.main.components.RemoveAllDialog(downloadsUi, {}, {}) }
        snapScreen("settings_downloads_remove_all")
    }

    // endregion

    /** Settings → Player (canvas `pl-settings`): the layout, the next tracks, likes by gestures. */
    @Test
    fun settingsPlayer() = settings(
        "settings_player",
        org.tegro.yamp.presentation.main.components.SettingsPage.PLAYER,
        settingsState.copy(playerCarLayout = true, playerNextThree = true)
    )

    /** Poweramp Equalizer installed: the hint for its per-app settings shows under the crossfade. */
    @Test
    @Config(qualifiers = "w411dp-h2400dp")
    fun settingsPlaybackPoweramp() = settings(
        "settings_playback_poweramp",
        org.tegro.yamp.presentation.main.components.SettingsPage.PLAYBACK,
        settingsState.copy(powerampEqualizer = true)
    )

    @Test
    @Config(qualifiers = "w411dp-h1800dp")
    fun settingsInterface() = settings("settings_interface", org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE)

    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsAbout() = settings("settings_about", org.tegro.yamp.presentation.main.components.SettingsPage.ABOUT)

    /** The Developer section (D101, canvas `px-settings-dev`, `px-dev-off`, `px-dev-on`, `px-dev-car`). */
    @Test
    fun settingsWithDeveloperSection() = settings(
        "settings_developer_section", state = settingsState.copy(developerSection = true)
    )

    @Test
    @Config(qualifiers = "w411dp-h1100dp")
    fun settingsDeveloperOff() = settings(
        "settings_developer_off", org.tegro.yamp.presentation.main.components.SettingsPage.DEVELOPER, settingsState.copy(developerSection = true)
    )

    @Test
    @Config(qualifiers = "ru-rRU-w411dp-h1100dp")
    fun settingsDeveloperOnRu() = settings(
        "settings_developer_on_ru", org.tegro.yamp.presentation.main.components.SettingsPage.DEVELOPER,
        settingsState.copy(developerSection = true, allowYandexWithoutPlus = true)
    )

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun settingsDeveloperHeadUnit() = settings(
        "head_settings_developer", org.tegro.yamp.presentation.main.components.SettingsPage.DEVELOPER,
        settingsState.copy(developerSection = true, allowYandexWithoutPlus = true),
        accountsUi(accountEntries(listOf(testYandex(name = "Тестовый Аккаунт", hasPlus = false).copy(plusCheckedAt = 1L)), emptyList(), emptyList()))
    )

    @Test
    @Config(qualifiers = "w360dp-h2400dp")
    fun settingsPlaybackNarrow() = settings(
        "settings_playback_narrow",
        org.tegro.yamp.presentation.main.components.SettingsPage.PLAYBACK,
        settingsState.copy(storage = settingsState.storage.copy(onCard = true, moving = 37 to 214))
    )

    @Test
    @Config(qualifiers = "+land")
    fun settingsSheetLandscape() = settings("settings_landscape")

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun settingsHeadUnit() = settings("head_settings", org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE)

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun settingsPhoneOnItsSide() = settings("phone_side_settings", org.tegro.yamp.presentation.main.components.SettingsPage.PLAYBACK)

    @Test
    fun miniPlayerAndBottomBar() {
        show {
            Column(Modifier.padding(top = 24.dp)) {
                MiniPlayer(
                    track = tracks[0].toTrack(), isPlaying = true, progress = { 60_000L },
                    onPlayPauseClick = {}, onNextClick = {}, onClick = {}, onDismiss = {}
                )
                FloatingGlassBottomBar(currentRoute = "library", onNavigate = {})
            }
        }
        snap("mini_player_bottom_bar")
    }

    @Composable
    private fun Player(
        track: TrackDetailsDto = tracks[0],
        isPlaying: Boolean = true,
        quality: String? = testString(R.string.quality_stream, "MP3", 320),
        queueOpen: Boolean = false,
        fetchingMore: Boolean = false,
        source: String = testString(R.string.wave_title)
    ) {
        CompositionLocalProvider(org.tegro.yamp.utils.LocalStreamQuality provides quality) {
            FullScreenPlayer(
                coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
                account = null,
                track = track.toTrack(), canDislike = track.toTrack().supportsDislikes, isPlaying = isPlaying, isLiked = true, progress = { 82_000L }, queue = tracks.map { it.toTrack() },
                onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
                onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
                sourceLabel = source, isFetchingMoreQueue = fetchingMore, initialQueueOpen = queueOpen
            )
        }
    }

    @Test
    fun fullPlayer() {
        show { Player() }
        snap("full_player")
    }

    @Test
    fun fullPlayerPaused() {
        show { Player(isPlaying = false, quality = null) }
        snap("full_player_paused")
    }

    /** Radio: the station card with "В ЭФИРЕ", the live line instead of the timeline, no "Далее". */
    @Test
    fun fullPlayerRadio() {
        show { Player(track = tracks[0].copy(id = JsonPrimitive("radio_europa"), title = "Европа Плюс", isRadio = true, artists = emptyList()), source = testString(R.string.tab_radio)) }
        snap("full_player_radio")
    }

    @Test
    @Config(qualifiers = "+land")
    fun fullPlayerLandscape() {
        show { Player() }
        snap("full_player_land")
    }

    @Test
    fun playerQueue() {
        show { Player(queueOpen = true, fetchingMore = true) }
        snap("player_queue")
    }

    /** Bundled station logos on their cards: the 1.4.x "empty square" regression shows up here. */
    @Test
    fun radioStations() {
        val stations = RadioRepository(ApplicationProvider.getApplicationContext()).getBuiltinStations()
        show {
            RadioScreen(
                stations = stations, allStations = stations, selectedCategory = RadioCategory.ALL,
                onCategorySelect = {}, currentStationId = stations.first().id, isPlaying = true,
                favoriteStationIds = setOf(stations[1].id, stations[2].id), onStationClick = {}, onToggleFavorite = {}, onPlayPause = {}
            )
        }
        snap("radio")
    }

    /** The list carried up under the header, as a finger does it. */
    private fun scrollBy(px: Float) {
        compose.onRoot().performTouchInput {
            down(center)
            repeat(12) { moveBy(Offset(0f, -px / 12), delayMillis = 16) }
            advanceEventTime(200)
            up()
        }
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun searchScrolled() {
        show {
            SearchScreen(
                query = "", onQueryChange = {}, results = emptyList(), weeklyHits = shown, trendTracks = shown,
                isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, _ -> },
                onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap(), history = listOf("кино")
            )
        }
        scrollBy(500f)
        snap("search_scrolled")
    }

    @Test
    fun libraryScrolled() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = shown, isLoading = false, onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(yandexOnly(likes = shown.size, playlists = playlists.size, downloaded = 1))
            )
        }
        scrollBy(500f)
        snap("library_scrolled")
    }

    /** Down in the list: the station on air and its knob in the header, the genres pinned under it. */
    @Test
    fun radioScrolled() {
        val stations = RadioRepository(ApplicationProvider.getApplicationContext()).getBuiltinStations()
        show {
            RadioScreen(
                stations = stations, allStations = stations, selectedCategory = RadioCategory.ALL,
                onCategorySelect = {}, currentStationId = stations.first().id, isPlaying = true,
                favoriteStationIds = setOf(stations[1].id, stations[2].id), onStationClick = {}, onToggleFavorite = {}, onPlayPause = {}
            )
        }
        scrollBy(1100f)
        snap("radio_scrolled")
    }

    @Test
    fun waveWeakLink() {
        show {
            CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) {
                HomeScreen(
                    waveTrack = shown[0], canDislike = shown[0].supportsDislikes, isPlaying = true, isLoading = false, isLiked = true, progress = { 70_000L },
                    shelf = waveShelfOf(true, shown.drop(1), emptyList()), shimmer = false,
                    onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {}
                )
            }
        }
        snap("wave_weak_link")
    }

    @Test
    fun playerNoConnection() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.NONE) { Player() } }
        snap("player_no_connection")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carWeakLink() {
        show { CompositionLocalProvider(LocalLinkState provides LinkState.WEAK) { Car(isLandscape = true) } }
        snap("car_weak_link")
    }

    private val album = AlbumDto(
        id = JsonPrimitive(2), title = "Группа крови", year = 1988, trackCount = 3,
        artists = listOf(ArtistDto(id = JsonPrimitive(7), name = "Кино")), volumes = listOf(tracks)
    )

    private val longList = (1..12).map { track("$it", "Песня номер $it", "Кино") }

    /** A page on a side, as the app lays it out: tabs and mini-player along the bottom. */
    @Composable
    private fun Docked(route: String, mini: Boolean = true, page: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize()) {
            page()
            DockScrim(Modifier.align(Alignment.BottomStart), tabsOnly = !mini)
            FloatingGlassDock(
                currentRoute = route,
                onNavigate = {},
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = DockBottomGap),
                player = {
                    if (mini) MiniPlayer(
                        track = tracks[0].toTrack(), isPlaying = true, progress = { 60_000L },
                        onPlayPauseClick = {}, onNextClick = {}, onClick = {}, onDismiss = {}
                    )
                }
            )
        }
    }

    private fun dockedArtist(name: String) {
        show {
            Docked("library") {
                CatalogPageScreen(
                    state = CatalogPageState(
                        CatalogPage.Artist("7", "Кино", pageAccount),
                        artist = ArtistBriefDto(ArtistDto(id = JsonPrimitive(7), name = "Кино"), longList, listOf(album)).toArtistParts().toArtistPage(),
                        isLoading = false
                    ),
                    currentTrackId = "1", isPlaying = true, likedTrackIds = setOf("1"), contentBottom = DockClearance, actions = catalogActions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
                )
            }
        }
        snap(name)
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitArtist() = dockedArtist("head_artist")

    @Test
    @Config(qualifiers = OLD_HEAD_UNIT)
    fun oldHeadUnitArtist() = dockedArtist("head_old_artist")

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun phoneOnItsSideArtist() = dockedArtist("phone_side_artist")

    private fun dockedPlaylist(name: String, opened: OpenedPlaylist) {
        show {
            Docked("library") {
                PlaylistScreen(
                    opened = opened,
                    currentTrackId = null, isPlaying = false, likedTrackIds = setOf("1"), downloadedTrackIds = emptySet(),
                    contentBottom = DockClearance, onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {},
                    account = pageAccount, fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
                    onRename = {}, onDelete = {}
                )
            }
        }
        snap(name)
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitPlaylist() = dockedPlaylist("head_playlist", OpenedPlaylist(playlists[0], longList.map { it.toTrack() }, isLoading = false))

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitPlaylistFailed() = dockedPlaylist(
        "head_playlist_failed",
        OpenedPlaylist(playlists[0], isLoading = false, failed = true, failReason = "HTTP 400 playlistIdBindingError")
    )

    private fun dockedWave(name: String) {
        show {
            Docked("home", mini = false) {
                HomeScreen(
                    waveTrack = shown[0], canDislike = shown[0].supportsDislikes, isPlaying = true, isLoading = false, isLiked = true, progress = { 70_000L },
                    shelf = waveShelfOf(true, shown.drop(1), emptyList()), shimmer = false,
                    onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = {}, onShelfClick = {},
                    contentBottom = DockClearance, clearBottomEdge = true
                )
            }
        }
        snap(name)
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitWave() = dockedWave("head_wave")

    @Test
    @Config(qualifiers = PHONE_ON_SIDE)
    fun phoneOnItsSideWave() = dockedWave("phone_side_wave")

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitLibrary() {
        show {
            Docked("library") {
                LibraryScreen(
                    settingsWindow = SettingsWindow(), accounts = accountsUi(),
                    tracks = longList.map { it.toTrack() }, isLoading = false, onTrackClick = {}, onPlayAccount = { _, _ -> },
                    onDownloadAllClick = {}, onCancelDownload = {},
                    sections = listOf(yandexOnly(likes = longList.size, playlists = 0, downloaded = 0))
                )
            }
        }
        snap("head_library")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitSearch() {
        show {
            Docked("search") {
                SearchScreen(
                    query = "", onQueryChange = {}, results = emptyList(), weeklyHits = longList.map { it.toTrack() }, trendTracks = longList.map { it.toTrack() },
                    isSearching = false, currentTrackId = null, isPlaying = false,
                    onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, _ -> },
                    onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap(), history = listOf("кино")
                )
            }
        }
        snap("head_search")
    }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun headUnitRadio() {
        val stations = RadioRepository(ApplicationProvider.getApplicationContext()).getBuiltinStations()
        show {
            Docked("radio") {
                RadioScreen(
                    stations = stations, allStations = stations, selectedCategory = RadioCategory.ALL,
                    onCategorySelect = {}, currentStationId = stations.first().id, isPlaying = true,
                    favoriteStationIds = setOf(stations[1].id, stations[2].id), onStationClick = {}, onToggleFavorite = {}, onPlayPause = {}
                )
            }
        }
        snap("head_radio")
    }

    /** The account an artist / album page belongs to (5a-5): a page from Search names it as one from the library does. */
    private val pageAccount = org.tegro.yamp.domain.account.AccountId.yandex("1001")
    private val pageTags = org.tegro.yamp.presentation.account.accountTags(
        listOf(org.tegro.yamp.domain.model.UserAccount(uid = "1001", login = "anna", displayName = "Anna", token = "t"))
    )

    @Test
    fun artistPage() {
        show {
            CatalogPageScreen(
                state = CatalogPageState(
                    CatalogPage.Artist("7", "Кино", pageAccount),
                    artist = ArtistBriefDto(ArtistDto(id = JsonPrimitive(7), name = "Кино"), tracks, listOf(album, album.copy(id = JsonPrimitive(3), title = "Звезда по имени Солнце", year = 1989))).toArtistParts().toArtistPage(),
                    isLoading = false
                ),
                currentTrackId = "1", isPlaying = true, likedTrackIds = setOf("1"), contentBottom = 0.dp, actions = catalogActions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(),
                accountTags = pageTags
            )
        }
        snap("artist")
    }

    @Test
    fun albumPage() {
        show {
            CatalogPageScreen(
                state = CatalogPageState(CatalogPage.Album("2", "Группа крови", pageAccount), album = album.toAlbum(), isLoading = false),
                currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(), contentBottom = 0.dp, actions = catalogActions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(),
                accountTags = pageTags
            )
        }
        snap("album")
    }

    @Test
    fun searchWithArtistsAndAlbums() {
        show {
            SearchScreen(
                query = "кино", onQueryChange = {}, results = shown.foundBy(pageAccount), weeklyHits = emptyList(), trendTracks = emptyList(),
                isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, _ -> },
                onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap(),
                artists = listOf(ArtistDto(id = JsonPrimitive(7), name = "Кино"), ArtistDto(id = JsonPrimitive(8), name = "Кино и немцы")).mapNotNull { it.toArtist() }.foundBy(pageAccount),
                albums = listOf(album).mapNotNull { it.toAlbum() }.foundBy(pageAccount)
            )
        }
        snap("search_results")
    }

    @Test
    fun searchHistory() {
        show {
            SearchScreen(
                query = "", onQueryChange = {}, results = emptyList(), weeklyHits = shown, trendTracks = shown,
                isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, _ -> },
                onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap(), history = listOf("кино", "ария", "radio record")
            )
        }
        snap("search_history")
    }

    @Test
    fun searchRecentPanelOpen() {
        show {
            SearchScreen(
                query = "", onQueryChange = {}, results = emptyList(), weeklyHits = shown, trendTracks = shown,
                isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, _ -> },
                onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap(), history = listOf("кино", "ария", "radio record"),
                initiallyShowHistory = true
            )
        }
        snap("search_recent_open")
    }

    // --- Phase 3b (D81): the Next states and the buffered part (canvas: Design/yamp/buffering.jsx) ---

    @Composable
    private fun WithNext(look: org.tegro.yamp.presentation.player.NextLook, bufferedMs: Long, content: @Composable () -> Unit) =
        CompositionLocalProvider(
            org.tegro.yamp.presentation.player.LocalPlaybackAux provides
                org.tegro.yamp.presentation.player.PlaybackAux(next = { look }, buffered = { bufferedMs }),
            content = content
        )

    @Test
    fun fullPlayerNextLoading() {
        show { WithNext(org.tegro.yamp.presentation.player.NextLook.LOADING, 150_000L) { Player() } }
        snap("next_full_player_loading")
    }

    @Test
    fun fullPlayerNextFailed() {
        show { WithNext(org.tegro.yamp.presentation.player.NextLook.FAILED, 150_000L) { Player() } }
        snap("next_full_player_failed")
    }

    /** Ready, and the whole file is on disk: the bar's loaded part runs to the end. */
    @Test
    fun fullPlayerNextReadyOnDisk() {
        show { WithNext(org.tegro.yamp.presentation.player.NextLook.READY, Long.MAX_VALUE) { Player() } }
        snap("next_full_player_ready_disk")
    }

    @Test
    fun miniPlayerNextStates() {
        show {
            Column(Modifier.padding(top = 24.dp)) {
                listOf(
                    org.tegro.yamp.presentation.player.NextLook.READY to 170_000L,
                    org.tegro.yamp.presentation.player.NextLook.LOADING to 120_000L,
                    org.tegro.yamp.presentation.player.NextLook.FAILED to 120_000L
                ).forEach { (look, buffered) ->
                    WithNext(look, buffered) {
                        MiniPlayer(
                            track = tracks[0].toTrack(), isPlaying = true, progress = { 60_000L },
                            onPlayPauseClick = {}, onNextClick = {}, onClick = {}, onDismiss = {}
                        )
                    }
                }
            }
        }
        snap("next_mini_player_states")
    }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun carWideNextLoading() {
        show { WithNext(org.tegro.yamp.presentation.player.NextLook.LOADING, 140_000L) { Car(isLandscape = true) } }
        snap("next_car_wide_loading")
    }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun carWideNextFailed() {
        show { WithNext(org.tegro.yamp.presentation.player.NextLook.FAILED, 140_000L) { Car(isLandscape = true) } }
        snap("next_car_wide_failed")
    }

    // --- Canvas 5e: seeking a converted stream before its disk copy is complete (Design/yamp/seek.jsx) ---

    /** The hollow ring instead of the bead, the copy's share (63%) as the loaded part, the played part dimmed. */
    @Composable
    private fun SeekLocked(content: @Composable () -> Unit) =
        CompositionLocalProvider(
            org.tegro.yamp.presentation.player.LocalPlaybackAux provides org.tegro.yamp.presentation.player.PlaybackAux(
                next = { org.tegro.yamp.presentation.player.NextLook.READY }, buffered = { 100_000L }, seekLock = { 0.63f }
            ),
            content = content
        )

    @Test
    fun seekLockedPortrait() {
        show { SeekLocked { Player() } }
        snap("seek_locked_portrait")
    }

    @Test
    @Config(qualifiers = "+land")
    fun seekLockedLandscape() {
        show { SeekLocked { Player() } }
        snap("seek_locked_land")
    }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun seekLockedCarLeftHand() {
        show { SeekLocked { Car(isLandscape = true) } }
        snap("seek_locked_car_left")
    }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun seekLockedCarRightHand() {
        show { SeekLocked { Car(isLandscape = true, steeringWheelOnLeft = false) } }
        snap("seek_locked_car_right")
    }

    /** A split pane on the head unit (1280 wide): the loading ring and the loaded part at the car's scale. */
    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun carSplitNextLoading() {
        show { WithNext(org.tegro.yamp.presentation.player.NextLook.LOADING, 140_000L) { Car(isLandscape = true) } }
        snap("next_car_split_loading")
    }

    private val catalogActions = testCatalogActions()

    @Test
    fun carPortrait() {
        show { Car(isLandscape = false) }
        snap("car_portrait")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carLandscape() {
        show { Car(isLandscape = true) }
        snap("car_landscape")
    }

    @Test
    @Config(qualifiers = "+land")
    fun carLandscapeRightHandDrive() {
        show { Car(isLandscape = true, steeringWheelOnLeft = false) }
        snap("car_landscape_right_wheel")
    }

    /** A head unit: 1920×720, a flat 2.67:1 screen. */
    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun carWideHeadUnit() {
        show { Car(isLandscape = true) }
        snap("car_wide_head_unit")
    }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun carWideHeadUnitRightHandDrive() {
        show { Car(isLandscape = true, steeringWheelOnLeft = false) }
        snap("car_wide_head_unit_right_wheel")
    }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun settingsWideHeadUnit() = settings("wide_head_settings", org.tegro.yamp.presentation.main.components.SettingsPage.INTERFACE)

    @Test
    @Config(qualifiers = "+land")
    fun carLandscapeUiScaled() {
        // Enlarged UI, as the global density override produces for a low-reported-density screen.
        show {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density * 1.4f, base.fontScale)) {
                Car(isLandscape = true)
            }
        }
        snap("car_landscape_scaled")
    }

    @Composable
    @Suppress("UNUSED_PARAMETER") // standing, the Car layout is the phone player (the wide layout needs a wide screen)
    private fun Car(isLandscape: Boolean, steeringWheelOnLeft: Boolean = true, track: TrackDetailsDto = tracks[0]) =
        CarPlayerForTest(
            track = track.toTrack(), queue = listOf(track, tracks[2], tracks[1], tracks[0]).map { it.toTrack() },
            upcoming = listOf(tracks[2], tracks[1], tracks[0]).map { it.toTrack() }, steeringWheelOnLeft = steeringWheelOnLeft
        )

    /** Radio in the car: no timeline, the on-air line instead. */
    @Test
    @Config(qualifiers = "+land")
    fun carRadio() {
        show { Car(isLandscape = true, track = tracks[0].copy(id = JsonPrimitive("radio_europa"), title = "Европа Плюс", isRadio = true)) }
        snap("car_radio")
    }

    // region Playlist editing for every account (docs/playlist-editing.md, step 6)

    private val plAccount = org.tegro.yamp.domain.account.AccountId.jellyfin("srv1", "u1")
    private val plServer = "jellyfin@srv1"
    private val plAll = org.tegro.yamp.domain.provider.PlaylistOp.entries.toSet()
    private val plLocal = plAll - org.tegro.yamp.domain.provider.PlaylistOp.SET_PUBLIC
    private val plJf108 = plAll - org.tegro.yamp.domain.provider.PlaylistOp.RENAME - org.tegro.yamp.domain.provider.PlaylistOp.SET_PUBLIC

    private val plLists = listOf("Road trip" to 42, "Evening at home" to 28, "Discover weekly" to 30, "Long drives" to 64, "Focus" to 51, "Workout" to 35, "Sunday morning" to 18, "Rainy days" to 22)
        .mapIndexed { i, (title, n) -> org.tegro.yamp.domain.media.Playlist(org.tegro.yamp.domain.queue.MediaRef(plServer, "playlist", "p$i"), title, n, cover = null, isPublic = i == 2) }

    private fun plActions(ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>, reason: org.tegro.yamp.domain.provider.PlaylistUnavailableReason? = null) = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> },
        playlistOps = { ops }, playlistReason = { reason }
    )

    private fun plPage(lists: List<org.tegro.yamp.domain.media.Playlist>) = CatalogPageState(
        page = CatalogPage.Browse(org.tegro.yamp.presentation.catalog.BrowseKind.PLAYLISTS, testString(R.string.jellyfin_lib_playlists), plAccount),
        browse = org.tegro.yamp.presentation.catalog.BrowseList(lists.map(org.tegro.yamp.presentation.catalog.BrowseItem::OfPlaylist), next = null),
        isLoading = false, serverName = "Home Media"
    )

    private fun playlistsPage(
        lists: List<org.tegro.yamp.domain.media.Playlist> = plLists,
        ops: Set<org.tegro.yamp.domain.provider.PlaylistOp> = plAll,
        grid: Boolean = false,
        reason: org.tegro.yamp.domain.provider.PlaylistUnavailableReason? = null
    ) = show {
        CatalogPageScreen(
            plPage(lists), null, false, emptySet(), 0.dp, plActions(ops, reason), downloadedItems = NoDownloadedItems, foldedGroups = emptySet(),
            viewMode = if (grid) org.tegro.yamp.domain.model.ViewMode.GRID else org.tegro.yamp.domain.model.ViewMode.LIST
        )
    }

    @Test
    fun playlistsPageList() { playlistsPage(plLists.take(4)); snapScreen("playlists_page_list") }

    @Test
    fun playlistsPageGrid() { playlistsPage(plLists.take(4), grid = true); snapScreen("playlists_page_grid") }

    @Test
    fun playlistsPageReadOnly() { playlistsPage(plLists.take(4), ops = emptySet()); snapScreen("playlists_page_readonly") }

    @Test
    fun playlistsPageNoPlus() {
        playlistsPage(plLists.take(4), ops = emptySet(), reason = org.tegro.yamp.domain.provider.PlaylistUnavailableReason.NO_SUBSCRIPTION)
        snapScreen("playlists_page_noplus")
    }

    @Test
    fun playlistsPageNoPlusEmpty() {
        playlistsPage(emptyList(), ops = emptySet(), reason = org.tegro.yamp.domain.provider.PlaylistUnavailableReason.NO_SUBSCRIPTION)
        snapScreen("playlists_page_noplus_empty")
    }

    @Test
    fun playlistsPageEmpty() { playlistsPage(emptyList()); snapScreen("playlists_page_empty") }

    @Test
    @Config(qualifiers = "w360dp-h780dp-port-xhdpi")
    fun playlistsPageFoldCoverList() { playlistsPage(); snapScreen("playlists_page_fold_cover_list") }

    @Test
    @Config(qualifiers = "w360dp-h780dp-port-xhdpi")
    fun playlistsPageFoldCoverGrid() { playlistsPage(grid = true); snapScreen("playlists_page_fold_cover_grid") }

    @Test
    @Config(qualifiers = "w674dp-h830dp-port-xhdpi")
    fun playlistsPageFoldInnerList() { playlistsPage(); snapScreen("playlists_page_fold_inner_list") }

    @Test
    @Config(qualifiers = "w674dp-h830dp-port-xhdpi")
    fun playlistsPageFoldInnerGrid() { playlistsPage(grid = true); snapScreen("playlists_page_fold_inner_grid") }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun playlistsPageHeadList() { playlistsPage(); snapScreen("head_playlists_page_list") }

    @Test
    @Config(qualifiers = WIDE_HEAD_UNIT)
    fun playlistsPageHeadGrid() { playlistsPage(grid = true); snapScreen("head_playlists_page_grid") }

    private fun plTarget(ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>) =
        org.tegro.yamp.presentation.media.MediaTarget.of(plLists[0], "Playlist · 42 tracks", plAccount, ops)

    private fun playlistRowMenu(name: String, ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>) {
        val target = plTarget(ops)
        show {
            org.tegro.yamp.presentation.media.MediaMenuSheet(target, org.tegro.yamp.presentation.media.mediaMenuRows(target, fitsActiveQueue = true), null, {}, {})
        }
        snapScreen(name)
    }

    @Test
    fun playlistRowMenuFull() = playlistRowMenu("playlist_row_menu", plAll)

    @Test
    fun playlistRowMenuLocal() = playlistRowMenu("playlist_row_menu_local", plLocal)

    private fun openedPlaylistMenu(
        name: String,
        ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>,
        download: org.tegro.yamp.presentation.media.ItemDownloadMenu = org.tegro.yamp.presentation.media.ItemDownloadMenu.Hidden
    ) {
        show {
            PlaylistScreen(
                opened = OpenedPlaylist(playlists[0], shown, isLoading = false),
                currentTrackId = null, isPlaying = false, likedTrackIds = setOf("1"), downloadedTrackIds = emptySet(),
                contentBottom = 0.dp, onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {},
                account = pageAccount, fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
                onRename = {}, onDelete = {}, ops = ops, download = download
            )
        }
        compose.onNodeWithContentDescription(testString(R.string.cd_playlist_menu)).performClick()
        repeat(5) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        snapScreen(name)
    }

    @Test
    fun openedPlaylistMenuFull() = openedPlaylistMenu("playlist_menu_full", plAll)

    /** 5a-6 (boards `p5-dl-menu-playlist`, `p5-dl-progress`, `p5-dl-sync`): the opened playlist's own ⋮ carries the download rows. */
    private fun playlistItem(pending: Int, ended: Boolean, done: Int) = org.tegro.yamp.data.download.ItemState(
        origin = org.tegro.yamp.data.cache.DownloadOriginEntity(1, "yandex:301", "PLAYLIST", "yandex:playlist:1", null, "Road trip", null, null, 0L),
        total = 42, done = done, pending = pending, failed = 0, bytes = 0, phase = org.tegro.yamp.data.download.ItemPhase.RUNNING, firstRunEnded = ended
    )

    @Test
    fun openedPlaylistMenuDownload() = openedPlaylistMenu(
        "playlist_menu_download", plAll, org.tegro.yamp.presentation.media.ItemDownloadMenu(start = true)
    )

    @Test
    fun openedPlaylistMenuDownloading() = openedPlaylistMenu(
        "playlist_menu_downloading", plAll, org.tegro.yamp.presentation.media.ItemDownloadMenu(active = playlistItem(30, false, 12))
    )

    @Test
    fun openedPlaylistMenuRemoveDownload() = openedPlaylistMenu(
        "playlist_menu_download_remove", plAll, org.tegro.yamp.presentation.media.ItemDownloadMenu(remove = true)
    )

    @Test
    fun openedPlaylistMenuLocal() = openedPlaylistMenu("playlist_menu_local", plLocal)

    @Test
    fun openedPlaylistMenuJellyfin108() = openedPlaylistMenu("playlist_menu_jf108", plJf108)

    @Test
    @Config(qualifiers = "ru")
    fun deletePlaylistDialogRu() {
        show { org.tegro.yamp.presentation.main.components.DeletePlaylistDialog(playlistTitle = "В дорогу", onConfirm = {}, onDismiss = {}) }
        snapScreen("dialog_delete_playlist_ru")
    }

    /** The Add to playlist picker of an account with no playlists yet: only the «+» row. */
    @Test
    fun playlistPickerEmpty() {
        show {
            TrackContextMenu(
                accountTag = null,
                canLike = true,
                track = shown[0], inPlaylist = null, playlists = emptyList(), isLiked = true,
                startWithPlaylists = true, onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {},
                onCreatePlaylist = {}, onRemoveFromPlaylist = {}
            )
        }
        snapScreen("playlist_picker_empty")
    }

    /** Save as playlist: the name dialog with the queue's own name filled in. */
    @Test
    fun saveAsPlaylistDialog() {
        show {
            org.tegro.yamp.presentation.main.components.PlaylistNameDialog(
                title = testString(R.string.playlist_new), confirmLabel = testString(R.string.playlist_create), initialName = "Solo drive", onConfirm = {}, onDismiss = {}
            )
        }
        snapScreen("dialog_save_as_playlist")
    }

    /** "This device" with no playlists: its Playlists row stays, with 0, so the page and its «+» can be reached. */
    @Test
    fun libraryPlaylistsRowAtZero() {
        show {
            LibraryScreen(
                settingsWindow = SettingsWindow(), accounts = accountsUi(),
                tracks = emptyList(), isLoading = false,
                onTrackClick = {}, onPlayAccount = { _, _ -> },
                onDownloadAllClick = {}, onCancelDownload = {},
                sections = listOf(
                    org.tegro.yamp.presentation.catalog.AccountLibrary(
                        org.tegro.yamp.domain.account.AccountId.local(), "This device", "This device",
                        mapOf(
                            org.tegro.yamp.presentation.catalog.LibraryRow.LIKED to 24, org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS to 0,
                            org.tegro.yamp.presentation.catalog.LibraryRow.ALBUMS to 214, org.tegro.yamp.presentation.catalog.LibraryRow.ARTISTS to 96,
                            org.tegro.yamp.presentation.catalog.LibraryRow.FOLDERS to 4
                        ),
                        canCreatePlaylist = true
                    )
                )
            )
        }
        snapScreen("library_playlists_row_zero")
    }

    // endregion

    private companion object {
        /** 21.10.2026 10:30 MSK: the car clock in the screenshots. */
        const val FIXED_TIME = 1_792_567_800_000L
        const val HEAD_UNIT = "w1280dp-h720dp-land-mdpi"
        /** The user's head unit at 150 %: 1173 x 480 dp. */
        const val HEAD_UNIT_150 = "w1173dp-h480dp-land-hdpi"
        /** A head unit: 1920×720 at mdpi. */
        const val WIDE_HEAD_UNIT = "w1920dp-h720dp-land-mdpi"
        const val OLD_HEAD_UNIT = "w1024dp-h600dp-land-mdpi"
        const val PHONE_ON_SIDE = "w800dp-h360dp-land-xhdpi"
    }

    // ── Sign in again (D126): Settings → Accounts with a locked Yandex account ──
    private fun lockedAccounts(name: String) {
        val locked = severalAccounts.entries.mapNotNull { entry -> entry.yandex?.let { entry.key } }.toSet()
        val ui = org.tegro.yamp.presentation.account.SignInAgainUi(locked, onSignIn = {}, onRemove = {})
        settings(name, org.tegro.yamp.presentation.main.components.SettingsPage.ACCOUNT, accounts = severalAccounts, signInAgain = ui)
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun settingsHeadUnitAccountsPageWithALockedAccount() = lockedAccounts("head_settings_accounts_sign_in_150")

    @Test
    fun settingsAccountsPageWithALockedAccount() = lockedAccounts("settings_accounts_sign_in")
}
