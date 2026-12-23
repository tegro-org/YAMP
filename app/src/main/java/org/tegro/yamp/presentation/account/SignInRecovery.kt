package org.tegro.yamp.presentation.account

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import org.tegro.yamp.R
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind

data class SignInRecovery(val label: String?, val recognized: Boolean = false)

@Composable
internal fun SignInRecoveryDialog(request: SignInRecovery, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val message = when {
        request.label == null -> R.string.recover_yandex
        request.recognized -> R.string.recover_jellyfin_known
        else -> R.string.recover_jellyfin_unknown
    }
    HiFiAlertDialog(
        onDismissRequest = onCancel,
        title = stringResource(R.string.recover_title),
        content = { Text(stringResource(message, request.label.orEmpty()), color = HiFi.TextSecondary) },
        confirm = { HiFiDialogAction(stringResource(R.string.recover_continue), onConfirm) },
        dismiss = { HiFiDialogAction(stringResource(R.string.queue_cancel), onCancel, HiFiDialogActionKind.Quiet) }
    )
}

@Composable
internal fun SignInReminder(yandex: Boolean, jellyfin: Boolean, onYandex: () -> Unit) {
    var askedYandex by rememberSaveable { mutableStateOf(false) }
    var askedJellyfin by rememberSaveable { mutableStateOf(false) }
    var signingIn by rememberSaveable { mutableStateOf(false) }
    if (signingIn) {
        JellyfinSignInHost { signingIn = false }
        return
    }
    val askJellyfin = jellyfin && !askedJellyfin
    if (!askJellyfin && (!yandex || askedYandex)) return
    val close = { if (askJellyfin) askedJellyfin = true else askedYandex = true }
    HiFiAlertDialog(
        onDismissRequest = close,
        title = stringResource(R.string.recover_title),
        content = {
            Text(stringResource(if (askJellyfin) R.string.login_again_jellyfin else R.string.login_again_yandex), color = HiFi.TextSecondary)
        },
        confirm = {
            HiFiDialogAction(stringResource(R.string.jellyfin_sign_in), {
                close()
                if (askJellyfin) signingIn = true else onYandex()
            })
        },
        dismiss = { HiFiDialogAction(stringResource(R.string.queue_cancel), close, HiFiDialogActionKind.Quiet) }
    )
}
