package org.tegro.yamp.presentation

import org.tegro.yamp.R
import org.tegro.yamp.presentation.catalog.toArtistPage
import org.tegro.yamp.data.provider.yandex.toArtistParts
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.data.provider.yandex.toPlaylist
import org.tegro.yamp.presentation.main.components.landscapeColumns
import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import org.tegro.yamp.data.dto.ArtistBriefDto
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogPageScreen
import org.tegro.yamp.presentation.catalog.CatalogPageState
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.presentation.main.OpenedPlaylist
import org.tegro.yamp.presentation.main.PlaylistScreen
import org.tegro.yamp.presentation.main.components.DockBottomGap
import org.tegro.yamp.presentation.main.components.DockClearance
import org.tegro.yamp.presentation.main.components.FloatingGlassDock
import org.tegro.yamp.presentation.main.components.dockTabsWidth
import org.tegro.yamp.ui.theme.YandexMusicTheme
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * On a side the tabs and the mini-player lie along the bottom: every page must end above them, and the
 * head of a page must not reach them, on a head unit and on a phone alike.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LandscapeDockTest {
    @get:Rule
    val compose = createComposeRule()

    private val tracks = (1..30).map { TrackDetailsDto(id = JsonPrimitive("$it"), title = "Песня $it", artists = listOf(ArtistDto(name = "Группа"))) }
    private val shownTracks = tracks.map { it.toTrack() }
    private val last = "Песня 30"

    private val actions = testCatalogActions()

    private fun docked(page: @Composable () -> Unit) {
        compose.setContent {
            YandexMusicTheme {
                Box(Modifier.fillMaxSize()) {
                    page()
                    FloatingGlassDock(
                        currentRoute = "library",
                        onNavigate = {},
                        modifier = Modifier.align(Alignment.BottomCenter).testTag("dock").padding(start = 16.dp, end = 16.dp, bottom = DockBottomGap),
                        player = {}
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun artistPage() = docked {
        CatalogPageScreen(
            state = CatalogPageState(
                CatalogPage.Artist("7", "Кино", org.tegro.yamp.domain.account.AccountId.yandex("1001")),
                artist = ArtistBriefDto(ArtistDto(id = JsonPrimitive(7), name = "Кино"), tracks, emptyList()).toArtistParts().toArtistPage(),
                isLoading = false
            ),
            currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(), contentBottom = DockClearance, actions = actions, downloadedItems = NoDownloadedItems, foldedGroups = emptySet()
        )
    }

    private fun playlistPage() = docked {
        PlaylistScreen(
            opened = OpenedPlaylist(UserPlaylistDto(kind = JsonPrimitive(1003), title = "Избранное", trackCount = 30, revision = 2).toPlaylist()!!, shownTracks, isLoading = false),
            currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(), downloadedTrackIds = emptySet(),
            contentBottom = DockClearance, onBack = {}, onPlay = {}, onTrackClick = {}, onToggleLike = {}, onRetry = {},
            account = org.tegro.yamp.domain.account.AccountId.yandex("1001"), fitsActiveQueue = { _, _ -> true }, onAddToEnd = {},
            onRename = {}, onDelete = {}
        )
    }

    private fun libraryPage() = docked {
        LibraryScreen(
            settingsWindow = SettingsWindow(), accounts = accountsUi(),
            tracks = shownTracks, isLoading = false, onTrackClick = {}, onPlayAccount = { _, _ -> },
            onDownloadAllClick = {}, onCancelDownload = {},
            sections = listOf(yandexOnly(likes = shownTracks.size, playlists = 0, downloaded = 0))
        )
    }

    private fun dockTop() = compose.onNodeWithTag("dock").getUnclippedBoundsInRoot().top

    private fun assertLastRowClearsTheDock(row: String = last) {
        // As a finger would, to the very end: that is where the bottom padding counts
        repeat(30) {
            compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
            compose.waitForIdle()
        }
        val bottom = compose.onNodeWithText(row).getUnclippedBoundsInRoot().bottom
        assertTrue("$row ends at $bottom, the dock starts at ${dockTop()}", bottom <= dockTop())
    }

    private fun assertBackClearsTheDock() {
        val back = compose.onNodeWithContentDescription(testString(R.string.cd_back)).getUnclippedBoundsInRoot()
        assertTrue(back.bottom < dockTop())
    }

    private fun assertDockIsOnScreen() {
        val dock = compose.onNodeWithTag("dock").getUnclippedBoundsInRoot()
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        assertEquals(root.bottom, dock.bottom)
        assertTrue(dock.left >= root.left && dock.right <= root.right)
    }

    @Test @Config(qualifiers = HEAD_UNIT)
    fun artistOnAHeadUnit() {
        artistPage()
        assertBackClearsTheDock()
        assertDockIsOnScreen()
        assertLastRowClearsTheDock()
    }

    @Test @Config(qualifiers = OLD_HEAD_UNIT)
    fun artistOnAnOldHeadUnit() {
        artistPage()
        assertBackClearsTheDock()
        assertLastRowClearsTheDock()
    }

    @Test @Config(qualifiers = PHONE_ON_SIDE)
    fun artistOnAPhoneOnItsSide() {
        artistPage()
        assertBackClearsTheDock()
        assertDockIsOnScreen()
        assertLastRowClearsTheDock()
    }

    @Test @Config(qualifiers = HEAD_UNIT)
    fun playlistOnAHeadUnit() {
        playlistPage()
        assertBackClearsTheDock()
        assertLastRowClearsTheDock()
    }

    @Test @Config(qualifiers = OLD_HEAD_UNIT)
    fun playlistOnAnOldHeadUnit() {
        playlistPage()
        assertBackClearsTheDock()
        assertLastRowClearsTheDock()
    }

    @Test @Config(qualifiers = PHONE_ON_SIDE)
    fun playlistOnAPhoneOnItsSide() {
        playlistPage()
        assertBackClearsTheDock()
        assertLastRowClearsTheDock()
    }

    @Test @Config(qualifiers = HEAD_UNIT)
    fun libraryOnAHeadUnit() {
        libraryPage()
        // Two rows of six covers on this screen: the last of them must stay reachable
        assertLastRowClearsTheDock("Песня 12")
    }

    @Test @Config(qualifiers = PHONE_ON_SIDE)
    fun libraryOnAPhoneOnItsSide() {
        libraryPage()
        assertLastRowClearsTheDock("Песня 8")
    }

    @Test
    fun aWiderScreenTakesMoreCoversNotBiggerOnes() {
        assertEquals(4, landscapeColumns(800))
        assertEquals(4, landscapeColumns(1024))
        assertEquals(6, landscapeColumns(1280))
        assertEquals(6, landscapeColumns(1920))
    }

    @Test
    fun theTabsLeaveTheMiniPlayerRoomOnEveryWidth() {
        assertEquals(430, dockTabsWidth(1280))
        assertEquals(330, dockTabsWidth(800))
        assertEquals(330, dockTabsWidth(640))
        // A big interface scale on a small panel: the tabs give way
        assertTrue(dockTabsWidth(512) < 512 * 0.6f)
    }

    private companion object {
        const val HEAD_UNIT = "w1280dp-h720dp-land-mdpi"
        const val OLD_HEAD_UNIT = "w1024dp-h600dp-land-mdpi"
        const val PHONE_ON_SIDE = "w800dp-h360dp-land-xhdpi"
    }
}
