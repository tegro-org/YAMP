package org.tegro.yamp.presentation.media

import androidx.compose.runtime.Composable
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.hifi.MenuSheet
import org.tegro.yamp.presentation.hifi.MenuSheetLayout
import org.tegro.yamp.presentation.main.components.PlaylistPickerSheetBody
import androidx.compose.ui.res.stringResource
import org.tegro.yamp.R

/**
 * "Add to playlist…" for an album or an artist's selection (canvas `am-add-to-playlist`, `mn-picker`): the music's own account's
 * playlists (D84) — Yandex's, or its Jellyfin server's — with "New playlist" on top, in the track menu's sheet and layout: the
 * account label with two or more accounts, one column or two, the list scrolls. [playlists] null: loading.
 */
@Composable
internal fun MediaPlaylistPicker(
    title: String,
    playlists: List<Playlist>?,
    /** The picker's account as a label (mark and name) with two or more accounts; null with one (D58). */
    account: AccountTag?,
    onNew: () -> Unit,
    onPick: (Playlist) -> Unit,
    onDismiss: () -> Unit,
    /** Back (the arrow, the system Back) steps back to the album's or artist's menu without closing it. */
    onBack: () -> Unit,
    /** The account can create a playlist: the «+» row. */
    canCreate: Boolean = true
) {
    MenuSheet(onDismiss = onDismiss, onBack = onBack) { layout -> MediaPlaylistPickerContent(layout, title, account, playlists, onNew, onPick, onBack, canCreate) }
}

/** The picker's content; separate so the goldens draw it. */
@Composable
internal fun MediaPlaylistPickerContent(
    layout: MenuSheetLayout,
    title: String,
    account: AccountTag?,
    playlists: List<Playlist>?,
    onNew: () -> Unit,
    onPick: (Playlist) -> Unit,
    onBack: () -> Unit,
    canCreate: Boolean = true
) {
    PlaylistPickerSheetBody(
        layout = layout,
        title = title.ifEmpty { stringResource(R.string.track_untitled) },
        account = account,
        onBack = onBack,
        canCreate = canCreate,
        onNew = onNew,
        playlists = playlists,
        onPick = onPick
    )
}
