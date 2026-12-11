package org.tegro.yamp.presentation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import org.tegro.yamp.presentation.hifi.hifiGlass
import org.tegro.yamp.presentation.hifi.hifiPress
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

/**
 * The heart of a row in the «Favourites» group (5b step 8, decision 7; canvas `p5-group-heart-detail`): the song rows' glass circle, 36 dp,
 * filled red, before the chevron. Always filled: a row of «All» has no heart at all. A tap removes the favourite; it has its own touch
 * target (44 dp) so the row's open and hold menu stay out of it. The row keeps its 64 dp.
 */
@Composable
fun FavouriteRowHeart(onRemove: () -> Unit) {
    val description = stringResource(R.string.fav_remove)
    Box(
        Modifier
            .size(44.dp)
            .hifiPress(onRemove, pressedScale = 0.9f)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.size(36.dp).hifiGlass(CircleShape, fill = Color.White.copy(alpha = 0.06f), border = Color.White.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Favorite, contentDescription = null, tint = HiFi.Love, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * The heart of a card in the «Favourites» group (canvas `p5-group-heart-detail`): a 32 dp dark-scrim circle on the cover's top-right
 * corner (8 dp in; on a round artist cover [round] moves it in by 12% of the cover so it sits on the circle), a 48 dp touch target.
 * Drawn inside the cover's box ([BoxScope]), so it takes the cover's corner.
 */
@Composable
fun BoxScope.FavouriteCardHeart(onRemove: () -> Unit, coverWidth: Dp, round: Boolean) {
    val description = stringResource(R.string.fav_remove)
    // the 48 dp target is the circle plus 8 dp on every side
    val inset = if (round) (coverWidth * 0.12f - 8.dp).coerceAtLeast(0.dp) else 0.dp
    Box(
        Modifier
            .align(Alignment.TopEnd)
            .padding(top = inset, end = inset)
            .size(48.dp)
            .hifiPress(onRemove, pressedScale = 0.9f)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(Color(0x9E06080E)).border(1.dp, HiFi.GlassBorder, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Favorite, contentDescription = null, tint = HiFi.Love, modifier = Modifier.size(18.dp))
        }
    }
}
