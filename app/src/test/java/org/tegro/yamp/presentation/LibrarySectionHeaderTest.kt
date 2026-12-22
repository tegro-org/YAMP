package org.tegro.yamp.presentation

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.local.LocalOverview
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef

/**
 * Phase 11 step 5b, §3.6 (D116): with two or more accounts each Library section header has its own round Play and Shuffle, the
 * labelled pair at the top is gone; with one account nothing changes (D58). Through the screen the app shows
 * ([LibraryScreen] with its production parameters): the click goes to the section's own account.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h1100dp", application = Application::class)
class LibrarySectionHeaderTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private val played = mutableListOf<Pair<AccountId, Boolean>>()

    private val anna = AccountLibrary(AccountId.yandex("1"), "Anna", "Yandex", mapOf(LibraryRow.LIKED to 12, LibraryRow.ALBUMS to 40))
    private val boris = AccountLibrary(AccountId.yandex("2"), "Boris", "Yandex", mapOf(LibraryRow.LIKED to 0, LibraryRow.ALBUMS to 3))
    private val home = AccountLibrary(AccountId.jellyfin("srv", "u1"), "Home Media", "Jellyfin", mapOf(LibraryRow.LIKED to 87, LibraryRow.FOLDERS to 4))
    private val bare = AccountLibrary(AccountId.jellyfin("srv2", "u2"), "Bare", "Jellyfin", mapOf(LibraryRow.LIKED to 0))
    private val deviceWithFiles = AccountLibrary(
        AccountId.local(), "This device", "This device", mapOf(LibraryRow.ALBUMS to 9), local = LocalOverview(tracks = 120)
    )
    private val emptyDevice = deviceWithFiles.copy(local = LocalOverview(tracks = 0))

    private val tags = listOf(
        AccountTag(anna.account.value, "Anna", "A", Color(0xFFE0A050)),
        AccountTag(boris.account.value, "Boris", "B", Color(0xFF3FA88A)),
        AccountTag(home.account.value, "Home Media", "H", Color(0xFF4F8EE0)),
        AccountTag(bare.account.value, "Bare", "B", Color(0xFFA070E0)),
        AccountTag(deviceWithFiles.account.value, "This device", "D", Color(0xFF8A8A8A))
    )

    private val liked = (1..3).map { Track(TrackRef.yandex("$it"), "Liked song $it", emptyList(), album = null, durationMs = null, cover = null, explicit = false) }

    private fun show(sections: List<AccountLibrary>, tracks: List<Track> = emptyList()) = compose.setContent {
        LibraryScreen(
            settingsWindow = SettingsWindow(), accounts = accountsUi(),
            tracks = tracks, isLoading = false, onTrackClick = {},
            onPlayAccount = { account, shuffle -> played += account to shuffle },
            onDownloadAllClick = {}, onCancelDownload = {},
            sections = sections, accountTags = tags, historyCount = 5
        )
    }

    private fun play(name: String) = compose.onNodeWithContentDescription(text(R.string.library_section_play, name))
    private fun shuffle(name: String) = compose.onNodeWithContentDescription(text(R.string.library_section_shuffle, name))

    @Test
    fun twoSectionsEachHaveTheirOwnPairAndNoLabelledPairAtTheTop() {
        show(listOf(anna, home))

        play("Anna").assertIsDisplayed()
        shuffle("Anna").assertIsDisplayed()
        play("Home Media").assertIsDisplayed()
        shuffle("Home Media").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.library_listen)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.library_shuffle)).assertDoesNotExist()
    }

    @Test
    fun aClickGoesToTheSectionsOwnAccount() {
        show(listOf(anna, boris, home))

        play("Anna").performClick()
        shuffle("Home Media").performClick()
        play("Home Media").performClick()
        shuffle("Anna").performClick()

        assertEquals(
            listOf(anna.account to false, home.account to true, home.account to false, anna.account to true),
            played
        )
    }

    @Test
    @Config(qualifiers = "w411dp-h2600dp")
    fun aSectionWithNothingToPlayIsDimmedAndDoesNothing() {
        show(listOf(anna, boris, bare, emptyDevice))

        play("Anna").assertIsEnabled()
        listOf("Boris", "Bare", "This device").forEach { name ->
            play(name).assertIsNotEnabled()
            shuffle(name).assertIsNotEnabled()
            play(name).performClick()
            shuffle(name).performClick()
        }
        assertTrue("a dimmed button starts nothing: $played", played.isEmpty())
    }

    @Test
    fun thisDeviceWithFilesButNoFavouritesCanPlay() {
        show(listOf(anna, deviceWithFiles))

        play("This device").assertIsEnabled()
        shuffle("This device").assertIsEnabled()
        shuffle("This device").performClick()
        assertEquals(listOf(deviceWithFiles.account to true), played)
    }

    @Test
    fun theContentDescriptionNamesTheAccount() {
        show(listOf(anna, home))

        assertEquals("Play, Anna", text(R.string.library_section_play, "Anna"))
        assertEquals("Shuffle, Home Media", text(R.string.library_section_shuffle, "Home Media"))
        play("Anna").assertExists()
    }

    @Test
    fun oneSectionIsUnchangedTheBigLabelledPairAndTheRecentGrid() {
        show(listOf(anna), tracks = liked)

        compose.onNodeWithText(text(R.string.library_listen)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.library_shuffle)).assertIsDisplayed()
        play("Anna").assertDoesNotExist()
        shuffle("Anna").assertDoesNotExist()
        compose.onNodeWithText("Liked song 1").assertIsDisplayed()

        compose.onNodeWithText(text(R.string.library_listen)).performClick()
        compose.onNodeWithText(text(R.string.library_shuffle)).performClick()
        assertEquals(listOf(anna.account to false, anna.account to true), played)
    }

    @Test
    fun severalSectionsShowNoRecentGridOfAnyAccount() {
        show(listOf(anna, home), tracks = liked)

        compose.onNodeWithText("Liked song 1").assertDoesNotExist()
    }

    @Test
    fun theButtonsAre44DpOnThePhone() {
        show(listOf(anna, home))

        listOf(play("Anna"), shuffle("Anna"), play("Home Media"), shuffle("Home Media")).forEach {
            it.assertWidthIsEqualTo(44.dp)
            it.assertHeightIsEqualTo(44.dp)
        }
    }

    @Test
    @Config(qualifiers = "w1920dp-h720dp-land-mdpi")
    fun theButtonsAre56DpOnTheHeadUnit() {
        show(listOf(anna, boris, home))

        listOf(play("Anna"), shuffle("Boris"), play("Home Media")).forEach {
            it.assertWidthIsEqualTo(56.dp)
            it.assertHeightIsEqualTo(56.dp)
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun aPhoneOnItsSideHasOneColumnPerAccountAndNoPairInTheTitle() {
        show(listOf(anna, home))

        compose.onNodeWithText(text(R.string.library_listen)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.library_shuffle)).assertDoesNotExist()
        play("Anna").assertWidthIsEqualTo(44.dp)
        val a = play("Anna").fetchSemanticsNode().boundsInRoot
        val h = play("Home Media").fetchSemanticsNode().boundsInRoot
        assertTrue("one column each, side by side: $a $h", h.left > a.right)
        play("Home Media").performClick()
        assertEquals(listOf(home.account to false), played)
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-land-xhdpi")
    fun aNarrowColumnCutsTheLongNameNotTheButtons() {
        val long = anna.copy(name = "An account with a very long display name indeed")
        show(listOf(long, boris, home))

        listOf(play(long.name), shuffle(long.name), play("Boris"), shuffle("Home Media")).forEach {
            it.assertIsDisplayed()
            // 915 dp is a wide screen: the 56 dp targets, whole, inside the window
            it.assertWidthIsEqualTo(56.dp)
        }
        val right = shuffle(long.name).fetchSemanticsNode().boundsInRoot.right
        val second = play("Boris").fetchSemanticsNode().boundsInRoot.left
        assertTrue("the first column ends before the second starts: $right < $second", right < second)
    }
}
