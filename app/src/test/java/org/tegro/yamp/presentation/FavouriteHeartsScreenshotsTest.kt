package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import org.tegro.yamp.presentation.queues.LocalQueueSwitcher
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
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
import org.tegro.yamp.R
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.catalog.ArtistPage
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.HiFiDialogDefaults
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.likes.FakeItemHearts
import org.tegro.yamp.presentation.main.OpenedPlaylist
import org.tegro.yamp.presentation.main.PlaylistScreen
import org.tegro.yamp.presentation.main.components.LocalTrackHearts
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaMenuLauncher
import org.tegro.yamp.presentation.media.MediaMenuContent
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.media.mediaMenuRows
import org.tegro.yamp.presentation.media.rememberItemFavourite
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5b step 3b: the heart in the header of an album / artist / playlist page and the favourite row of the ⋮ menus (canvas section
 * 21: `p5-album-heart`, `p5-album-menu-heart`, `p5-artist-heart-jf`, `p5-artist-menu-heart`, `p5-playlist-heart`,
 * `p5-playlist-menu-heart`, `p5-playlists-menu-heart`, `p5-fav-unsupported`). A Jellyfin account that can favourite every kind.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class FavouriteHeartsScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF3A5A78), Color(0xFF1B2D44))

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(
                    LocalArtworkTint provides tint, LocalTrackHearts provides rowHearts,
                    // The app provides the menu launcher; without it the page has no ⋮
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

    /** The track rows of a Jellyfin account that can favourite tracks (the hearts of step 3a), so the page looks as the board does. */
    private val rowHearts = object : TrackHearts {
        override fun canHeart(track: Track, account: AccountId?) = true
        override fun canHeartIn(account: AccountId?) = true
    }

    private val account = AccountId.jellyfin("srv1", "u1")
    private val server = "jellyfin@srv1"
    private val lumen = ArtistBrief(MediaRef(server, "artist", "ar1"), "Lumen Lane")
    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpen = {}, onPlay = { _, _, _, _ -> }, onPlaySection = { _, _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private val albumRef = MediaRef(server, "album", "a1")
    private val titles = listOf("Coastal Road", "Night Drive", "Sodium Lights", "Overpass", "Last Exit", "Home Before Dawn")
    private val nightDrive = Album(
        albumRef, "Night Drive", listOf(lumen), cover = null, year = 2021, trackCount = 6,
        tracks = titles.mapIndexed { i, title ->
            Track(TrackRef.of(server, "t$i"), title, listOf(lumen), AlbumBrief(albumRef, "Night Drive"), 241_000L + i * 13_000L, null, false)
        }
    )
    private val liked = setOf(nightDrive.tracks[1].id)

    private val artistRef = MediaRef(server, "artist", "ar1")
    private val artistPage = ArtistPage(
        Artist(artistRef, "Lumen Lane", null), nightDrive.tracks.take(4),
        listOf(nightDrive, Album(MediaRef(server, "album", "a4"), "Small Hours", listOf(lumen), cover = null, year = 2018, trackCount = 6))
    )

    private val playlistRef = MediaRef(server, "playlist", "p1")
    private val playlist = Playlist(playlistRef, "Road trip", 6, null, false)

    private fun hearts(kinds: Set<FavKind> = FavKind.entries.toSet(), on: Set<MediaRef> = emptySet()) = FakeItemHearts(kinds, on, only = setOf(account))

    private fun albumPage(h: FakeItemHearts) = show {
        CompositionLocalProvider(LocalItemHearts provides h) {
            CatalogPageScreen(
                CatalogPageState(CatalogPage.Album("a1", "Night Drive", account), album = nightDrive, isLoading = false, serverName = "Home Media"),
                null, false, liked, 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
            )
        }
    }

    private fun artistPage(h: FakeItemHearts) = show {
        CompositionLocalProvider(LocalItemHearts provides h) {
            CatalogPageScreen(
                CatalogPageState(CatalogPage.Artist("ar1", "Lumen Lane", account), artist = artistPage, isLoading = false, serverName = "Home Media"),
                null, false, liked, 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
            )
        }
    }

    // `p5-album-heart`: the heart left of the ⋮, filled for a favourite
    @Test
    fun albumPageHeartOn() {
        albumPage(hearts(on = setOf(albumRef)))
        snap("fav_album_heart_on")
    }

    @Test
    fun albumPageHeartOff() {
        albumPage(hearts())
        snap("fav_album_heart_off")
    }

    // `p5-fav-unsupported`: a server that cannot favourite shows no heart, none on the rows
    @Test
    fun albumPageOfAServerThatCannotFavourite() {
        show {
            CompositionLocalProvider(LocalItemHearts provides FakeItemHearts(emptySet()), LocalTrackHearts provides org.tegro.yamp.presentation.main.components.YandexOnlyHearts) {
                CatalogPageScreen(
                    CatalogPageState(CatalogPage.Album("a1", "Night Drive", account), album = nightDrive, isLoading = false, serverName = "Home Media"),
                    null, false, liked, 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
                )
            }
        }
        snap("fav_album_unsupported")
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun albumPageHeartLandscape() {
        albumPage(hearts(on = setOf(albumRef)))
        snap("fav_album_heart_land")
    }

    // `p5-artist-heart-jf`
    @Test
    fun artistPageHeartOn() {
        artistPage(hearts(on = setOf(artistRef)))
        snap("fav_artist_heart_on")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun artistPageHeartHeadUnit() {
        artistPage(hearts())
        snap("fav_head_artist_heart")
    }

    // `p5-playlist-heart`, `p5-playlist-menu-heart`
    private fun openedPlaylist(h: FakeItemHearts) = show {
        CompositionLocalProvider(LocalItemHearts provides h, LocalQueueSwitcher provides SampleQueueSwitcher(account)) {
            val favourite = rememberItemFavourite(account, FavKind.PLAYLIST, playlistRef)
            PlaylistScreen(
                opened = OpenedPlaylist(playlist, nightDrive.tracks, isLoading = false, account = account),
                currentTrackId = null, isPlaying = false, likedTrackIds = liked, downloadedTrackIds = emptySet(), contentBottom = 0.dp,
                onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {}, onRename = {}, onDelete = {},
                ops = setOf(PlaylistOp.RENAME, PlaylistOp.MOVE, PlaylistOp.SET_PUBLIC, PlaylistOp.DELETE), favourite = favourite
            )
        }
    }

    @Test
    fun playlistPageHeartOn() {
        openedPlaylist(hearts(on = setOf(playlistRef)))
        snap("fav_playlist_heart_on")
    }

    @Test
    fun playlistPageMenuWithTheFavouriteRow() {
        openedPlaylist(hearts(on = setOf(playlistRef)))
        compose.onNodeWithContentDescription(ApplicationProvider.getApplicationContext<Application>().getString(R.string.cd_playlist_menu)).performClick()
        repeat(5) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        snap("fav_playlist_menu")
    }

    /** The sheet as the menu shows it, without the modal window (as `AlbumMenuScreenshotsTest`). */
    @Composable
    private fun Sheet(target: MediaTarget, favourite: Boolean?) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(HiFiDialogDefaults.Container).padding(top = 20.dp)
            ) { MediaMenuContent(target, mediaMenuRows(target, fitsActiveQueue = true, favourite = favourite)) {} }
        }
    }

    private val albumTarget = MediaTarget.of(nightDrive, "Album", account)

    // `p5-album-menu-heart`: «Remove from favourites» after Add to playlist
    @Test
    fun albumMenuRemoveFromFavourites() {
        show { Sheet(albumTarget, favourite = true) }
        snap("fav_menu_album_remove")
    }

    // `p5-artist-menu-heart`: «Add to favourites»
    @Test
    fun artistMenuAddToFavourites() {
        show { Sheet(MediaTarget.of(Artist(artistRef, "Lumen Lane", null), "Artist", account), favourite = false) }
        snap("fav_menu_artist_add")
    }

    // `p5-playlists-menu-heart`: hold a playlist of the Favourites group
    @Test
    fun playlistRowMenuRemoveFromFavourites() {
        val target = MediaTarget.of(playlist, "Playlist · 6 tracks", account, setOf(PlaylistOp.RENAME, PlaylistOp.DELETE))
        show { Sheet(target, favourite = true) }
        snap("fav_menu_playlist_remove")
    }
}
