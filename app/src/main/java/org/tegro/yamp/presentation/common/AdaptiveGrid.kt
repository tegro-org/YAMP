package org.tegro.yamp.presentation.common

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** How many columns fill a width and how wide each cell is. */
data class AdaptiveGridLayout(val columns: Int, val cardWidth: Dp)

/**
 * Columns that fill [width] with cards near [baseCard] and no free space at the right.
 *
 * A leftover below half a card is absorbed by stretching the cards; half a card or more becomes one more column
 * (then the cards are a little narrower). [minCard]/[maxCard] and [minColumns]/[maxColumns] bound the result; at
 * most six columns (S4: eight across the head unit was too dense at a large font).
 * Pure; unit-tested.
 */
fun adaptiveGridLayout(
    width: Dp,
    gap: Dp = 14.dp,
    baseCard: Dp = 176.dp,
    minCard: Dp = 132.dp,
    maxCard: Dp = 220.dp,
    minColumns: Int = 2,
    maxColumns: Int = 6
): AdaptiveGridLayout {
    val w = width.value
    val g = gap.value
    if (w <= 0f) return AdaptiveGridLayout(minColumns, baseCard)

    var columns = ((w + g) / (baseCard.value + g)).toInt().coerceIn(minColumns, maxColumns)
    var card = (w - (columns - 1) * g) / columns
    val leftover = w - (columns * baseCard.value + (columns - 1) * g)
    if (leftover >= baseCard.value / 2f && columns < maxColumns) {
        columns += 1
        card = (w - (columns - 1) * g) / columns
    }
    while (card > maxCard.value && columns < maxColumns) {
        columns += 1
        card = (w - (columns - 1) * g) / columns
    }
    while (card < minCard.value && columns > minColumns) {
        columns -= 1
        card = (w - (columns - 1) * g) / columns
    }
    return AdaptiveGridLayout(columns, card.coerceAtLeast(0f).dp)
}
