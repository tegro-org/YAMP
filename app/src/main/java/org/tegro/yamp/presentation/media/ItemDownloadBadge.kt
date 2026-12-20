package org.tegro.yamp.presentation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.catalog.completeItemKey
import org.tegro.yamp.presentation.hifi.HiFi

/**
 * The complete downloaded items (folders, albums, artists, playlists) as `account|type|ref` keys (5c-1, [completeItemKey]): MainScreen
 * provides the app's set. A [State], so only the rows that read it redraw when a download completes. The default has none, so a screen
 * draws as it did before the badge; the running app never uses it.
 */
val LocalDownloadedItems = staticCompositionLocalOf<State<Set<String>>> { NoDownloadedItems }

private object NoDownloadedItems : State<Set<String>> {
    override val value: Set<String> = emptySet()
}

/**
 * Whether [account]'s item of origin [type] / [ref] is downloaded whole: its row or card shows the badge. Never for This device or a
 * page with no account (their items have no origin, so the set has none).
 */
@Composable
fun itemDownloaded(account: AccountId?, type: String, ref: MediaRef): Boolean {
    if (account == null) return false
    return completeItemKey(account.value, type, ref.value) in LocalDownloadedItems.current.value
}

/**
 * The row's trailing mark(s) (canvas `p5c-badges`): the complete-download badge, then the 5b heart of a «Favourites» row, in the one slot
 * before the chevron; an «All» row has the badge alone. Null with neither, so the row is exactly what it was. The row stays 64 dp.
 */
fun itemRowTrailing(downloaded: Boolean, onRemoveFavourite: (() -> Unit)?): (@Composable () -> Unit)? {
    if (!downloaded && onRemoveFavourite == null) return null
    return {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (downloaded) DownloadedMark()
            onRemoveFavourite?.let { FavouriteRowHeart(it) }
        }
    }
}

/** A card's overlay: the badge at the cover's top-left corner, the heart at its top-right (canvas `p5c-badges`); null with neither. */
fun itemCardOverlay(
    downloaded: Boolean,
    onRemoveFavourite: (() -> Unit)?,
    coverWidth: Dp,
    round: Boolean
): (@Composable BoxScope.() -> Unit)? {
    if (!downloaded && onRemoveFavourite == null) return null
    return {
        if (downloaded) DownloadedCardBadge(coverWidth, round)
        onRemoveFavourite?.let { FavouriteCardHeart(it, coverWidth, round) }
    }
}

/** The track rows' «downloaded» mark (18 dp, 62% white), with 8 dp either side so it sits apart from the text and the heart. */
@Composable
fun DownloadedMark() {
    Icon(
        Icons.Rounded.DownloadDone,
        contentDescription = stringResource(R.string.cd_skachan),
        tint = Color.White.copy(alpha = 0.62f),
        modifier = Modifier.padding(horizontal = 8.dp).size(18.dp)
    )
}

/**
 * The badge of a card: a 32 dp dark-scrim circle on the cover's top-left corner (8 dp in; on a round artist cover [round] moves it in by
 * 12% of the cover so it sits on the circle), the heart's mirror image. An indicator: it takes no touch.
 */
@Composable
fun BoxScope.DownloadedCardBadge(coverWidth: Dp, round: Boolean) {
    val inset = if (round) coverWidth * 0.12f else 8.dp
    Box(
        Modifier
            .align(Alignment.TopStart)
            .padding(top = inset, start = inset)
            .size(32.dp)
            .clip(CircleShape)
            .background(Color(0x9E06080E))
            .border(1.dp, HiFi.GlassBorder, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Rounded.DownloadDone,
            contentDescription = stringResource(R.string.cd_skachan),
            tint = Color.White,
            modifier = Modifier.size(18.dp)
        )
    }
}
