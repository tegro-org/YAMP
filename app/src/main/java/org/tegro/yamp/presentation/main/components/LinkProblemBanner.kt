package org.tegro.yamp.presentation.main.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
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
import org.tegro.yamp.data.player.LinkProblem
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.hifiPress

/**
 * The sticky "no link" banner (2026-12-04): the music cannot go on — the phone has no network, or the queue's own
 * server does not answer. It never disappears by itself; the user picks: retry, or play what is downloaded.
 */
@Composable
fun LinkProblemBanner(
    problem: LinkProblem,
    onRetry: () -> Unit,
    onOffline: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            // Opaque: the banner floats over content (the home shelf), and a translucent red read as noise there
            .background(Color(0xF21A1A1E))
            .border(1.dp, HiFi.Danger.copy(alpha = 0.6f), shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(if (problem.network) R.string.link_problem_server else R.string.link_problem_network),
            color = Color.White,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.link_problem_retry), color = Color.White, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.hifiPress(onRetry).padding(6.dp)
        )
        Text(
            stringResource(org.tegro.yamp.R.string.library_downloaded), color = Color.White, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.hifiPress(onOffline).padding(6.dp)
        )
    }
}
