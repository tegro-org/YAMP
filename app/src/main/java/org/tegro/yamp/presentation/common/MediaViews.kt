package org.tegro.yamp.presentation.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import org.tegro.yamp.R
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.presentation.catalog.Cover
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.hifiPress

/**
 * The Music library's two looks (S4, docs/music-lists-scroll-and-album-grid.md §7): a row and a card, shared by
 * Favourites, Playlists, Albums, Artists, Genres' albums and Folders — one caption style, centred, so the round
 * artist card and the square ones read the same.
 */

/** A card: cover, 6 dp, the title, 2 dp, the subtitle — one line each, centred, ellipsized. */
@Composable
fun MediaCard(
    title: String,
    subtitle: String?,
    cover: String?,
    placeholder: ImageVector,
    width: Dp,
    circle: Boolean = false,
    playing: Boolean = false,
    /** A local album whose volume is not connected (D96): dimmed, its subtitle says so. */
    dimmed: Boolean = false,
    /** Drawn art instead of a cover image (the folder browser's plates). */
    art: (@Composable () -> Unit)? = null,
    /** Drawn over the cover (its corner): the heart of a «Favourites» card. */
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    Column(
        Modifier
            .width(width)
            .graphicsLayer { alpha = if (dimmed) 0.42f else 1f }
            .hifiPress(onClick, onLongClick = onLongClick)
    ) {
        Box {
            if (art != null) art() else Cover(cover, placeholder, if (circle) CircleShape else RoundedCornerShape(16.dp), width)
            if (playing) PlayingMark()
            overlay?.invoke(this)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            title, color = Color.White, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth()
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp, lineHeight = 15.sp,
                textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** The small equalizer on the cover's corner: this card is what plays. */
@Composable
private fun BoxScope.PlayingMark() {
    Box(
        Modifier
            .align(Alignment.BottomStart)
            .padding(start = 4.dp, bottom = 4.dp)
            .size(20.dp)
            .clip(CircleShape)
            .background(Color(0xB806080E)),
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = HiFi.Accent, modifier = Modifier.size(13.dp))
    }
}

/**
 * A row: 48 dp cover, the title and its subtitle, the trailing action, a chevron; 64 dp tall. The folder pages use it
 * too (5a-3): [art] draws the folder plate instead of a cover, [match] lights the filter's hit in the title,
 * [subtitleContent] carries the pin mark or the "not connected" warning, [onPlay] is the round play action and
 * [divider] the hairline under the text block.
 */
@Composable
fun MediaRow(
    title: String,
    subtitle: String?,
    cover: String?,
    placeholder: ImageVector,
    circle: Boolean = false,
    playing: Boolean = false,
    dimmed: Boolean = false,
    chevron: Boolean = true,
    last: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    /** Drawn art instead of a cover image (the folder browser's plates). */
    art: (@Composable () -> Unit)? = null,
    /** The part of [title] to light (the folder filter's match); blank = none. */
    match: String = "",
    /** The whole subtitle line when it is more than text; replaces [subtitle]. */
    subtitleContent: (@Composable () -> Unit)? = null,
    /** An optional play action at the row's end, before the chevron. */
    onPlay: (() -> Unit)? = null,
    playLabel: String = "",
    /** A hairline under the text block (the folder lists draw it); the other lists leave the 1 dp gap empty. */
    divider: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    // One column: a caller that puts the row in a Box would draw the hairline over the row's top, not under it
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .height(64.dp)
                .graphicsLayer { alpha = if (dimmed) 0.42f else 1f }
                .hifiPress(onClick, onLongClick = onLongClick),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box {
                if (art != null) art() else Cover(cover, placeholder, if (circle) CircleShape else RoundedCornerShape(10.dp), 48.dp)
                if (playing) PlayingMark()
            }
            Spacer(Modifier.width(14.dp))
            Column(
                Modifier
                    .weight(1f)
                    .padding(end = 4.dp)
            ) {
                Text(
                    highlighted(title, match), color = if (playing) HiFi.Accent else Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (subtitleContent != null) {
                    subtitleContent()
                } else if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            trailing?.invoke()
            if (onPlay != null) {
                GlassCircleButton(onClick = onPlay, contentDescription = playLabel) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
            }
            if (chevron) {
                Icon(
                    Icons.Rounded.ChevronRight, contentDescription = null,
                    tint = Color.White.copy(alpha = 0.4f), modifier = Modifier.size(22.dp)
                )
            }
        }
        if (!last) {
            if (divider) Box(Modifier.fillMaxWidth().padding(start = 62.dp).height(1.dp).background(HiFi.Hairline))
            else Spacer(Modifier.height(1.dp))
        }
    }
}

/** [text] with [match] lit (a filter's hit); plain when [match] is blank or absent. */
private fun highlighted(text: String, match: String) = buildAnnotatedString {
    val i = if (match.isBlank()) -1 else text.indexOf(match.trim(), ignoreCase = true)
    if (i < 0) {
        append(text)
    } else {
        append(text.substring(0, i))
        withStyle(SpanStyle(color = Color.White, background = Color(0x730A6CFF))) { append(text.substring(i, i + match.trim().length)) }
        append(text.substring(i + match.trim().length))
    }
}

/**
 * The header of every library page (S4): the back circle, the title on the same line, then the subtitle under the
 * title — the account (or the server) and the count. It is the folder root's header, applied to the library pages the
 * Jellyfin group used to draw with a taller one of its own.
 */
@Composable
fun LibraryPageHeader(
    title: String,
    subtitle: String?,
    onBack: () -> Unit,
    backLabel: String,
    modifier: Modifier = Modifier,
    account: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    /** Landscape: Play / Shuffle on the title's own row, as the canvas draws them. */
    actions: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
    /** Landscape (the folder pages' header, canvas `pf-land`): back · title · account · count on one line. */
    inline: Boolean = false,
    /** The page's own side padding; 0 when the caller already pads the whole page (one padding, never two). */
    horizontalPadding: Dp = 16.dp,
    /** The folder levels' path (5a-3): takes the title's place; the title and the subtitle are not drawn. */
    breadcrumbs: (@Composable () -> Unit)? = null,
    /**
     * A filter field (5a-3). [inline]: on the title's line, left of the actions and the menu (the caller sets its
     * width); otherwise under the subtitle, full width.
     */
    filter: (@Composable () -> Unit)? = null
) {
    // the account · count line: under the title in portrait; breadcrumbs replace the title and carry none
    val hasSubline = breadcrumbs == null && (subtitle != null || account != null)
    Column(modifier.fillMaxWidth().padding(horizontal = horizontalPadding)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GlassCircleButton(onClick = onBack, contentDescription = backLabel) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null,
                    tint = Color.White, modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(if (breadcrumbs != null) 10.dp else 14.dp))
            if (breadcrumbs != null) {
                Box(Modifier.weight(1f)) { breadcrumbs() }
            } else if (inline) {
                // the title and its subtitle take the free space together, so the actions and the menu stay at the
                // page's right edge (a weighted title and a weighted spacer would split the space in half)
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title, style = HiFiType.LargeTitle.copy(fontSize = 28.sp, lineHeight = 34.sp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                    )
                    if (subtitle != null || account != null) {
                        Spacer(Modifier.width(14.dp))
                        account?.invoke()
                        if (account != null && subtitle != null) Spacer(Modifier.width(6.dp))
                        if (subtitle != null) {
                            Text(subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            } else {
                Text(
                    title, style = HiFiType.LargeTitle.copy(fontSize = 28.sp, lineHeight = 34.sp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
            }
            if (inline && filter != null) {
                Spacer(Modifier.width(12.dp))
                filter()
                if (trailing != null) Spacer(Modifier.width(8.dp))
            }
            if (actions != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
            }
            if (breadcrumbs != null && trailing != null) Spacer(Modifier.width(8.dp))
            trailing?.invoke()
        }
        if (!inline && hasSubline) {
            Row(
                Modifier.padding(start = 58.dp, top = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                account?.invoke()
                if (subtitle != null) {
                    Text(subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (!inline && filter != null) {
            Spacer(Modifier.height(14.dp))
            filter()
        }
    }
}

/** The «+» of a Playlists page's header (5a-4): the trailing slot's circle, left of a ⋮ where the page has one. */
@Composable
fun NewPlaylistButton(onClick: () -> Unit) {
    GlassCircleButton(onClick = onClick, contentDescription = stringResource(R.string.cd_playlist_new)) {
        Icon(Icons.Rounded.Add, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
    }
}

/** The hint's text for a read-only account: the capability's reason picks it, never the provider (docs/playlist-editing.md). */
@androidx.annotation.StringRes
fun playlistReadonlyHint(reason: org.tegro.yamp.domain.provider.PlaylistUnavailableReason?): Int = when (reason) {
    org.tegro.yamp.domain.provider.PlaylistUnavailableReason.NO_SUBSCRIPTION -> R.string.playlist_readonly_no_plus
    else -> R.string.playlist_readonly_hint
}

/** One line under a Playlists page's header: what the account cannot do (a server too old to edit, no Plus). */
@Composable
fun PlaylistsPageNote(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Info, contentDescription = null, tint = HiFi.TextTertiary, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, color = HiFi.TextSecondary, fontSize = 13.sp)
    }
}

/**
 * The empty Playlists page says "Tap + to create one" only where there is a «+» ([PlaylistOp.CREATE] supported); a
 * read-only page shows the hint under its header and nothing else.
 */
fun showsPlaylistsEmptyNote(empty: Boolean, ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>): Boolean =
    empty && org.tegro.yamp.domain.provider.PlaylistOp.CREATE in ops

/** "No playlists yet. Tap + to create one." — plain text under the header, like the canvas's empty Playlists page. */
@Composable
fun PlaylistsEmptyNote(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.playlists_empty), color = HiFi.TextSecondary, fontSize = 14.sp,
        modifier = modifier.fillMaxWidth().padding(top = 18.dp)
    )
}
