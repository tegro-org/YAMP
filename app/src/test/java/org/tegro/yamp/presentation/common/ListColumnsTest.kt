package org.tegro.yamp.presentation.common

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Music library's list columns (S4): the numbers the canvas draws, from the width the list really has. */
class ListColumnsTest {
    private fun of(width: Int, besidePanel: Boolean = false) = ListColumns.of(width.dp, besidePanel)

    @Test
    fun `a phone is one column, its side two, the head unit three`() {
        assertEquals(1, of(380))   // 412 dp portrait, the page's own padding
        assertEquals(2, of(883))   // 915 dp landscape
        assertEquals(2, of(928))   // 960 dp landscape (the canvas)
        assertEquals(3, of(1141))  // 1173 dp, the wide split pane
        assertEquals(3, of(1696))  // 1760 dp head unit
    }

    @Test
    fun `never more than three, never fewer than one`() {
        assertEquals(3, of(3000))
        assertEquals(1, of(200))
        assertEquals(1, of(0))
    }

    @Test
    fun `beside a head or the pins it stops at two, and only with room for two`() {
        assertEquals(2, of(1400, besidePanel = true))
        assertEquals(2, of(1696, besidePanel = true))
        assertEquals(1, of(568, besidePanel = true)) // a phone landscape folder level: the width left of the head
        assertEquals(1, of(781, besidePanel = true)) // the wide split pane's folder level: 2 × 380 is too tight
        assertEquals(1, of(888, besidePanel = true)) // a scaled head unit: the rows were squeezed
    }

    @Test
    fun `a folder level asks with the width left of its head`() {
        assertEquals(1, of(960 - 48 - 320 - 24, besidePanel = true))
        assertEquals(1, of(1173 - 32 - 320 - 24, besidePanel = true))
        assertEquals(2, of(1760 - 64 - 320 - 24, besidePanel = true))
        assertEquals(2, of(1920 - 64 - 320 - 24, besidePanel = true))
    }

    @Test
    fun `an album or artist page asks with the plain rule, its head sits above the list`() {
        assertEquals(1, of(412 - 32))        // phone portrait: unchanged
        assertEquals(2, of(960 - 48))        // phone landscape
        assertEquals(3, of(1760 - 64))       // head unit
        assertEquals(1, of(659 - 32))        // a foldable's inner display, portrait: 627 dp fits only one 320 dp row with its gap
    }

    @Test
    fun `the folders root beside its pins asks with the width left of them`() {
        assertEquals(1, of(960 - 48 - 280 - 49, besidePanel = true))   // phone landscape
        assertEquals(2, of(1760 - 64 - 280 - 49, besidePanel = true))  // head unit
    }
}
