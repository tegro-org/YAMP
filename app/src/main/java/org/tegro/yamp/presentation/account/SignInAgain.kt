package org.tegro.yamp.presentation.account

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.hifi.GlassPillButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind
import org.tegro.yamp.presentation.hifi.MetalPillButton

/**
 * The accounts that must sign in again (docs/credential-storage.md §5, canvas section 28) and what their two buttons do.
 * MainScreen provides it; null (a preview) is "none is locked".
 */
@Immutable
class SignInAgainUi(
    /** `AccountId.value` of the locked accounts. */
    val locked: Set<String>,
    val onSignIn: (AccountId) -> Unit,
    /** Asks first: the confirmation is the host's. */
    val onRemove: (AccountId) -> Unit
) {
    fun locks(account: AccountId): Boolean = account.value in locked
}

val LocalSignInAgain = staticCompositionLocalOf<SignInAgainUi?> { null }

/** Sign in · Remove, side by side. */
@Composable
fun SignInAgainButtons(account: AccountId, actions: SignInAgainUi, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MetalPillButton(stringResource(R.string.sign_in_action), { actions.onSignIn(account) }, height = 44.dp)
        GlassPillButton(stringResource(R.string.sign_in_remove), { actions.onRemove(account) }, height = 44.dp)
    }
}

/** What a locked account's section shows instead of Play / Shuffle and its rows (canvas `sa-library`). */
@Composable
fun SignInAgainCard(account: AccountId, actions: SignInAgainUi, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier.fillMaxWidth()
            .background(HiFi.Warning.copy(alpha = 0.08f), shape)
            .border(1.dp, HiFi.Warning.copy(alpha = 0.40f), shape)
            .padding(14.dp)
    ) {
        Text(stringResource(R.string.sign_in_again), color = HiFi.Warning, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(
            stringResource(R.string.sign_in_again_kept), color = HiFi.TextSecondary, fontSize = 13.sp, lineHeight = 18.sp,
            modifier = Modifier.padding(top = 2.dp, bottom = 10.dp)
        )
        SignInAgainButtons(account, actions)
    }
}

/** A use of a locked account was refused (canvas `sa-play`): why, and the way out. */
@Composable
fun SignInAgainDialog(name: String, onSignIn: () -> Unit, onDismiss: () -> Unit) {
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.sign_in_again_named, name),
        content = {
            Text(stringResource(R.string.sign_in_again_text), color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp, lineHeight = 20.sp)
        },
        confirm = { HiFiDialogAction(stringResource(R.string.sign_in_action), onSignIn, HiFiDialogActionKind.Primary) },
        dismiss = { HiFiDialogAction(stringResource(R.string.sign_in_cancel), onDismiss, HiFiDialogActionKind.Quiet) }
    )
}
