package org.tegro.yamp.presentation.common

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveGridTest {
    private fun layout(width: Int) = adaptiveGridLayout(width.dp, gap = 14.dp)

    @Test
    fun `every width is filled exactly`() {
        for (width in listOf(320, 360, 372, 412, 560, 650, 800, 875, 915, 1000, 1240, 1280, 1720)) {
            val l = layout(width)
            val filled = l.columns * l.cardWidth.value + (l.columns - 1) * 14f
            assertEquals("width $width", width.toFloat(), filled, 0.01f)
            assertTrue("width $width columns ${l.columns}", l.columns in 2..8)
        }
    }

    @Test
    fun `a leftover of half a card becomes a column`() {
        assertEquals(2, layout(372).columns) // leftover 6 dp
        assertEquals(4, layout(650).columns) // leftover 94 dp, base 176
        assertEquals(5, layout(875).columns) // leftover 129 dp
    }

    @Test
    fun `the card stays near the base width`() {
        for (width in listOf(320, 412, 560, 650, 915, 1240)) {
            val l = layout(width)
            assertTrue("width $width card ${l.cardWidth}", l.cardWidth.value in 132f..220f)
        }
    }
}
