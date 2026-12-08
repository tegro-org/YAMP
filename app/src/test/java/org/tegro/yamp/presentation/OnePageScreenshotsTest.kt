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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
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
import org.tegro.yamp.data.download.DownloadQueueState
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.ViewMode
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.BrowseItem
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.BrowseList
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.catalog.PageDownload
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.components.LocalTrackMenu
import org.tegro.yamp.presentation.main.components.TrackMenuLauncher
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** 5a-5, one page per section (canvas section 22, `p5-one-*`): the same Liked / Downloaded page for every account. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class OnePageScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF2C4FA8), Color(0xFF14224A))

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private val rock = AccountId.yandex("302")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val device = AccountId.local()

    private val tags = listOf(
        AccountTag(rock.value, "Rock", "R", Color(0xFFD96C8A)),
        AccountTag(home.value, "alex", "A", Color(0xFF8E6FD8)),
        AccountTag(device.value, "This device", "T", Color(0xFF3E8F6A))
    )

    private val titles = listOf(
        "Night Drive" to "Lumen Lane", "Coastal Road" to "Lumen Lane", "Paper Lanterns" to "The Quiet Coast",
        "Tidewater" to "Harbor Lights", "Sodium Lights" to "Static Bloom", "Overpass" to "Lumen Lane",
        "Small Hours" to "North Fields", "Glasshouse" to "Static Bloom", "Copper Sky" to "Hollow Pines",
        "Field Notes" to "Field Notes", "Low Orbit" to "Static Bloom", "Kite Season" to "Kite Season"
    )

    private val tracks = titles.mapIndexed { i, (title, artist) ->
        Track(TrackRef.yandex("$i"), title, listOf(ArtistBrief(null, artist)), null, 200_000L, null, false)
    }
    private val liked = tracks.map { it.ref.id }.toSet()
    private val saved = setOf("0", "1", "2", "5")

    private val actions = CatalogActions(
        onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> }, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private fun page(kind: BrowseKind, title: String, account: AccountId) = CatalogPage.Browse(kind, title, account)

    private fun likedState(account: AccountId = rock, list: List<Track> = tracks) = CatalogPageState(
        page = page(BrowseKind.FAVOURITES, "Liked", account), tracks = list, liked = list, isLoading = false, hearts = true,
        download = PageDownload()
    )

    private fun downloadedState(list: List<Track>) = CatalogPageState(
        page = page(BrowseKind.DOWNLOADED, "Downloaded", rock), tracks = list, isLoading = false, hearts = true
    )

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(
                    LocalArtworkTint provides tint,
                    LocalTrackMenu provides TrackMenuLauncher { _, _, _ -> }
                ) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        content()
                    }
                }
            }
        }
        settle()
    }

    private fun settle() = repeat(12) {
        compose.mainClock.advanceTimeBy(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun showPage(state: CatalogPageState, viewMode: ViewMode = ViewMode.LIST, ids: Set<String> = saved) = show {
        CatalogPageScreen(
            state, "0", true, liked, 0.dp, actions, accountTags = tags, viewMode = viewMode, downloadedTrackIds = ids
        )
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    @Test
    fun liked() { showPage(likedState()); snap("one_liked") }

    @Test
    fun likedGrid() { showPage(likedState(), ViewMode.GRID); snap("one_liked_grid") }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun likedLandscape() { showPage(likedState()); snap("one_liked_land") }

    @Test
    @Config(qualifiers = "w1760dp-h720dp-land-mdpi")
    fun likedHeadUnit() { showPage(likedState()); snap("one_liked_head") }

    @Test
    fun likedRunning() {
        showPage(likedState().copy(download = PageDownload(DownloadQueueState.RUNNING, DownloadProgressInfo(12, 312, "Coastal Road", "Lumen Lane"))))
        snap("one_liked_running")
    }

    @Test
    fun progressDialog() {
        showPage(likedState().copy(download = PageDownload(DownloadQueueState.RUNNING, DownloadProgressInfo(12, 312, "Coastal Road", "Lumen Lane"))))
        compose.onNodeWithContentDescription("Загрузка коллекции").performClick()
        settle()
        snap("one_progress")
    }

    @Test
    fun progressWaitingForItsTurn() {
        showPage(likedState().copy(download = PageDownload(DownloadQueueState.WAITING, waitingForTurn = true)))
        compose.onNodeWithContentDescription("Загрузка коллекции").performClick()
        settle()
        snap("one_progress_waiting_turn")
    }

    @Test
    fun likedNoPlus() { showPage(likedState().copy(noPlus = true)); snap("one_liked_noplus") }

    @Test
    fun likedEmpty() { showPage(likedState(list = emptyList())); snap("one_liked_empty") }

    @Test
    fun likedLoading() { showPage(likedState().copy(tracks = null, liked = null, isLoading = true)); snap("one_liked_loading") }

    @Test
    fun likedFailed() { showPage(likedState().copy(tracks = null, liked = null, isLoading = false, failed = true)); snap("one_liked_failed") }

    @Test
    fun downloaded() { showPage(downloadedState(tracks.filter { it.ref.id in saved }), ViewMode.GRID); snap("one_downloaded") }

    @Test
    fun downloadedEmpty() { showPage(downloadedState(emptyList())); snap("one_downloaded_empty") }

    @Test
    fun downloadedEmptyJellyfin() {
        showPage(
            CatalogPageState(page = page(BrowseKind.DOWNLOADED, "Downloaded", home), tracks = emptyList(), isLoading = false, serverName = "Home Media")
        )
        snap("one_downloaded_empty_jellyfin")
    }

    /** This device: nothing about downloads (no button, no badge), no heart until 5b. */
    @Test
    fun favouritesOfThisDevice() {
        showPage(CatalogPageState(page = page(BrowseKind.FAVOURITES, "Favourites", device), tracks = tracks.take(6), isLoading = false))
        snap("one_favourites_local")
    }

    /** Two users signed in on one server: only then the header says «user · server». */
    @Test
    fun favouritesOfOneOfTwoUsersOnAServer() {
        showPage(
            CatalogPageState(
                page = page(BrowseKind.FAVOURITES, "Favourites", home), tracks = tracks.take(6), isLoading = false,
                serverName = "Home Media", accountLabel = "alex · Home Media", download = PageDownload()
            ),
            ids = setOf("0", "1")
        )
        snap("one_two_users")
    }

    /** The Playlists page of a Yandex account, the context's too: «N playlists», the «+», rows (replaces the Library's own page). */
    @Test
    fun playlistsOfAYandexAccount() {
        val lists = listOf("Road trip" to 42, "Evening at home" to 28, "Discover weekly" to 30, "Long drives" to 64)
            .mapIndexed { i, (title, n) -> Playlist(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "$i"), title, n, cover = null, isPublic = false) }
        showPage(
            CatalogPageState(
                page = page(BrowseKind.PLAYLISTS, "Playlists", rock),
                browse = BrowseList(lists.map(BrowseItem::OfPlaylist), next = null), isLoading = false
            )
        )
        snap("one_playlists")
    }
}
