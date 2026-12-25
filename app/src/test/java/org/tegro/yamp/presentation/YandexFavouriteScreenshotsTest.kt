package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.R
import org.tegro.yamp.data.favourites.ItemHearts
import org.tegro.yamp.data.favourites.TrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.catalog.ArtistPage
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
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.presentation.media.LocalMediaMenu
import org.tegro.yamp.presentation.media.MediaMenuLauncher
import org.tegro.yamp.presentation.media.rememberItemFavourite
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Phase 5b step 5: the hearts of a Yandex account's artist page (canvas `p5-artist-heart`: the heart in the header, off) and of an
 * opened playlist that is another user's (liked: the heart on, nothing to edit), and the rule that a playlist you own has no heart.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class YandexFavouriteScreenshotsTest {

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

    /** A Yandex account's track hearts, as in the app. */
    private val rowHearts = object : TrackHearts {
        override fun canHeart(track: Track, account: AccountId) = true
        override fun canHeartIn(account: AccountId) = true
        override fun canHeartByRef(track: Track) = true
    }

    private val account = AccountId.yandex("1001")
    private val kino = ArtistBrief(MediaRef("yandex", "artist", "7"), "Кино")
    private val albumRef = MediaRef("yandex", "album", "2")
    private val titles = listOf("Группа крови", "Закрой за мной дверь", "Звезда по имени Солнце", "Кукушка", "Дальше действовать будем мы")
    private val album = Album(
        albumRef, "Группа крови", listOf(kino), cover = null, year = 1988, trackCount = 5,
        tracks = titles.mapIndexed { i, title ->
            Track(TrackRef.yandex("${i + 1}"), title, listOf(kino), AlbumBrief(albumRef, "Группа крови"), 241_000L + i * 13_000L, null, false)
        }
    )
    private val liked = setOf(album.tracks[0].id)
    private val actions = testCatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onPlay = { _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private val artistRef = MediaRef("yandex", "artist", "7")
    private val artistPage = ArtistPage(
        Artist(artistRef, "Кино", null), album.tracks,
        listOf(album, Album(MediaRef("yandex", "album", "3"), "Звезда по имени Солнце", listOf(kino), cover = null, year = 1989, trackCount = 9))
    )

    /** The account mark under a page's title (5a-5), as the existing artist golden has it. */
    private val pageTags = org.tegro.yamp.presentation.account.accountTags(
        listOf(org.tegro.yamp.domain.model.UserAccount(uid = "1001", login = "anna", displayName = "Anna", token = "t"))
    )

    private fun hearts(on: Set<MediaRef> = emptySet()) = FakeItemHearts(FavKind.entries.toSet(), on, only = setOf(account))

    // `p5-artist-heart`: the heart of a Yandex artist page, off, left of the ⋮
    @Test
    fun yandexArtistPageHeartOff() {
        show {
            CompositionLocalProvider(LocalItemHearts provides hearts()) {
                CatalogPageScreen(
                    CatalogPageState(CatalogPage.Artist("7", "Кино", account), artist = artistPage, isLoading = false),
                    null, false, liked, 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet(), accountTags = pageTags
                )
            }
        }
        snap("fav_artist_heart_yandex")
    }

    private val likedPlaylistRef = MediaRef("yandex", "playlist", "999:1003")
    private val likedPlaylist = Playlist(likedPlaylistRef, "Road trip", 5, null, false)

    // An opened playlist of another user, liked: the heart on, nothing to edit (`p5-playlist-heart`, Yandex)
    @Test
    fun likedPlaylistPageHeartOn() {
        show {
            CompositionLocalProvider(LocalItemHearts provides hearts(on = setOf(likedPlaylistRef))) {
                val favourite = rememberItemFavourite(account, FavKind.PLAYLIST, likedPlaylistRef)
                PlaylistScreen(
                    account = account, fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
                    opened = OpenedPlaylist(likedPlaylist, album.tracks, isLoading = false),
                    currentTrackId = null, isPlaying = false, likedTrackIds = liked, downloadedTrackIds = emptySet(), contentBottom = 0.dp,
                    onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {}, onRename = {}, onDelete = {},
                    ops = emptySet(), favourite = favourite
                )
            }
        }
        snap("fav_playlist_heart_liked_yandex")
    }

    /** Hearts as the Yandex provider decides them: an album or an artist always, a playlist unless the account owns it. */
    private class YandexRuleHearts(private val owner: String) : ItemHearts {
        val flipped = mutableListOf<MediaRef>()
        override fun canHeart(account: AccountId, kind: FavKind) = true
        override fun canHeart(account: AccountId, kind: FavKind, item: MediaRef) =
            kind != FavKind.PLAYLIST || item.id.substringBefore(':') != owner
        override fun favouriteIds(account: AccountId, kind: FavKind): Flow<Set<MediaRef>> = emptyFlow()
        override fun toggle(account: AccountId, item: MediaRef, kind: FavKind) {
            flipped += item
        }
        override fun remove(account: AccountId, item: MediaRef, kind: FavKind) {
            flipped += item
        }
    }

    private fun playlistWith(hearts: ItemHearts, ref: MediaRef) = show {
        CompositionLocalProvider(LocalItemHearts provides hearts) {
            val favourite = rememberItemFavourite(account, FavKind.PLAYLIST, ref)
            PlaylistScreen(
                account = account, fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
                opened = OpenedPlaylist(Playlist(ref, "Mine", 5, null, false), album.tracks, isLoading = false),
                currentTrackId = null, isPlaying = false, likedTrackIds = liked, downloadedTrackIds = emptySet(), contentBottom = 0.dp,
                onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {}, onRename = {}, onDelete = {},
                ops = emptySet(), favourite = favourite
            )
        }
    }

    @Test
    fun aPlaylistTheAccountOwnsHasNoHeartInItsHeaderAndAnotherUsersHasOne() {
        val add = ApplicationProvider.getApplicationContext<Application>().getString(R.string.fav_add)
        playlistWith(YandexRuleHearts(owner = "1001"), MediaRef("yandex", "playlist", "1001:1003"))
        compose.onNodeWithContentDescription(add).assertDoesNotExist()
    }

    @Test
    fun aPlaylistOfAnotherUserHasAHeartThatFlips() {
        val add = ApplicationProvider.getApplicationContext<Application>().getString(R.string.fav_add)
        val hearts = YandexRuleHearts(owner = "1001")
        playlistWith(hearts, likedPlaylistRef)
        compose.onNodeWithContentDescription(add).assertIsDisplayed().performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(listOf(likedPlaylistRef), hearts.flipped)
    }
}
