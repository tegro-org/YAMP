package org.tegro.yamp.presentation.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import org.tegro.yamp.domain.account.AccountId

/**
 * Whose covers the subtree shows (R2-10): the playing account over the whole app, a page's, a section's or a row's account
 * where they show their own. Null: no owner known, the server's first signed-in user is asked.
 */
val LocalCoverOwner = compositionLocalOf<AccountId?> { null }

/** [content] with its covers asked for as [account]'s. */
@Composable
fun CoversOf(account: AccountId?, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalCoverOwner provides account, content = content)
