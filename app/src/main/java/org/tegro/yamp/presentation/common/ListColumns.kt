package org.tegro.yamp.presentation.common

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The Music library's list columns (S4, docs/music-lists-scroll-and-album-grid.md §7): rows flow in as many columns
 * as the space really takes — one on a phone in portrait, two on its side, three on the head unit.
 *
 * A row needs [RowMinWidth] (48 dp cover + 14 + about 250 of text + the chevron) and [RowGap] between columns; at
 * most [MaxRowColumns]. Beside a panel that takes a column's worth of the reader's attention — a folder's head or the
 * pinned folders — the list stops at [MaxRowColumnsBesidePanel], whatever the width, so a row keeps its text at a large
 * font. A folder level passes the width left of its head, so it gets one column fewer by itself. Pure; unit-tested.
 */
object ListColumns {
    const val RowMinWidth = 320f
    /** Beside a head or the pins a row keeps its text only with more room: two columns need 2 × 520 + the gap. */
    const val RowMinWidthBesidePanel = 520f
    const val RowGap = 20f
    const val MaxRowColumns = 3
    const val MaxRowColumnsBesidePanel = 2

    fun of(width: Dp, besidePanel: Boolean = false): Int {
        val w = width.value
        if (w <= 0f) return 1
        val min = if (besidePanel) RowMinWidthBesidePanel else RowMinWidth
        val fit = ((w + RowGap) / (min + RowGap)).toInt()
        val max = if (besidePanel) MaxRowColumnsBesidePanel else MaxRowColumns
        return fit.coerceIn(1, max)
    }
}
