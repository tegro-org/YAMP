package org.tegro.yamp.presentation.main.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.presentation.main.LinkBannerState

/** The widest the banner gets: on a wide screen (the head unit) it stays this wide, centred. */
private val BannerMaxWidth = 560.dp

/**
 * Where the banner floats (docs/link-banner-offline-aware.md, "Position"): above the mini player and the tab bar while the full player is
 * closed, under the status bar and the player's top row, over the upper part of the cover, while it is open — so the seek bar and the
 * controls stay free. Nothing is drawn for [LinkBannerState.Hidden].
 */
@Composable
fun BoxScope.LinkBannerOverlay(
    state: LinkBannerState,
    playerOpen: Boolean,
    onRetry: () -> Unit,
    onOffline: () -> Unit,
    onDismiss: () -> Unit
) {
    if (state == LinkBannerState.Hidden) return
    val place = if (playerOpen) {
        Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 64.dp)
    } else {
        Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 104.dp)
    }
    LinkProblemBanner(state, onRetry, onOffline, onDismiss, place)
}

/**
 * The sticky "no link" banner: the music cannot go on without a link — the playing or the next track is not available offline, or the
 * queue's own server does not answer. Row 1: the message and a ✕ (it closes the banner for this queue); row 2: retry, or play what is
 * downloaded. It never disappears by itself.
 */
@Composable
fun LinkProblemBanner(
    state: LinkBannerState,
    onRetry: () -> Unit,
    onOffline: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val message = when (state) {
        LinkBannerState.ThisTrack -> R.string.link_problem_this_track
        LinkBannerState.NextTrack -> R.string.link_problem_next_track
        LinkBannerState.Server -> R.string.link_problem_server
        LinkBannerState.Hidden -> return
    }
    val shape = RoundedCornerShape(18.dp)
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = BannerMaxWidth)
                .fillMaxWidth()
                .clip(shape)
                // Opaque: the banner floats over content (the home shelf, the cover), and a translucent red read as noise there
                .background(Color(0xF21A1A1E))
                .border(1.dp, HiFi.Danger.copy(alpha = 0.6f), shape)
                .padding(start = 14.dp, top = 4.dp, end = 4.dp, bottom = 4.dp)
        ) {
            Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                Spacer(Modifier.size(10.dp))
                Text(stringResource(message), color = Color.White, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f))
                Box(Modifier.size(44.dp).hifiPress(onDismiss), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.Close, contentDescription = stringResource(R.string.link_banner_dismiss),
                        tint = Color.White.copy(alpha = 0.66f), modifier = Modifier.size(20.dp)
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(end = 10.dp), horizontalArrangement = Arrangement.End) {
                Text(
                    stringResource(R.string.link_problem_retry), color = Color.White, fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.hifiPress(onRetry).padding(horizontal = 12.dp, vertical = 10.dp)
                )
                Text(
                    stringResource(R.string.library_downloaded), color = Color.White, fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.hifiPress(onOffline).padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }
    }
}
