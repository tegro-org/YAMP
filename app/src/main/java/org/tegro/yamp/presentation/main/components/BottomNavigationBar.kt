package org.tegro.yamp.presentation.main.components

import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.res.stringResource
import org.tegro.yamp.R
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.presentation.hifi.hifiSoftShadow
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiMotion

/**
 * Whether the first tab is My Wave (a Yandex account is signed in) or a plain Home (Jellyfin only, canvas
 * `wl-jf-home`): the label and icon follow. MainScreen provides it; previews and tests keep the wave.
 */
val LocalWaveTab = androidx.compose.runtime.staticCompositionLocalOf { true }

enum class MainTab(@param:androidx.annotation.StringRes val title: Int, val icon: ImageVector, val route: String) {
    HOME(R.string.tab_wave, Icons.Rounded.Waves, "home"),
    SEARCH(R.string.tab_search, Icons.Rounded.Search, "search"),
    LIBRARY(R.string.tab_music, Icons.Rounded.LibraryMusic, "library"),
    RADIO(R.string.tab_radio, Icons.Rounded.Radio, "radio"),
    /** Not a page: opens the player (the car screen is retired; its ideas live in the player's Car layout). */
    PLAYER(R.string.tab_player, Icons.Rounded.PlayCircle, "player");

    companion object {
        /** The tab a route names (a widget's "open this tab"); null for an unknown or missing one. */
        fun ofRoute(route: String?): MainTab? = entries.firstOrNull { it.route == route }
    }
}

private val BarShape = RoundedCornerShape(32.dp)
private val IndicatorShape = RoundedCornerShape(27.dp)

private fun Modifier.glassBar(): Modifier = this
    .hifiSoftShadow(BarShape, 18.dp)
    .clip(BarShape)
    .background(HiFi.BarFill)
    .border(1.dp, Color.White.copy(alpha = 0.14f), BarShape)

/**
 * The tab bar: a floating glass capsule with five tabs in the usual order. The light pill under the
 * active tab slides with a spring; the active icon is blue.
 */
@Composable
fun FloatingGlassBottomBar(
    currentRoute: String,
    onNavigate: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
    fixedTabHeight: Dp? = null,
    /** Files are being fetched or wait: the Music tab's icon wears the download dot (5c-1). */
    downloadDot: Boolean = false
) {
    val windowSize = org.tegro.yamp.utils.currentWindowSizeDp()
    val scaleFactor = if (fixedTabHeight != null) 1f else (windowSize.widthDp / 400f).coerceIn(0.9f, 1.2f)
    val tabs = MainTab.entries
    val activeIndex = tabs.indexOfFirst { it.route == currentRoute }.coerceAtLeast(0)
    val tabHeight = fixedTabHeight ?: (54.dp * scaleFactor).coerceIn(50.dp, 62.dp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .glassBar()
            .padding(5.dp)
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(tabHeight)) {
            val tabWidth = maxWidth / tabs.size
            val indicatorX by animateDpAsState(tabWidth * activeIndex, HiFiMotion.spring(), label = "tab_indicator")
            Box(
                modifier = Modifier
                    .offset { IntOffset(indicatorX.roundToPx(), 0) }
                    .width(tabWidth)
                    .height(tabHeight)
                    .clip(IndicatorShape)
                    .background(Color.White.copy(alpha = 0.13f))
            )
            Row(Modifier.fillMaxWidth().height(tabHeight)) {
                tabs.forEach { tab ->
                    TabItem(
                        tab = tab,
                        selected = tab.route == currentRoute,
                        scaleFactor = scaleFactor,
                        modifier = Modifier.weight(1f).height(tabHeight),
                        dot = downloadDot && tab == MainTab.LIBRARY,
                        onClick = { onNavigate(tab) }
                    )
                }
            }
        }
    }
}

/**
 * The landscape dock: the same tabs and the mini-player in one row along the bottom. That row is taken
 * by the mini-player anyway, so a page loses no height and gets the whole width. The tabs keep their
 * place when there is no mini-player.
 */
@Composable
fun FloatingGlassDock(
    currentRoute: String,
    onNavigate: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
    downloadDot: Boolean = false,
    player: @Composable () -> Unit
) {
    val widthDp = org.tegro.yamp.utils.currentWindowSizeDp().widthDp
    Row(
        modifier = modifier.fillMaxWidth().height(DockHeight),
        horizontalArrangement = Arrangement.spacedBy(DockGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FloatingGlassBottomBar(
            currentRoute = currentRoute,
            onNavigate = onNavigate,
            modifier = Modifier.width(dockTabsWidth(widthDp).dp),
            fixedTabHeight = DockHeight - 10.dp,
            downloadDot = downloadDot
        )
        Box(Modifier.weight(1f)) { player() }
    }
}

/**
 * Lists fade out before they reach the dock: rows showing through the tabs are hard to read at a glance.
 * With no mini-player the dock is the tabs alone, so the scrim covers only them and fades out sideways, leaving the
 * rest of the bottom edge clear ([tabsOnly]). Draws only, so touches pass through to the page.
 */
@Composable
fun DockScrim(modifier: Modifier = Modifier, tabsOnly: Boolean = false) {
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val widthDp = org.tegro.yamp.utils.currentWindowSizeDp().widthDp
    val vertical = Brush.verticalGradient(0f to Color.Transparent, 0.45f to HiFi.Scrim, 1f to HiFi.Scrim)
    if (!tabsOnly) {
        Box(modifier.fillMaxWidth().height(navigationBar + DockClearance + 36.dp).background(vertical))
        return
    }
    Box(
        modifier
            .width((dockTabsWidth(widthDp) + 16 + DockScrimFade.value.toInt()).dp)
            .height(navigationBar + DockClearance + 36.dp)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .background(vertical)
            .drawWithContent {
                drawContent()
                val fade = DockScrimFade.toPx()
                drawRect(
                    Brush.horizontalGradient(0f to Color.Black, (size.width - fade) / size.width to Color.Black, 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn
                )
            }
    )
}

private val DockScrimFade = 64.dp

/** Five roomy tabs on a head unit, tighter on a phone on its side, and never all of a very narrow window. */
internal fun dockTabsWidth(windowWidthDp: Int): Int = when {
    windowWidthDp >= 960 -> 430
    else -> minOf(330, (windowWidthDp * 0.52f).toInt())
}

/** Rows of covers on a side: the wider the screen, the more of them, so a cover stays a cover and not a poster. */
internal fun landscapeColumns(windowWidthDp: Int): Int = (windowWidthDp / 210).coerceIn(4, 6)

val DockHeight = 62.dp
val DockBottomGap = 10.dp
private val DockGap = 12.dp

/** How far a landscape page keeps its content from the bottom: the dock and some air above it. */
val DockClearance = DockHeight + DockBottomGap + 12.dp

@Composable
private fun TabItem(tab: MainTab, selected: Boolean, scaleFactor: Float, modifier: Modifier, dot: Boolean = false, onClick: () -> Unit) {
    val iconColor by animateColorAsState(
        if (selected) HiFi.Accent else Color.White.copy(alpha = 0.86f),
        HiFiMotion.standard(),
        label = "tab_icon_${tab.route}"
    )
    val iconSize: Dp = 23.dp * scaleFactor
    Box(
        modifier = modifier
            .clip(IndicatorShape)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        // With Jellyfin only there is no My Wave: the first tab is "Home"
        val plainHome = tab == MainTab.HOME && !LocalWaveTab.current
        val title = stringResource(if (plainHome) R.string.tab_home else tab.title)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box {
                Icon(imageVector = if (plainHome) Icons.Rounded.Home else tab.icon, contentDescription = title, tint = iconColor, modifier = Modifier.size(iconSize))
                if (dot) DownloadDot(Modifier.align(Alignment.TopEnd).offset(x = DotShiftX, y = DotShiftY))
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = title,
                color = if (selected) Color.White else Color.White.copy(alpha = 0.80f),
                fontSize = (10.5f * scaleFactor).sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                // The icon already announces the tab; don't read the label twice
                modifier = Modifier.clearAndSetSemantics {}
            )
        }
    }
}

private val DotShiftX = 9.dp
private val DotShiftY = (-6).dp

/**
 * The download dot (5c-1, canvas `p5c-banner`): a static 16 dp warning-yellow circle with a down arrow, ringed in the ground colour so it
 * reads on the bar; no animation (cheap on a head unit). Shown while files are being fetched or wait, never for a failed run.
 */
@Composable
internal fun DownloadDot(modifier: Modifier = Modifier) {
    val description = stringResource(R.string.download_dot_cd)
    Box(
        modifier
            .size(19.dp)
            .clip(CircleShape)
            .background(HiFi.Ground)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(16.dp).clip(CircleShape).background(HiFi.Warning), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.ArrowDownward, contentDescription = null, tint = Color(0xFF1A1204), modifier = Modifier.size(11.dp))
        }
    }
}
