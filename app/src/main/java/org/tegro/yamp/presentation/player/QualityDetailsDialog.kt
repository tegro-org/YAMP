package org.tegro.yamp.presentation.player

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.data.network.LosslessIssue
import org.tegro.yamp.data.network.StreamOffer
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction

/** What the player streams and every variant the server offered for the track. */
@Composable
fun QualityDetailsDialog(details: PlaybackController.QualityDetails, onDismiss: () -> Unit) {
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.quality_details_title),
        content = {
            Column {
                details.playing?.let {
                    Text(stringResource(R.string.quality_details_playing, it), color = Color.White, fontSize = 15.sp)
                }
                details.offered?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.quality_details_offered, it.description(LocalResources.current)), color = HiFi.TextSecondary, fontSize = 14.sp)
                }
                details.hasPlus?.let { hasPlus ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(if (hasPlus) R.string.quality_details_plus_active else R.string.quality_details_plus_inactive),
                        color = if (hasPlus) HiFi.Success else HiFi.Warning,
                        fontSize = 14.sp
                    )
                }
            }
        },
        confirm = { HiFiDialogAction(stringResource(R.string.quality_details_ok), onDismiss) }
    )
}

internal fun StreamOffer.description(resources: Resources): String {
    val formats = listOfNotNull(selected) + variants.map {
        if (it.preview) resources.getString(R.string.quality_preview_format, it.format) else it.format
    }
    val summary = formats.joinToString(" · ")
    val reason = when (losslessIssue) {
        null -> return summary
        LosslessIssue.PREVIEW -> R.string.quality_preview_only
        LosslessIssue.PLUS_REQUIRED -> R.string.quality_plus_required
        LosslessIssue.UNAVAILABLE -> R.string.quality_no_flac
        LosslessIssue.INVALID_SIGNATURE -> R.string.quality_signature_error
        LosslessIssue.PLUS_REQUIRED_403 -> R.string.quality_plus_required_403
        LosslessIssue.FORBIDDEN -> R.string.quality_forbidden
        LosslessIssue.INVALID_ID -> R.string.quality_invalid_id
        LosslessIssue.NO_STREAM -> R.string.quality_no_stream
    }
    return resources.getString(R.string.quality_lossless_issue, summary, resources.getString(reason)).trim()
}
