package org.tegro.yamp.data.download

import android.util.Log
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind

/**
 * A Jellyfin account's favourite tracks from its mirror (5b, D110 decision 3), as the keep rule reads them: no network, and failing
 * closed. A mirror never read from the server (an offline first start, a failed read) or a storage error is [LikesRead.Unreadable],
 * never "no favourites": nothing is let go on the strength of it. The ids are the Jellyfin item ids a download is keyed by.
 */
suspend fun FavouriteStore.favouriteTrackLikes(account: AccountId): LikesRead = try {
    if (!isLoaded(account.value, FavKind.TRACK)) LikesRead.Unreadable
    else LikesRead.Ok(mirrored(account.value, FavKind.TRACK).mapTo(HashSet()) { it.id })
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
    Log.w("MirrorLikes", "The favourites of ${account.value} cannot be read: nothing they may hold is let go", e)
    LikesRead.Unreadable
}
