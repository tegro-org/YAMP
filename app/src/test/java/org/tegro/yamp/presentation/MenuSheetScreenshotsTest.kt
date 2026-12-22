package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.main.components.TrackContextMenu
import org.tegro.yamp.presentation.main.components.TrackDownloadMenu
import org.tegro.yamp.presentation.media.MediaMenuSheet
import org.tegro.yamp.presentation.media.MediaPlaylistPicker
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.media.mediaMenuRows
import org.tegro.yamp.ui.theme.YandexMusicTheme
import org.tegro.yamp.utils.LocalAppWindowSize

/**
 * docs/phase-11-equall-accounts-v2.md §3.5, §3.7 (decision D118), canvas section 26 (`mn-*`): the track menu, the album menu and the
 * playlist picker in the real modal sheet, on a phone in portrait and on its side and on the 1760×720 px head unit at the app's
 * UI scale of 100 % and 150 %, with one account and with two (the account label). The head unit at 150 % is drawn as the app draws
 * it: the window is 1760×720 px, the app's density is 1.5 times the system's (MainActivity).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class MenuSheetScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF2C4FA8), Color(0xFF16254F))

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private val anna = AccountId.yandex("1001")
    private val annaTag = AccountTag(anna.value, "Anna", "A", Color(0xFF5B86DD))

    private val artistRef = MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9")
    private val albumRef = MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5")
    private val song = Track(
        TrackRef.yandex("1"), "Night Drive", listOf(ArtistBrief(artistRef, "Lumen Lane")), AlbumBrief(albumRef, "Night Drive"),
        durationMs = 215_000, cover = null, explicit = false
    )
    private val lists = listOf(
        "Road trip" to 48, "Evening" to 23, "Workout" to 61, "Calm" to 17, "Lumen Lane" to 12, "Old favourites" to 134,
        "For the kids" to 29, "Winter" to 40, "Loud" to 55, "Summer" to 33, "Acoustic" to 21, "Focus" to 58
    ).mapIndexed { i, (name, count) -> Playlist(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "u:$i"), name, count, null, isPublic = false) }

    private val album = MediaTarget(
        albumRef, "Night Drive", "Album · 2021 · 6 tracks", null, isArtist = false, account = anna,
        artistRef = artistRef, artistName = "Lumen Lane"
    )

    /** [scale]: the app's UI scale over the system's density; [windowPx]: the window the app draws in, as MainActivity measures it. */
    private fun show(scale: Float = 1f, windowPx: IntSize = IntSize.Zero, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density * scale, base.fontScale),
                LocalAppWindowSize provides windowPx
            ) {
                YandexMusicTheme {
                    CompositionLocalProvider(LocalArtworkTint provides tint) {
                        Box(Modifier.fillMaxSize()) {
                            HiFiBackdrop(tint = tint)
                            content()
                        }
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

    /** The longest track menu: wave by track (My Wave), the five Add rows, the heart, radio, Download and Remove from playlist: 9 actions. */
    @Composable
    private fun TrackMenu(tag: AccountTag?) = TrackContextMenu(
        track = song, inPlaylist = lists[0], playlists = lists, isLiked = false, startWithPlaylists = false,
        onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {},
        onOpenArtist = {}, onOpenAlbum = {}, onTrackWave = {}, waveActive = true, onStartRadio = {}, canLike = true, accountTag = tag,
        download = TrackDownloadMenu.Start
    )

    @Composable
    private fun TrackPicker(tag: AccountTag?) = TrackContextMenu(
        track = song, inPlaylist = null, playlists = lists, isLiked = false, startWithPlaylists = true,
        onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {},
        canLike = true, accountTag = tag
    )

    @Composable
    private fun AlbumMenu(tag: AccountTag?) = MediaMenuSheet(album, mediaMenuRows(album, fitsActiveQueue = true, favourite = false), tag, {}, {})

    @Composable
    private fun AlbumPicker(tag: AccountTag?) = MediaPlaylistPicker(album.title, lists, tag, onNew = {}, onPick = {}, onDismiss = {}, onBack = {})

    private fun phone(content: @Composable () -> Unit) = show(content = content)
    private fun head(percent: Int, content: @Composable () -> Unit) = show(percent / 100f, IntSize(1760, 720), content)

    // --- the track menu ---

    @Test
    fun trackMenuPhonePortrait() { phone { TrackMenu(null) }; snap("menu_track_phone") }

    @Test
    fun trackMenuPhonePortraitTwoAccounts() { phone { TrackMenu(annaTag) }; snap("menu_track_phone_2acc") }

    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun trackMenuPhoneLandscape() { phone { TrackMenu(null) }; snap("menu_track_phone_land") }

    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun trackMenuPhoneLandscapeTwoAccounts() { phone { TrackMenu(annaTag) }; snap("menu_track_phone_land_2acc") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun trackMenuHeadUnit100() { head(100) { TrackMenu(null) }; snap("menu_track_head100") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun trackMenuHeadUnit100TwoAccounts() { head(100) { TrackMenu(annaTag) }; snap("menu_track_head100_2acc") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun trackMenuHeadUnit150() { head(150) { TrackMenu(null) }; snap("menu_track_head150") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun trackMenuHeadUnit150TwoAccounts() { head(150) { TrackMenu(annaTag) }; snap("menu_track_head150_2acc") }

    // --- the album menu ---

    @Test
    fun albumMenuPhone() { phone { AlbumMenu(null) }; snap("menu_album_phone") }

    @Test
    fun albumMenuPhoneTwoAccounts() { phone { AlbumMenu(annaTag) }; snap("menu_album_phone_2acc") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun albumMenuHeadUnit150() { head(150) { AlbumMenu(null) }; snap("menu_album_head150") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun albumMenuHeadUnit150TwoAccounts() { head(150) { AlbumMenu(annaTag) }; snap("menu_album_head150_2acc") }

    // --- the playlist pickers: the track menu's (opened from the player: no back arrow; from the menu: with one) and the album's ---

    @Test
    fun trackPickerPhone() { phone { TrackPicker(null) }; snap("menu_picker_phone") }

    @Test
    fun trackPickerPhoneTwoAccounts() { phone { TrackPicker(annaTag) }; snap("menu_picker_phone_2acc") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun trackPickerHeadUnit150() { head(150) { TrackPicker(null) }; snap("menu_picker_head150") }

    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun albumPickerHeadUnit150TwoAccounts() { head(150) { AlbumPicker(annaTag) }; snap("menu_picker_album_head150_2acc") }

    @Test
    fun albumPickerPhone() { phone { AlbumPicker(null) }; snap("menu_picker_album_phone") }

    // --- behaviour ---

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun text(id: Int) = context.getString(id)

    private fun scrollRanges() = compose.onAllNodes(SemanticsMatcher("vertical scroll") { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) })
        .fetchSemanticsNodes().map { it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() }

    /** Nothing scrolls at 150 % on the head unit for the longest track menu (9 actions). */
    @Test
    @Config(qualifiers = HEAD_UNIT)
    fun theLongestTrackMenuDoesNotScrollOnTheHeadUnitAt150() {
        head(150) { TrackMenu(annaTag) }
        assertEquals(1, compose.onAllNodesWithText(text(R.string.wave_by_track)).fetchSemanticsNodes().size)
        val ranges = scrollRanges()
        assertTrue("the menu has a scroll area", ranges.isNotEmpty())
        assertTrue("the menu scrolls: $ranges", ranges.all { it == 0f })
    }

    /** The detector above sees a scroll where there is one: the same menu on a phone on its side (411 dp high) scrolls. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun theSameMenuScrollsOnAPhoneOnItsSide() {
        phone { TrackMenu(annaTag) }
        assertTrue("the menu does not scroll: ${scrollRanges()}", scrollRanges().any { it > 0f })
    }

    /** The artist and the album are buttons now: the old "Artist: …" / "Album: …" rows are gone, and each button names its page. */
    @Test
    fun artistAndAlbumAreButtonsNotRows() {
        phone { TrackMenu(null) }
        assertEquals(0, compose.onAllNodesWithText("Artist: Lumen Lane").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Album: Night Drive").fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithText("Lumen Lane").fetchSemanticsNodes().size)
        // The album's name is the title's too
        assertEquals(2, compose.onAllNodesWithText("Night Drive").fetchSemanticsNodes().size)
    }

    /** One account: no label; two: the name of the account the action uses. */
    @Test
    fun theAccountLabelShowsOnlyWithTwoAccounts() {
        phone { TrackMenu(null) }
        assertEquals(0, compose.onAllNodesWithText("Anna").fetchSemanticsNodes().size)
    }

    @Test
    fun theAccountLabelNamesTheAccount() {
        phone { TrackMenu(annaTag) }
        assertEquals(1, compose.onAllNodesWithText("Anna").fetchSemanticsNodes().size)
    }

    private fun settle() {
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Back inside the picker opened from the actions goes back to the actions (the arrow and the system's Back); it does not close the menu. */
    @Test
    fun backStepsFromThePickerToTheActionsAndDoesNotCloseTheMenu() {
        var dismissed = 0
        show {
            TrackContextMenu(
                track = song, inPlaylist = null, playlists = lists, isLiked = false, startWithPlaylists = false,
                onDismiss = { dismissed++ }, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {},
                canLike = true, accountTag = annaTag
            )
        }
        val back = text(R.string.cd_nazad)
        compose.onNodeWithContentDescription(back).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.track_context_menu_dobavit_v_pleylist)).performClick()
        settle()
        compose.onNodeWithContentDescription(back).assertExists()
        compose.onNodeWithText("Road trip").assertExists()
        // The arrow steps back
        compose.onNodeWithContentDescription(back).performClick()
        settle()
        compose.onNodeWithContentDescription(back).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.track_menu_add_to_queue)).assertExists()
        // The system's Back does the same from the picker
        compose.onNodeWithText(text(R.string.track_context_menu_dobavit_v_pleylist)).performClick()
        settle()
        compose.onNodeWithText("Road trip").assertExists()
        androidx.test.espresso.Espresso.pressBack()
        settle()
        compose.onNodeWithText("Road trip").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.track_menu_add_to_queue)).assertExists()
        assertEquals(0, dismissed)
    }

    /**
     * The album's / artist's picker (MediaMenu's "Add to playlist…") has the back arrow of the track menu's picker, and the arrow and
     * the system's Back both call onBack (MediaMenu: the menu shows again) and never onDismiss (which would close everything).
     */
    @Test
    fun theAlbumPickerStepsBackAndDoesNotClose() {
        var dismissed = 0
        var backed = 0
        show { MediaPlaylistPicker(album.title, lists, annaTag, onNew = {}, onPick = {}, onDismiss = { dismissed++ }, onBack = { backed++ }) }
        val back = text(R.string.cd_nazad)
        compose.onNodeWithText("Road trip").assertExists()
        compose.onNodeWithContentDescription(back).assertExists()
        compose.onNodeWithContentDescription(back).performClick()
        settle()
        assertEquals(1, backed)
        androidx.test.espresso.Espresso.pressBack()
        settle()
        assertEquals(2, backed)
        assertEquals(0, dismissed)
    }

    private companion object {
        const val HEAD_UNIT = "w1760dp-h720dp-land-mdpi"
        const val PHONE_LANDSCAPE = "w891dp-h411dp-land-420dpi"
    }
}
