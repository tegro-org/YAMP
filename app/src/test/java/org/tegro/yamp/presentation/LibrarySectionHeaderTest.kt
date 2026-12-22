package org.tegro.yamp.presentation

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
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
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.local.LocalOverview
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.AccountLibrary
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.main.LibraryScreen
import org.tegro.yamp.presentation.main.SectionHeaderPlan
import org.tegro.yamp.presentation.main.sectionHeaderPlan
import org.tegro.yamp.presentation.main.components.SettingsWindow
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef

/**
 * Phase 11 step 5b, §3.6 (D116): with two or more accounts each Library section header has its own round Play and Shuffle, the
 * labelled pair at the top is gone; with one account nothing changes (D58). Through the screen the app shows
 * ([LibraryScreen] with its production parameters): the click goes to the section's own account.
 */
@RunWith(RobolectricTestRunner::class)
// NATIVE graphics: real text widths (the legacy mode measures a glyph as 1 px), so the name's room is measurable
@GraphicsMode(GraphicsMode.Mode.NATIVE)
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

    private fun show(sections: List<AccountLibrary>, tracks: List<Track> = emptyList(), accountTags: List<AccountTag> = tags) = compose.setContent {
        LibraryScreen(
            settingsWindow = SettingsWindow(), accounts = accountsUi(),
            tracks = tracks, isLoading = false, onTrackClick = {},
            onPlayAccount = { account, shuffle -> played += account to shuffle },
            onDownloadAllClick = {}, onCancelDownload = {},
            sections = sections, accountTags = accountTags, historyCount = 5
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

    // ── Narrow columns: the name always keeps its room (the head unit at 150 % holds six columns of about 170 dp) ──

    private val longNames = listOf("Alexandra Petrovna", "Boris Nikolaevich", "Home Media Server", "Garage Music Player", "This device (stick)", "Zoya's Yandex Plus")
    private val sixSections = longNames.mapIndexed { i, name ->
        AccountLibrary(
            if (i % 2 == 0) AccountId.yandex("y$i") else AccountId.jellyfin("srv$i", "u$i"), name,
            if (i % 2 == 0) "Yandex" else "Jellyfin", mapOf(LibraryRow.LIKED to 10 + i, LibraryRow.ALBUMS to 3)
        )
    }
    private val sixTags = sixSections.mapIndexed { i, s -> AccountTag(s.account.value, s.name, "PQRSTU"[i].toString(), Color(0xFF3FA88A)) }
    private fun showSix(count: Int = 6) = show(sixSections.take(count), accountTags = sixTags.take(count))

    /** The account's name: its text node is as wide as the room the layout gave it (a long name fills it, with an ellipsis). */
    private fun nameOf(i: Int) = compose.onNodeWithText(longNames[i])
    private fun badges() = compose.onAllNodesWithContentDescription("Yandex")
    private fun markShown(i: Int) = compose.onAllNodesWithText("PQRSTU"[i].toString()).fetchSemanticsNodes().isNotEmpty()

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun sixColumnsOnTheHeadUnitAt150KeepEveryName() {
        showSix()

        longNames.indices.forEach { i ->
            nameOf(i).assertIsDisplayed()
            nameOf(i).assertWidthIsAtLeast(72.dp)
            play(longNames[i]).assertIsDisplayed()
            shuffle(longNames[i]).assertIsDisplayed()
            // The least size of a button: 40 dp, whole, and the header grows no higher than that
            play(longNames[i]).assertWidthIsEqualTo(40.dp)
            shuffle(longNames[i]).assertHeightIsEqualTo(40.dp)
            assertTrue("a column this narrow has no avatar mark: $i", !markShown(i))
        }
        // The service badge went before the name was cut
        badges().assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Jellyfin").assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "w1920dp-h720dp-land-mdpi")
    fun sixColumnsOnTheHeadUnitAt100KeepTheNamesAndTheBigButtons() {
        showSix()

        longNames.indices.forEach { i ->
            nameOf(i).assertIsDisplayed()
            nameOf(i).assertWidthIsAtLeast(72.dp)
            play(longNames[i]).assertWidthIsEqualTo(56.dp)
            shuffle(longNames[i]).assertHeightIsEqualTo(56.dp)
            assertTrue("the mark stays at 100 %: $i", markShown(i))
        }
        // Three Yandex accounts: a badge each, still beside the name
        badges().assertCountEquals(3)
        compose.onAllNodesWithContentDescription("Jellyfin").assertCountEquals(3)
    }

    /** The column's width, not the window's, decides: the same wide window, a growing number of columns. */
    @Test
    @Config(qualifiers = "w1500dp-h720dp-land-mdpi")
    fun fiveColumnsOfAWideWindowKeepTheBigButtonsTheBadgeAndTheMark() {
        showSix(5)

        listOf(0, 1, 4).forEach { i -> play(longNames[i]).assertWidthIsEqualTo(56.dp); nameOf(i).assertWidthIsAtLeast(72.dp) }
        badges().assertCountEquals(3)
        assertTrue(markShown(0))
    }

    @Test
    @Config(qualifiers = "w1400dp-h720dp-land-mdpi")
    fun narrowerColumnsShrinkTheButtonsToTheMiddleSize() {
        showSix(5)

        listOf(0, 1, 4).forEach { i -> play(longNames[i]).assertWidthIsEqualTo(48.dp); nameOf(i).assertWidthIsAtLeast(72.dp) }
        badges().assertCountEquals(3)
        assertTrue(markShown(0))
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun stillNarrowerColumnsShrinkTheButtonsToTheLeastAndKeepTheBadge() {
        showSix(5)

        listOf(0, 1, 4).forEach { i -> play(longNames[i]).assertWidthIsEqualTo(40.dp); nameOf(i).assertWidthIsAtLeast(72.dp) }
        badges().assertCountEquals(3)
        assertTrue(markShown(0))
    }

    @Test
    @Config(qualifiers = "w1180dp-h720dp-land-mdpi")
    fun onlyThenTheBadgeGoesAndTheMarkStays() {
        showSix(5)

        listOf(0, 1, 4).forEach { i -> play(longNames[i]).assertWidthIsEqualTo(40.dp); nameOf(i).assertWidthIsAtLeast(72.dp) }
        badges().assertCountEquals(0)
        assertTrue("the mark outlives the badge", markShown(0))
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun fourColumnsOnAPhoneOnItsSideKeepTheNames() {
        showSix(4)

        (0..3).forEach { i ->
            nameOf(i).assertIsDisplayed()
            nameOf(i).assertWidthIsAtLeast(72.dp)
            play(longNames[i]).assertIsDisplayed()
            shuffle(longNames[i]).assertWidthIsEqualTo(40.dp)
        }
    }

    @Test
    fun aNameGetsItsRoomInThePhonePortraitToo() {
        showSix(2)

        // One column, the full width: the 44 dp buttons, the badge and the mark, nothing given up
        play(longNames[0]).assertWidthIsEqualTo(44.dp)
        nameOf(0).assertIsDisplayed()
        badges().assertCountEquals(1)
        assertTrue(markShown(0))
    }

    @Test
    fun thePlanGivesWayInOrderButtonsThenBadgeThenMarkThenTheName() {
        // A wide screen: 56, 48, 40 dp with the badge; then no badge; then no mark and tighter gaps
        assertEquals(SectionHeaderPlan(56.dp, badge = true, mark = true, gap = 8.dp), sectionHeaderPlan(300.dp, wide = true))
        assertEquals(56.dp, sectionHeaderPlan(254.dp, wide = true).button)
        assertEquals(48.dp, sectionHeaderPlan(253.dp, wide = true).button)
        assertEquals(48.dp, sectionHeaderPlan(238.dp, wide = true).button)
        assertEquals(SectionHeaderPlan(40.dp, badge = true, mark = true, gap = 8.dp), sectionHeaderPlan(237.dp, wide = true))
        assertEquals(SectionHeaderPlan(40.dp, badge = true, mark = true, gap = 8.dp), sectionHeaderPlan(222.dp, wide = true))
        assertEquals(SectionHeaderPlan(40.dp, badge = false, mark = true, gap = 8.dp), sectionHeaderPlan(221.dp, wide = true))
        assertEquals(SectionHeaderPlan(40.dp, badge = false, mark = true, gap = 8.dp), sectionHeaderPlan(200.dp, wide = true))
        assertEquals(SectionHeaderPlan(40.dp, badge = false, mark = false, gap = 6.dp), sectionHeaderPlan(199.dp, wide = true))
        // The phone: 44, then 40 dp
        assertEquals(SectionHeaderPlan(44.dp, badge = true, mark = true, gap = 8.dp), sectionHeaderPlan(230.dp, wide = false))
        assertEquals(SectionHeaderPlan(40.dp, badge = true, mark = true, gap = 8.dp), sectionHeaderPlan(229.dp, wide = false))
        // Never below 40 dp, however narrow
        assertEquals(40.dp, sectionHeaderPlan(90.dp, wide = true).button)
        assertEquals(40.dp, sectionHeaderPlan(90.dp, wide = false).button)
    }
}
