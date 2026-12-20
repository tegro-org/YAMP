package org.tegro.yamp.presentation.main.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.data.download.DownloadStatus
import org.tegro.yamp.data.download.WaitReason
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiProgressBar
import org.tegro.yamp.presentation.hifi.hifiGlass
import org.tegro.yamp.presentation.hifi.hifiPress
import org.tegro.yamp.utils.russianQuantityString

/**
 * The download banner of the Library root (5c-1, canvas `p5c-banner`): one 40 dp line while files are fetched, wait or failed, nothing
 * otherwise. A tap opens the progress dialog (fetching, waiting) or Settings → Storage → Downloads (failed, where «Retry» lives).
 * [onCancel] is the notification's Cancel: everything stops after the file in progress, nothing is removed, nothing asks. [onDismiss]
 * closes a failed run's banner until the next run.
 *
 * Portrait: an icon, the text, the action at the right end and a 3 dp bar full width on the bottom edge. A side (head unit, phone on its
 * side; not drawn on the canvas) is two halves by the steering wheel ([controlsOnLeft]): the bar on the driver's half, the text and the
 * action on the other, the action at the far edge away from the driver.
 */
@Composable
fun DownloadBanner(
    status: DownloadStatus,
    controlsOnLeft: Boolean,
    landscape: Boolean,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (status is DownloadStatus.Idle) return
    val failed = status is DownloadStatus.Failed
    val text = bannerText(status)
    val shape = RoundedCornerShape(12.dp)
    val fraction = (status as? DownloadStatus.Downloading)?.fraction ?: 0f
    val surface = modifier.fillMaxWidth().height(BannerHeight).hifiGlass(shape).hifiPress(onOpen, pressedScale = 0.985f)

    val icon: @Composable () -> Unit = {
        Icon(
            if (failed) Icons.Rounded.Error else Icons.Rounded.Download, contentDescription = null,
            tint = if (failed) HiFi.Danger else HiFi.Warning, modifier = Modifier.size(18.dp)
        )
    }
    val label: @Composable RowScope.() -> Unit = {
        Text(
            text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
    val action: @Composable () -> Unit = {
        BannerAction(stringResource(if (failed) R.string.download_banner_details else R.string.download_banner_cancel), if (failed) onOpen else onCancel)
        if (failed) DismissButton(onDismiss)
    }

    if (!landscape || failed) {
        // The action sits at the far edge away from the driver: on a side with the wheel on the right that is the left edge
        val actionFirst = landscape && !controlsOnLeft
        Box(surface) {
            Row(
                Modifier.fillMaxWidth().fillMaxHeight().padding(start = if (actionFirst) 6.dp else 12.dp, end = if (actionFirst) 12.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (actionFirst) {
                    action(); label(); Spacer(Modifier.width(10.dp)); icon()
                } else {
                    icon(); Spacer(Modifier.width(10.dp)); label(); action()
                }
            }
            if (!failed) {
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.12f))) {
                    Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(HiFi.Accent))
                }
            }
        }
        return
    }

    // A side: two halves, the bar on the driver's, the text and the action on the other
    val driver: @Composable RowScope.() -> Unit = {
        Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            HiFiProgressBar(progress = { fraction }, height = 8.dp)
        }
    }
    val passenger: @Composable RowScope.() -> Unit = {
        Row(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (controlsOnLeft) {
                Spacer(Modifier.width(6.dp)); icon(); Spacer(Modifier.width(10.dp)); label(); action()
            } else {
                action(); label(); Spacer(Modifier.width(10.dp)); icon(); Spacer(Modifier.width(6.dp))
            }
        }
    }
    Row(surface, horizontalArrangement = Arrangement.Start) {
        if (controlsOnLeft) { driver(); passenger() } else { passenger(); driver() }
    }
}

private val BannerHeight = 40.dp

/** The line's words: the notification's text, or what it waits for, or how many songs failed. */
@Composable
private fun bannerText(status: DownloadStatus): String = when (status) {
    DownloadStatus.Idle -> ""
    is DownloadStatus.Downloading ->
        if (status.title.isBlank()) stringResource(R.string.download_banner_downloading_plain, status.done, status.total)
        else stringResource(R.string.download_banner_downloading, status.done, status.total, status.title)
    is DownloadStatus.Waiting -> stringResource(
        if (status.reason == WaitReason.NETWORK) R.string.download_banner_wait_network else R.string.download_banner_wait_playback
    )
    is DownloadStatus.Failed -> russianQuantityString(
        status.count, R.string.download_banner_failed_one, R.string.download_banner_failed_few, R.string.download_banner_failed_many
    )
}

/** «Cancel» / «Details»: the accent word at the banner's end, its own touch target the height of the line. */
@Composable
private fun BannerAction(text: String, onClick: () -> Unit) {
    Box(Modifier.height(BannerHeight).clip(RoundedCornerShape(10.dp)).hifiPress(onClick, pressedScale = 0.92f).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
        Text(text, color = HiFi.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** The ✕ of a failed run's banner: dismissed until the next run. */
@Composable
private fun DismissButton(onClick: () -> Unit) {
    val description = stringResource(R.string.download_banner_dismiss)
    Box(
        Modifier.size(BannerHeight).hifiPress(onClick, pressedScale = 0.9f).semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.Rounded.Close, contentDescription = null, tint = HiFi.TextSecondary, modifier = Modifier.size(18.dp))
    }
}
