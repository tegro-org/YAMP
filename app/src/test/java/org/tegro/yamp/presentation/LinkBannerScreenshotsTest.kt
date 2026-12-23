package org.tegro.yamp.presentation

import org.tegro.yamp.presentation.common.supportsDislikes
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
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.catalog.BrowseGroups
import org.tegro.yamp.presentation.catalog.BrowseItem
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.BrowseList
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.catalog.completeItemKey
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.main.LinkBannerState
import org.tegro.yamp.presentation.main.components.FloatingGlassBottomBar
import org.tegro.yamp.presentation.main.components.LinkBannerOverlay
import org.tegro.yamp.presentation.media.LocalDownloadedItems
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.presentation.player.FullScreenPlayer
import org.tegro.yamp.ui.theme.YandexMusicTheme
import java.util.TimeZone

/**
 * The offline-aware «no network» banner (canvas section 25, boards `p5-link-page` and `p5-link-player`, docs/link-banner-offline-aware.md): above
 * the tab bar on a page while the full player is closed, under the top row of the open full player, and no banner at all when nothing is wrong.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class LinkBannerScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))
    private val hearts = FakeItemHearts(FavKind.entries.toSet())

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).build())
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
    }

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        val items = mutableStateOf(emptySet<String>())
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint, LocalItemHearts provides hearts, LocalDownloadedItems provides items) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        content()
                    }
                }
            }
        }
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    // ── A page, the full player closed: the banner above the tab bar ──────────────
    private val jellyfin = AccountId.jellyfin("srv1", "u1")
    private val server = "jellyfin@srv1"
    private val actions = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private fun album(id: String, title: String, artist: String) =
        BrowseItem.OfAlbum(Album(MediaRef(server, "album", id), title, listOf(ArtistBrief(null, artist)), cover = null, year = null, trackCount = 6))

    private val albums = listOf(
        album("1", "Night Drive", "Lumen Lane"), album("2", "Paper Lanterns", "The Quiet Coast"), album("3", "Tidewater", "Harbor Lights"),
        album("4", "Small Hours", "North Fields"), album("5", "Glasshouse", "Static Bloom"), album("6", "Low Orbit", "Static Bloom"),
        album("7", "Field Notes", "Field Notes"), album("8", "Copper Sky", "Hollow Pines")
    )
    private val completeAlbums = setOf("1", "3", "5").map { completeItemKey(jellyfin.value, Downloads.ALBUM, "$server:album:$it") }.toSet()

    private val albumsPage = CatalogPageState(
        page = CatalogPage.Browse(BrowseKind.ALBUMS, "Albums", jellyfin),
        browse = BrowseList(albums, next = null, groups = BrowseGroups(3, albums.size - 3)),
        isLoading = false, serverName = "Home Media"
    )

    @Composable
    private fun Page(state: LinkBannerState) {
        Box(Modifier.fillMaxSize()) {
            CatalogPageScreen(albumsPage, null, false, completeAlbums, 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet())
            Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).fillMaxWidth()) {
                FloatingGlassBottomBar(currentRoute = "library", onNavigate = {}, downloadDot = false)
            }
            LinkBannerOverlay(state, playerOpen = false, onRetry = {}, onOffline = {}, onDismiss = {})
        }
    }

    @Test
    fun pageNextTrackNotAvailable() {
        show { Page(LinkBannerState.NextTrack) }
        snap("linkbanner_page_next")
    }

    @Test
    fun pageThisTrackNotAvailable() {
        show { Page(LinkBannerState.ThisTrack) }
        snap("linkbanner_page_this")
    }

    @Test
    fun pageServerSilent() {
        show { Page(LinkBannerState.Server) }
        snap("linkbanner_page_server")
    }

    /** The whole queue is on the device: nothing is wrong, no banner. */
    @Test
    fun pageFullyOfflineQueueHasNoBanner() {
        show { Page(LinkBannerState.Hidden) }
        snap("linkbanner_page_none")
    }

    @Test
    @Config(qualifiers = "ru-" + RobolectricDeviceQualifiers.Pixel7)
    fun pageNextTrackRussian() {
        show { Page(LinkBannerState.NextTrack) }
        snap("linkbanner_page_next_ru")
    }

    /** The head unit: the same two rows, centred, at most 560 dp wide. */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun pageHeadUnitIsCentredAndNarrow() {
        show { Page(LinkBannerState.NextTrack) }
        snap("linkbanner_page_head")
    }

    // ── The full player open: the banner under the top row, over the cover ────────
    private fun track(id: String, title: String, artist: String) = TrackDetailsDto(
        id = JsonPrimitive(id), title = title, artists = listOf(ArtistDto(id = JsonPrimitive("9"), name = artist)),
        albums = listOf(org.tegro.yamp.data.dto.TrackAlbumDto(id = JsonPrimitive("1"), title = "Album")), durationMs = 312_000
    )

    private val tracks = listOf(
        track("1", "Wish You Were Here", "Pink Floyd"), track("2", "Shine On You Crazy Diamond", "Pink Floyd"),
        track("3", "Comfortably Numb", "Pink Floyd")
    ).map { it.toTrack() }

    @Composable
    private fun Player(state: LinkBannerState) {
        Box(Modifier.fillMaxSize()) {
            FullScreenPlayer(
                coverNeighbours = org.tegro.yamp.presentation.player.CoverNeighbours.NONE, onSwipePrevious = {},
                account = null,
                track = tracks[0], canDislike = tracks[0].supportsDislikes, isPlaying = true, isLiked = false, progress = { 106_000L }, queue = tracks,
                onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
                onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
                sourceLabel = "Jellyfin", caption = "Queue · 1 of 3", queueName = "Night Drive"
            )
            LinkBannerOverlay(state, playerOpen = true, onRetry = {}, onOffline = {}, onDismiss = {})
        }
    }

    @Test
    fun playerNextTrackNotAvailable() {
        show { Player(LinkBannerState.NextTrack) }
        snap("linkbanner_player_next")
    }

    @Test
    fun playerThisTrackNotAvailable() {
        show { Player(LinkBannerState.ThisTrack) }
        snap("linkbanner_player_this")
    }

    @Test
    @Config(qualifiers = "ru-" + RobolectricDeviceQualifiers.Pixel7)
    fun playerNextTrackRussian() {
        show { Player(LinkBannerState.NextTrack) }
        snap("linkbanner_player_next_ru")
    }
}
