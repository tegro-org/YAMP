package org.tegro.yamp.presentation.hifi

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.tegro.yamp.R
import org.tegro.yamp.presentation.account.AccountMark
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.utils.currentWindowSizeDp

/**
 * How the track menu, the album / artist menu and the playlist pickers are laid out in the window they open in
 * (docs/phase-11-equall-accounts-v2.md §3.7, decision D118; canvas section 26): one column [widthDp] wide, or two.
 * [widthDp] is in the app's own dp, after the UI scale.
 */
internal data class MenuSheetLayout(val columns: Int, val widthDp: Int)

internal const val MENU_ONE_COLUMN_DP = 440
internal const val MENU_TWO_COLUMNS_DP = 640

/** The window at least this tall holds the longest menu in one column (9 actions, header, buttons). */
internal const val MENU_ONE_COLUMN_MIN_HEIGHT_DP = 680

/**
 * The layout rule: one column, [MENU_ONE_COLUMN_DP] wide (the window's own width when it is narrower), when the window is at
 * least [MENU_ONE_COLUMN_MIN_HEIGHT_DP] tall or narrower than [MENU_TWO_COLUMNS_DP]; otherwise two columns, [MENU_TWO_COLUMNS_DP]
 * wide. The rule is the window's height, so every menu on a device looks alike; two columns also need their width, so a short
 * and narrow window (the slim split-screen pane) keeps one column and scrolls. Both sizes are in app dp (after the UI scale).
 */
internal fun menuSheetLayout(windowWidthDp: Int, windowHeightDp: Int): MenuSheetLayout =
    if (windowHeightDp >= MENU_ONE_COLUMN_MIN_HEIGHT_DP || windowWidthDp < MENU_TWO_COLUMNS_DP) {
        MenuSheetLayout(1, if (windowWidthDp > 0) minOf(MENU_ONE_COLUMN_DP, windowWidthDp) else MENU_ONE_COLUMN_DP)
    } else {
        MenuSheetLayout(2, MENU_TWO_COLUMNS_DP)
    }

/** The layout for the window the app draws in, read in the app's density (never inside a sheet's own, system-density window). */
@Composable
internal fun rememberMenuSheetLayout(): MenuSheetLayout {
    val window = currentWindowSizeDp()
    return remember(window) { menuSheetLayout(window.widthDp, window.heightDp) }
}

/**
 * The side margin of a menu row: 24 dp; the two-column list sets it to 0 and keeps the margins outside its columns, so the
 * margins are equal on both sides.
 */
internal val LocalMenuRowInset = compositionLocalOf { 24.dp }

/**
 * A modal bottom sheet in the middle of the screen (reachable from the driver's and the passenger's seat alike), with the compact
 * handle, wide as [MenuSheetLayout] says. Back closes it, or does [onBack] (the track menu's picker steps back to the actions).
 * [content] is drawn at the app's scale: a sheet is a window of its own, and Compose gives it the system's density.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MenuSheet(
    onDismiss: () -> Unit,
    onBack: (() -> Unit)? = null,
    content: @Composable ColumnScope.(MenuSheetLayout) -> Unit
) {
    val layout = rememberMenuSheetLayout()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val appDensity = LocalDensity.current
    // The sheet's frame is laid out by its own window in the system's density: its width in app dp is converted here
    val systemDensity = LocalResources.current.displayMetrics.density
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetMaxWidth = (layout.widthDp * appDensity.density / systemDensity).dp,
        containerColor = HiFiDialogDefaults.Container,
        dragHandle = { AppScale(appDensity) { HiFiDialogDefaults.SheetHandle() } },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false)
    ) {
        AppScale(appDensity) {
            BackHandler {
                if (onBack != null) onBack() else scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
            }
            Column(Modifier.fillMaxWidth()) { content(layout) }
        }
    }
}

/** A page the header opens: the artist's or the album's, drawn as a button above the list. */
internal class MenuLink(val icon: ImageVector, val label: String, val onClick: () -> Unit)

/**
 * The header of the three menus: [cover], the title, and — when there are two or more accounts — [account], the account the
 * action uses, at the right end of the title row (a label, not a selector); [subtitle] under the title; under them the
 * [links] as buttons, directly above the list. [back] steps back from the picker to the actions. Phone and head unit alike.
 */
@Composable
internal fun MenuSheetHeader(
    layout: MenuSheetLayout,
    title: String,
    account: AccountTag?,
    cover: (@Composable () -> Unit)? = null,
    subtitle: (@Composable () -> Unit)? = null,
    links: List<MenuLink> = emptyList(),
    back: (() -> Unit)? = null
) {
    // On a narrow phone the title is ellipsized first: the name takes at most 40 % of what the title row has
    val titleRowDp = layout.widthDp - 48 - (if (cover != null) 70 else 0) - (if (back != null) 40 else 0)
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = if (back != null) 12.dp else 24.dp, end = 24.dp)
        ) {
            if (back != null) {
                val backLabel = stringResource(R.string.cd_nazad)
                Box(
                    Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = backLabel, onClick = back),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = backLabel, tint = Color.White, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(4.dp))
            }
            if (cover != null) {
                cover()
                Spacer(Modifier.width(14.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 28.dp)) {
                    Text(
                        title,
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (account != null) {
                        Spacer(Modifier.width(12.dp))
                        MenuAccountLabel(account, Modifier.widthIn(max = (titleRowDp * 0.4f).dp))
                    }
                }
                subtitle?.invoke()
            }
        }
        if (links.isNotEmpty()) {
            LinkButtons(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 10.dp)) {
                links.forEach { MenuLinkButton(it) }
            }
        }
    }
}

/** The mark and the name of the account the action uses: the bigger mark and text of the head unit's account header, everywhere. */
@Composable
internal fun MenuAccountLabel(account: AccountTag, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        AccountMark(account, 26.dp)
        Spacer(Modifier.width(8.dp))
        Text(account.name, color = HiFi.TextSecondary, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A pill, 48 dp high: icon, the page's name, a chevron. */
@Composable
private fun MenuLinkButton(link: MenuLink) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier
            .height(48.dp)
            .clip(shape)
            .background(HiFi.GlassFill, shape)
            .border(1.dp, HiFi.GlassBorder, shape)
            .hifiPress(link.onClick, role = Role.Button)
            .padding(start = 14.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(link.icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            link.label,
            color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = HiFi.TextSecondary, modifier = Modifier.size(20.dp))
    }
}

/**
 * The widths the buttons get in a row of [room]: each its own, and when they do not fit together the shorter ones keep theirs and
 * the longer ones share what is left equally (so a short album name does not make a long artist name shrink).
 */
internal fun fairWidths(natural: List<Int>, room: Int): List<Int> {
    if (natural.sum() <= room) return natural
    val widths = natural.toMutableList()
    var left = room
    val open = natural.indices.sortedBy { natural[it] }.toMutableList()
    while (open.isNotEmpty()) {
        val share = left / open.size
        val shortest = open.first()
        if (natural[shortest] <= share) {
            left -= natural[shortest]
            open.removeAt(0)
        } else {
            open.forEach { widths[it] = share }
            break
        }
    }
    return widths
}

@Composable
private fun LinkButtons(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val gap = 10.dp.roundToPx()
        val height = 48.dp.roundToPx()
        val room = constraints.maxWidth - gap * (measurables.size - 1).coerceAtLeast(0)
        val widths = fairWidths(measurables.map { it.maxIntrinsicWidth(height) }, room)
        val placeables = measurables.mapIndexed { i, m -> m.measure(Constraints(minWidth = widths[i], maxWidth = widths[i], minHeight = height, maxHeight = height)) }
        // As wide as the row, so the buttons start at its left edge (a narrower result would be centred in the row)
        layout(if (constraints.hasBoundedWidth) constraints.maxWidth else placeables.sumOf { it.width } + gap * (placeables.size - 1).coerceAtLeast(0), if (placeables.isEmpty()) 0 else height) {
            var x = 0
            placeables.forEach { it.placeRelative(x, 0); x += it.width + gap }
        }
    }
}

/**
 * One ordered list of actions: a single column, or two read top to bottom (the left column takes the extra row) with equal 24 dp
 * margins at the sides. [rows] are composed lazily here, so a row that does not apply is simply not in the list.
 */
@Composable
internal fun MenuRows(layout: MenuSheetLayout, rows: List<@Composable () -> Unit>) {
    if (layout.columns < 2) {
        Column(Modifier.fillMaxWidth()) { rows.forEach { it() } }
        return
    }
    val half = (rows.size + 1) / 2
    CompositionLocalProvider(LocalMenuRowInset provides 0.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) { rows.take(half).forEach { it() } }
            Column(Modifier.weight(1f).padding(start = 12.dp)) { rows.drop(half).forEach { it() } }
        }
    }
}
