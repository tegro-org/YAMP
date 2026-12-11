package org.tegro.yamp.presentation.main

import androidx.annotation.StringRes
import org.tegro.yamp.R
import org.tegro.yamp.domain.provider.ProviderError

/**
 * The one place a refused favourite becomes text (the domain carries kinds, never strings; canvas `p5-heart-messages`): Yandex's refusal of
 * an account without Plus keeps its text, a 403 and a server without the route have their own, anything else is "failed". A lost
 * connection never gets here: the change waits in the queue.
 */
@StringRes
internal fun favouriteRefusalMessage(error: ProviderError): Int = when (error) {
    is ProviderError.Unavailable -> R.string.playlist_msg_unavailable
    ProviderError.Forbidden -> R.string.fav_msg_forbidden
    is ProviderError.Unsupported -> R.string.fav_msg_unsupported
    else -> R.string.fav_msg_failed
}
