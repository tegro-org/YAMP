package org.tegro.yamp.presentation.likes

import org.tegro.yamp.presentation.NoDownloadedItems
import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.catalog.ArtistPage
import org.tegro.yamp.presentation.catalog.CatalogActions
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.main.OpenedPlaylist
import org.tegro.yamp.presentation.main.PlaylistScreen
import org.tegro.yamp.presentation.media.LocalItemHearts
import org.tegro.yamp.presentation.media.MediaMenuContent
import org.tegro.yamp.presentation.media.MediaMenuRow
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.media.mediaMenuRows
import org.tegro.yamp.presentation.media.rememberItemFavourite

/**
 * docs/favourites.md §7 (step 3b): the heart in the header of an album, artist or playlist page and the favourite row of the ⋮ menus
 * follow `LocalItemHearts` (the item's own account's capability for that kind), show the account's own state, flip through it, and are
 * hidden — not disabled — where the account cannot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class ItemHeartsScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val jellyfin = AccountId.jellyfin("srv", "alex")
    private val yandex = AccountId.yandex("301")

    private val albumRef = MediaRef("jellyfin@srv", "album", "al")
    private val artistRef = MediaRef("jellyfin@srv", "artist", "ar")
    private val playlistRef = MediaRef("jellyfin@srv", "playlist", "pl")
    private val song = Track(TrackRef.of("jellyfin@srv", "t1"), "Song", emptyList(), album = null, durationMs = null, cover = null, explicit = false)
    private val album = Album(albumRef, "Record", emptyList(), cover = null, year = null, trackCount = 1, tracks = listOf(song))
    private val actions = CatalogActions(
        onSetGroupFolded = { _, _, _, _ -> }, onBack = {}, onRetry = {}, onOpen = {}, onPlay = { _, _, _, _ -> }, onPlaySection = { _, _, _, _ -> }, onToggleLike = { _, _ -> }
    )

    private val add get() = context.getString(R.string.fav_add)
    private val remove get() = context.getString(R.string.fav_remove)
    private fun heartsAdd() = compose.onAllNodesWithContentDescription(add).fetchSemanticsNodes().size
    private fun heartsRemove() = compose.onAllNodesWithContentDescription(remove).fetchSemanticsNodes().size

    private fun show(hearts: FakeItemHearts, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = true
        compose.setContent { CompositionLocalProvider(LocalItemHearts provides hearts) { content() } }
    }

    private fun albumPage(account: AccountId = jellyfin, ref: MediaRef = albumRef) = @Composable {
        CatalogPageScreen(
            CatalogPageState(CatalogPage.Album(ref.id, "Record", account), album = album.copy(ref = ref), isLoading = false),
            null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
        )
    }

    @Test
    fun anAlbumPageHasTheHeartOfItsAccountAndTheTapFlipsIt() {
        val hearts = FakeItemHearts(setOf(FavKind.ALBUM))
        show(hearts, albumPage())
        assertEquals(1, heartsAdd())
        assertEquals(0, heartsRemove())

        compose.onNodeWithContentDescription(add).performClick()
        compose.waitForIdle()
        assertEquals(listOf(Triple<AccountId?, MediaRef, FavKind>(jellyfin, albumRef, FavKind.ALBUM)), hearts.toggled)
        assertEquals("the state is the account's own set: the heart fills", 1, heartsRemove())
        assertEquals(0, heartsAdd())

        compose.onNodeWithContentDescription(remove).performClick()
        compose.waitForIdle()
        assertEquals(1, heartsAdd())
    }

    @Test
    fun anAlbumThatIsAlreadyAFavouriteShowsTheFilledHeart() {
        show(FakeItemHearts(setOf(FavKind.ALBUM), favourites = setOf(albumRef)), albumPage())
        assertEquals(1, heartsRemove())
        assertEquals(0, heartsAdd())
    }

    @Test
    fun aPageOfAnAccountThatCannotFavouriteAlbumsHasNoHeart() {
        show(FakeItemHearts(setOf(FavKind.ARTIST, FavKind.PLAYLIST)), albumPage())
        assertEquals(0, heartsAdd() + heartsRemove())
    }

    @Test
    fun theCapabilityIsTheAccountsOwnNotTheContexts() {
        // Only the Jellyfin account can; a page of another account (here Yandex) gets none
        show(FakeItemHearts(setOf(FavKind.ALBUM), only = setOf(jellyfin)), albumPage(account = yandex, ref = MediaRef("yandex", "album", "5")))
        assertEquals(0, heartsAdd() + heartsRemove())
    }

    @Test
    fun aYandexPageNamesItsOwnAccountOnHeartTap() {
        val hearts = FakeItemHearts(setOf(FavKind.ALBUM))
        val ref = MediaRef("yandex", "album", "5")
        show(hearts, albumPage(account = yandex, ref = ref))
        assertEquals(1, heartsAdd())
        compose.onNodeWithContentDescription(add).performClick()
        assertEquals(listOf(Triple<AccountId?, MediaRef, FavKind>(yandex, ref, FavKind.ALBUM)), hearts.toggled)
    }

    @Test
    fun anotherUserOfTheSameServerNeverBorrowsTheHeart() {
        show(FakeItemHearts(setOf(FavKind.ALBUM), only = setOf(jellyfin)), albumPage(account = AccountId.jellyfin("srv", "other")))
        assertEquals(0, heartsAdd() + heartsRemove())
    }

    @Test
    fun anArtistPageHasTheArtistKindsHeart() {
        val hearts = FakeItemHearts(setOf(FavKind.ARTIST))
        val artist = ArtistPage(artist = Artist(artistRef, "Lumen Lane", null), popularTracks = listOf(song), albums = emptyList())
        show(hearts) {
            CatalogPageScreen(CatalogPageState(CatalogPage.Artist("ar", "Lumen Lane", jellyfin), artist = artist, isLoading = false), null, false, emptySet(), 0.dp, actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet())
        }
        assertEquals(1, heartsAdd())
        compose.onNodeWithContentDescription(add).performClick()
        assertEquals(listOf(Triple<AccountId?, MediaRef, FavKind>(jellyfin, artistRef, FavKind.ARTIST)), hearts.toggled)
    }

    private fun playlistPage(hearts: FakeItemHearts, onShown: () -> Unit = {}) = show(hearts) {
        val favourite = rememberItemFavourite(jellyfin, FavKind.PLAYLIST, playlistRef)
        PlaylistScreen(
            opened = OpenedPlaylist(Playlist(playlistRef, "Road trip", 1, null, false), listOf(song), isLoading = false, account = jellyfin),
            currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(), downloadedTrackIds = emptySet(), contentBottom = 0.dp,
            onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {}, onRename = {}, onDelete = {}, favourite = favourite
        )
        onShown()
    }

    @Test
    fun anOpenedPlaylistHasTheHeartInItsHeaderAndTheRowInItsMenu() {
        val hearts = FakeItemHearts(setOf(FavKind.PLAYLIST), favourites = setOf(playlistRef))
        playlistPage(hearts)
        assertEquals("the header heart: a favourite, filled", 1, heartsRemove())

        compose.onNodeWithContentDescription(context.getString(R.string.cd_playlist_menu)).performClick()
        compose.waitForIdle()
        assertEquals("the menu row says Remove too", 1, compose.onAllNodesWithText(remove).fetchSemanticsNodes().size)
        compose.onNodeWithText(remove).performClick()
        compose.waitForIdle()
        assertEquals(listOf(Triple<AccountId?, MediaRef, FavKind>(jellyfin, playlistRef, FavKind.PLAYLIST)), hearts.toggled)
        assertEquals(1, heartsAdd())
    }

    @Test
    fun anOpenedPlaylistOfAnAccountThatCannotHasNeitherHeartNorRow() {
        playlistPage(FakeItemHearts(setOf(FavKind.ALBUM)))
        assertEquals(0, heartsAdd() + heartsRemove())
        compose.onNodeWithContentDescription(context.getString(R.string.cd_playlist_menu)).performClick()
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodesWithText(add).fetchSemanticsNodes().size + compose.onAllNodesWithText(remove).fetchSemanticsNodes().size)
    }

    @Test
    fun theMenuSheetShowsTheRowAndHandsItBack() {
        val target = MediaTarget(albumRef, "Record", "Album", null, isArtist = false, account = jellyfin)
        val tapped = mutableListOf<MediaMenuRow>()
        compose.setContent {
            MediaMenuContent(target, mediaMenuRows(target, fitsActiveQueue = true, favourite = true)) { tapped += it }
        }
        compose.onNodeWithText(remove).performClick()
        assertEquals(listOf(MediaMenuRow.UNFAVOURITE), tapped)
        assertEquals(0, compose.onAllNodesWithText(add).fetchSemanticsNodes().size)
    }
}
