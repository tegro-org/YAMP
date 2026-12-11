package org.tegro.yamp.presentation.media

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.tegro.yamp.R
import org.tegro.yamp.data.favourites.ItemHearts
import org.tegro.yamp.data.favourites.NoItemHearts
import kotlinx.coroutines.flow.emptyFlow
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.HiFi

/**
 * Which albums, artists and playlists have a heart (docs/favourites.md §7): MainScreen provides the app's answer, the item's own
 * account's provider (`ProviderItemHearts`). The default (previews, screenshot tests) has none, so a screen draws as it did before
 * the capability; the running app never uses it.
 */
val LocalItemHearts = staticCompositionLocalOf<ItemHearts> { NoItemHearts }

/** The heart of one album, artist or playlist: whether it is a favourite and how to flip it. */
class ItemFavourite(val on: Boolean, val toggle: () -> Unit)

/** [kind] of a menu target: null for a folder, which has no favourite. */
internal fun MediaTarget.favKind(): FavKind? = when {
    isFolder -> null
    isArtist -> FavKind.ARTIST
    isPlaylist -> FavKind.PLAYLIST
    else -> FavKind.ALBUM
}

/**
 * [ref]'s heart on a page or menu of [account] (null: the Yandex context's, for a Yandex item only — another provider's item with
 * no account has none, never the context's): null where the account cannot favourite [kind] or the item is not known yet — then
 * nothing is drawn. The state is the account's own set, collected once for the page.
 */
@Composable
fun rememberItemFavourite(account: AccountId?, kind: FavKind, ref: MediaRef?): ItemFavourite? {
    val hearts = LocalItemHearts.current
    val named = account != null || ref?.service == Provider.YANDEX
    val can = ref != null && named && hearts.canHeart(account, kind, ref)
    val ids by remember(hearts, account, kind, can) { if (can) hearts.favouriteIds(account, kind) else emptyFlow() }
        .collectAsStateWithLifecycle(emptySet())
    if (ref == null || !can) return null
    return ItemFavourite(on = ref in ids, toggle = { hearts.toggle(account, ref, kind) })
}

/** The heart in the page header, left of the ⋮ (canvas `p5-album-heart`): filled for a favourite, an outline otherwise. */
@Composable
fun FavouriteHeartButton(favourite: ItemFavourite) {
    GlassCircleButton(
        onClick = favourite.toggle,
        contentDescription = stringResource(if (favourite.on) R.string.fav_remove else R.string.fav_add)
    ) {
        Icon(
            if (favourite.on) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            contentDescription = null,
            tint = if (favourite.on) HiFi.Love else Color.White,
            modifier = Modifier.size(22.dp)
        )
    }
}
