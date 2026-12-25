package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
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
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.main.OpenedPlaylist
import org.tegro.yamp.presentation.main.PlaylistScreen
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.main.components.LocalTrackMenu
import org.tegro.yamp.presentation.main.components.TrackMenuLauncher
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaMenuLauncher
import org.tegro.yamp.presentation.media.rememberItemFavourite
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5b step 4: the hearts of "This device" (canvas section 21: `p5-fav-tracks-local`, `p5-album-heart-local`, `p5-playlist-heart-local`).
 * Local tracks and a This device account that can favourite every kind; no downloaded badge and no download button, as before.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class LocalFavouriteScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF1F4A36), Color(0xFF0E241A))

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private val device = AccountId.local()
    // Several accounts are signed in: only then a page says whose it is
    private val tags = listOf(
        AccountTag(AccountId.yandex("302").value, "Rock", "R", Color(0xFFD96C8A)),
        AccountTag(AccountId.jellyfin("srv1", "u1").value, "alex", "A", Color(0xFF8E6FD8)),
        AccountTag(device.value, "This device", "T", Color(0xFF3E8F6A))
    )

    /** What the provider of This device says: a heart on every local track. */
    private val rowHearts = object : TrackHearts {
        override fun canHeart(track: Track, account: AccountId) = track.ref.provider == "local"
        override fun canHeartIn(account: AccountId) = true
        override fun canHeartByRef(track: Track) = track.ref.provider == "local"
    }

    private val actions = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private val quiet = ArtistBrief(MediaRef("local", "artist", "ar1"), "The Quiet Coast")
    private val albumRef = MediaRef("local", "album", "a1")
    private fun track(i: Int, title: String, artist: ArtistBrief = quiet) =
        Track(TrackRef.of("local", "primary/Music/$i.mp3"), title, listOf(artist), AlbumBrief(albumRef, "Paper Lanterns"), 200_000L + i * 7_000L, null, false)

    private val lantern = listOf("Paper Lanterns", "Harbour Wall", "Low Tide", "Lantern Row", "Driftwood", "Salt Air").mapIndexed { i, t -> track(i, t) }
    private val paperLanterns = Album(albumRef, "Paper Lanterns", listOf(quiet), cover = null, year = 2019, trackCount = 6, tracks = lantern)

    private val favouriteTracks = listOf(
        "Night Drive" to "Lumen Lane", "Coastal Road" to "Lumen Lane", "Paper Lanterns" to "The Quiet Coast",
        "Tidewater" to "Harbor Lights", "Sodium Lights" to "Static Bloom", "Overpass" to "Lumen Lane"
    ).mapIndexed { i, (title, artist) -> track(i + 20, title, ArtistBrief(null, artist)) }

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(
                    LocalArtworkTint provides tint, LocalTrackHearts provides rowHearts,
                    LocalMediaMenu provides MediaMenuLauncher { }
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

    // `p5-fav-tracks-local`: a heart and the ⋮ on every row, no download button, no downloaded badge
    @Test
    fun favouritesOfThisDeviceWithHearts() {
        val state = CatalogPageState(
            page = CatalogPage.Browse(BrowseKind.FAVOURITES, "Favourites", device),
            tracks = favouriteTracks, liked = favouriteTracks, isLoading = false, hearts = true
        )
        show {
            // The row's ⋮ (the app provides the menu), as the board and the page's other goldens have it
            CompositionLocalProvider(LocalTrackMenu provides TrackMenuLauncher { _, _, _ -> }) {
                CatalogPageScreen(state, null, false, favouriteTracks.map { it.id }.toSet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), accountTags = tags)
            }
        }
        snap("fav_tracks_local")
    }

    // `p5-album-heart-local`: the heart off in the header, hearts on the rows
    @Test
    fun albumPageOfThisDeviceHeartOff() {
        val hearts = FakeItemHearts(FavKind.entries.toSet(), emptySet(), only = setOf(device))
        show {
            CompositionLocalProvider(LocalItemHearts provides hearts) {
                CatalogPageScreen(
                    CatalogPageState(CatalogPage.Album("a1", "Paper Lanterns", device), album = paperLanterns, isLoading = false),
                    null, false, setOf(lantern[1].id), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), accountTags = tags
                )
            }
        }
        snap("fav_album_heart_local")
    }

    // `p5-playlist-heart-local`: the heart off (a flag on the device playlist), hearts on the rows
    @Test
    fun playlistPageOfThisDeviceHeartOff() {
        val playlistRef = MediaRef("local", "playlist", "3")
        val hearts = FakeItemHearts(FavKind.entries.toSet(), emptySet(), only = setOf(device))
        show {
            CompositionLocalProvider(LocalItemHearts provides hearts) {
                val favourite = rememberItemFavourite(device, FavKind.PLAYLIST, playlistRef)
                PlaylistScreen(
                    account = device, fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
                    opened = OpenedPlaylist(Playlist(playlistRef, "Road trip", 6, null, false), favouriteTracks, isLoading = false),
                    currentTrackId = null, isPlaying = false, likedTrackIds = setOf(favouriteTracks[0].id), downloadedTrackIds = emptySet(),
                    contentBottom = 0.dp, onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {}, onRename = {}, onDelete = {},
                    ops = PlaylistOp.entries.toSet() - PlaylistOp.SET_PUBLIC, favourite = favourite
                )
            }
        }
        snap("fav_playlist_heart_local")
    }
}
