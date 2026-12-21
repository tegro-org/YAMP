package org.tegro.yamp.presentation.hifi

import org.junit.Assert.assertEquals
import org.junit.Test

/** docs/phase-11-equall-accounts-v2.md §3.7: one column or two, by the window in the app's own dp (after the UI scale). */
class MenuSheetLayoutTest {

    /** A 1760×720 px head unit at 160 dpi under the app's UI scale [percent]: the window in dp is the pixels divided by the scale. */
    private fun headUnit(percent: Int) = menuSheetLayout(1760 * 100 / percent, 720 * 100 / percent)

    @Test
    fun `head unit 720 px, one column at 50 to 105 percent`() {
        assertEquals(MenuSheetLayout(1, 440), headUnit(100))
        assertEquals(MenuSheetLayout(1, 440), headUnit(105))
    }

    @Test
    fun `head unit 720 px, two columns from 110 percent`() {
        assertEquals(MenuSheetLayout(2, 640), headUnit(110))
        assertEquals(MenuSheetLayout(2, 640), headUnit(150))
        assertEquals(MenuSheetLayout(2, 640), headUnit(200))
    }

    @Test
    fun `a phone in portrait takes one column as wide as the window up to 440`() {
        assertEquals(MenuSheetLayout(1, 411), menuSheetLayout(411, 891))
        assertEquals(MenuSheetLayout(1, 360), menuSheetLayout(360, 780))
        assertEquals(MenuSheetLayout(1, 440), menuSheetLayout(500, 900))
    }

    @Test
    fun `a phone on its side is short and wide enough for two columns`() {
        assertEquals(MenuSheetLayout(2, 640), menuSheetLayout(891, 411))
        assertEquals(MenuSheetLayout(2, 640), menuSheetLayout(780, 360))
    }

    @Test
    fun `the slim split-screen pane is short and narrow, so one column that scrolls`() {
        assertEquals(MenuSheetLayout(1, 440), menuSheetLayout(600, 400))
        assertEquals(MenuSheetLayout(1, 320), menuSheetLayout(320, 400))
    }

    @Test
    fun `the limits are 680 dp of height and 640 dp of width`() {
        assertEquals(1, menuSheetLayout(1000, 680).columns)
        assertEquals(2, menuSheetLayout(1000, 679).columns)
        assertEquals(2, menuSheetLayout(640, 400).columns)
        assertEquals(1, menuSheetLayout(639, 400).columns)
    }

    @Test
    fun `an unknown window width still gives a usable column`() {
        assertEquals(MenuSheetLayout(1, 440), menuSheetLayout(0, 0))
    }

    @Test
    fun `buttons keep their own width when they fit, the longer ones share the rest`() {
        assertEquals(listOf(100, 120), fairWidths(listOf(100, 120), 300))
        // A short album name does not make a long artist name shrink
        assertEquals(listOf(300, 90), fairWidths(listOf(500, 90), 390))
        assertEquals(listOf(90, 300), fairWidths(listOf(90, 500), 390))
        // Two long ones split equally
        assertEquals(listOf(195, 195), fairWidths(listOf(500, 400), 390))
        assertEquals(listOf(390), fairWidths(listOf(500), 390))
    }
}
