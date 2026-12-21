package org.tegro.yamp.presentation.media

import androidx.compose.runtime.staticCompositionLocalOf
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.artistAppearances
import org.tegro.yamp.domain.provider.artistReleases
import org.tegro.yamp.domain.provider.artistTracks
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.service

/**
 * An album or an artist the actions menu is about (tasks/todo.md "Album / artist actions", canvas `am-*`): from a
 * long press wherever they are listed, or the ⋮ of their page. Its account is that surface's (5a-5, D115).
 */
data class MediaTarget(
    val ref: MediaRef,
    val title: String,
    /** "Album · Мельница · 2009" — what the sheet's header shows under the title. */
    val subtitle: String,
    val cover: String?,
    val isArtist: Boolean,
    /**
     * Whose item it is: the page or list it was held on (5a-5), a folder's (Phase 4b: its pin is kept there), a search
     * result's. Its tracks load, play and go to playlists there.
     */
    val account: org.tegro.yamp.domain.account.AccountId,
    /** A folder pinned to the top of its level (the menu offers Unpin). */
    val pinned: Boolean = false,
    /** An album's artist for "Open artist": the first listed artist with a page, as the subtitle links it. */
    val artistRef: MediaRef? = null,
    val artistName: String? = null,
    /** A playlist row's menu (5a-4): the playlist it is about; [account] is the page's account, [playlistOps] what it can do. */
    val playlist: org.tegro.yamp.domain.media.Playlist? = null,
    val playlistOps: Set<PlaylistOp> = emptySet()
) {
    val provider: Provider? get() = ref.service

    val isPlaylist: Boolean get() = playlist != null

    /** A folder of the file tree (Phase 4b): Shuffle and Pin join its menu. */
    val isFolder: Boolean get() = ref.kind == KIND_FOLDER

    companion object {
        fun of(album: Album, albumWord: String, account: org.tegro.yamp.domain.account.AccountId): MediaTarget {
            val artist = album.artists.firstOrNull { it.ref != null && it.name.isNotBlank() }
            return MediaTarget(
                ref = album.ref,
                title = album.title,
                subtitle = listOfNotNull(albumWord, album.artists.firstOrNull()?.name?.ifEmpty { null }, album.year?.toString())
                    .joinToString(" · "),
                cover = album.cover?.key,
                isArtist = false,
                account = account,
                artistRef = artist?.ref,
                artistName = artist?.name
            )
        }

        fun of(artist: Artist, artistWord: String, account: org.tegro.yamp.domain.account.AccountId): MediaTarget =
            MediaTarget(artist.ref, artist.name, artistWord, artist.cover?.key, isArtist = true, account = account)

        /** A folder of [account]'s tree; [subtitle] = "Folder · 97 tracks". */
        fun of(folder: org.tegro.yamp.domain.media.Folder, subtitle: String, account: org.tegro.yamp.domain.account.AccountId, pinned: Boolean): MediaTarget =
            MediaTarget(folder.ref, folder.title, subtitle, folder.cover?.key, isArtist = false, account = account, pinned = pinned)

        /** A playlist of [account]'s page; [subtitle] = "Playlist · 42 tracks"; [ops] = what that account's capability supports. */
        fun of(playlist: org.tegro.yamp.domain.media.Playlist, subtitle: String, account: org.tegro.yamp.domain.account.AccountId, ops: Set<PlaylistOp>): MediaTarget =
            MediaTarget(
                playlist.ref, playlist.title, subtitle, playlist.cover?.key, isArtist = false, account = account,
                playlist = playlist, playlistOps = ops
            )

        const val KIND_FOLDER = "folder"
    }
}

/** Opens the album / artist menu. MainScreen provides it; where none is (previews, tests) a long press does nothing. */
fun interface MediaMenuLauncher {
    fun open(target: MediaTarget)
}

val LocalMediaMenu = staticCompositionLocalOf<MediaMenuLauncher?> { null }

/** What a menu row does with the album's or artist's tracks. */
enum class MediaAction { PLAY_NOW, SHUFFLE, PLAY_NEXT, ADD_TO_END, ADD_TO_QUEUE, ADD_TO_PLAYLIST, DOWNLOAD }

/** The menu's rows, in order (canvas `AmMenu`). Pure; unit-tested. */
enum class MediaMenuRow {
    OPEN_ARTIST, PLAY_NOW, SHUFFLE, PLAY_NEXT, ADD_TO_END, ADD_TO_QUEUE, ADD_TO_PLAYLIST, START_RADIO, PIN, UNPIN,

    /** 5b: «Add to favourites» / «Remove from favourites» for an album, artist or playlist (boards `p5-album-menu-heart`…); the same words for every provider. */
    FAVOURITE, UNFAVOURITE,

    /** 5a-6: «Download»; the item's progress with its Cancel; «Remove download» (boards `p5-dl-*`). */
    DOWNLOAD, DOWNLOAD_ACTIVE, REMOVE_DOWNLOAD,
    RENAME, DELETE
}

/**
 * What the item's menu says about its download (docs/downloads.md, "Holding and removing", the Cancel table): nothing for
 * This device; «Download» when this account has no download of it; «Downloading 12 of 40» / «Waiting for its turn» with Cancel
 * while songs are fetched or wait, with «Remove download» beside it once the first run has ended; «Remove download» otherwise.
 */
data class ItemDownloadMenu(
    val start: Boolean = false,
    val active: org.tegro.yamp.data.download.ItemState? = null,
    val remove: Boolean = false
) {
    companion object {
        val Hidden = ItemDownloadMenu()
    }
}

/** The origin type an item menu's target is downloaded as. */
fun MediaTarget.downloadType(): String = when {
    isArtist -> org.tegro.yamp.data.cache.Downloads.ARTIST
    isFolder -> org.tegro.yamp.data.cache.Downloads.FOLDER
    isPlaylist -> org.tegro.yamp.data.cache.Downloads.PLAYLIST
    else -> org.tegro.yamp.data.cache.Downloads.ALBUM
}

/** [target]'s download menu for [account] from the items [states]: its own account's origin only. */
fun itemDownloadMenu(
    target: MediaTarget,
    account: org.tegro.yamp.domain.account.AccountId,
    states: List<org.tegro.yamp.data.download.ItemState>
): ItemDownloadMenu {
    // This device has nothing about downloads: its files are on the device already
    if (account.provider == Provider.LOCAL || target.provider == Provider.LOCAL) return ItemDownloadMenu.Hidden
    val type = target.downloadType()
    val state = states.firstOrNull { it.origin.account == account.value && it.origin.type == type && it.origin.itemRef == target.ref.value }
        ?: return ItemDownloadMenu(start = true)
    return if (state.active) ItemDownloadMenu(active = state, remove = state.firstRunEnded) else ItemDownloadMenu(remove = true)
}

/**
 * The rows for [target]: "Play next" and "Add to end" only when the active queue can take its tracks (D84) — else
 * "Add to queue…" offers its own account's queues; "Add to playlist…" its own account's playlists; "Start radio" only for Yandex (`album:` / `artist:` stations,
 * Jellyfin's Instant Mix is Phase 6). One order, all «Add…» rows together (§3.7). An album whose artist has a page gets OPEN_ARTIST first:
 * the header's artist button, not a row.
 */
fun mediaMenuRows(
    target: MediaTarget,
    fitsActiveQueue: Boolean,
    /** The target's own account can take tracks into a playlist (its capability's ADD); the default is the old rule. */
    canAddToPlaylist: Boolean = target.provider != Provider.LOCAL,
    /** The item's download rows (5a-6); hidden by default (This device, previews). */
    download: ItemDownloadMenu = ItemDownloadMenu.Hidden,
    /**
     * The favourite row (5b): null = the item's account cannot favourite this kind (the row is hidden, never disabled); true = it is a
     * favourite («Remove from favourites»); false = it is not («Add to favourites»). Never offered for a folder.
     */
    favourite: Boolean? = null
): List<MediaMenuRow> = buildList {
    fun favouriteRow() {
        if (favourite != null && !target.isFolder) add(if (favourite) MediaMenuRow.UNFAVOURITE else MediaMenuRow.FAVOURITE)
    }
    fun downloadRows() {
        if (download.start) add(MediaMenuRow.DOWNLOAD)
        if (download.active != null) add(MediaMenuRow.DOWNLOAD_ACTIVE)
        if (download.remove) add(MediaMenuRow.REMOVE_DOWNLOAD)
    }
    if (target.isPlaylist) {
        // A playlist's row menu (canvas `p5-pl-menu`, `p5-dl-menu-playlist`): the queue actions, Download, then what its account supports
        add(MediaMenuRow.PLAY_NOW)
        if (fitsActiveQueue) {
            add(MediaMenuRow.PLAY_NEXT)
            add(MediaMenuRow.ADD_TO_END)
        }
        add(MediaMenuRow.ADD_TO_QUEUE)
        favouriteRow()
        downloadRows()
        if (PlaylistOp.RENAME in target.playlistOps) add(MediaMenuRow.RENAME)
        if (PlaylistOp.DELETE in target.playlistOps) add(MediaMenuRow.DELETE)
        return@buildList
    }
    // OPEN_ARTIST is drawn as the header's artist button, not as a row (§3.7); it stays first in the list
    if (!target.isArtist && target.artistRef != null) add(MediaMenuRow.OPEN_ARTIST)
    add(MediaMenuRow.PLAY_NOW)
    // A folder (canvas `pf-menu`): the album menu's rows plus Shuffle
    if (target.isFolder) add(MediaMenuRow.SHUFFLE)
    if (fitsActiveQueue) {
        add(MediaMenuRow.PLAY_NEXT)
        add(MediaMenuRow.ADD_TO_END)
    }
    add(MediaMenuRow.ADD_TO_QUEUE)
    // The account's own playlists, whichever provider (D84, 5a-4): shown when its capability can add
    if (canAddToPlaylist) add(MediaMenuRow.ADD_TO_PLAYLIST)
    favouriteRow()
    if (target.provider == Provider.YANDEX) add(MediaMenuRow.START_RADIO)
    downloadRows()
    // Pin / Unpin last
    if (target.isFolder) add(if (target.pinned) MediaMenuRow.UNPIN else MediaMenuRow.PIN)
}

/**
 * The car's album menu (canvas `ca-menu-*`): the phone menu's rows, but "Add to playlist…" only for Yandex (the car
 * has no Jellyfin playlist picker; board `ca-menu-jf-r`). Pure; unit-tested.
 */
/** "Add the artist": every album in release order, or the popular tracks. */
enum class ArtistChoice { ALBUMS, POPULAR }

/** What the artist dialog shows for each choice. */
data class ArtistCounts(
    val albums: Int,
    /** All tracks on those albums: an upper bound, only the ones crediting the artist are taken. */
    val albumTracks: Int,
    /** The artist's own albums, singles and compilations together, when they are taken too. */
    val releases: Int,
    val releaseTracks: Int,
    val popular: Int,
    /** Other artists' releases taken too, counted apart from the tracks. */
    val appearances: Int,
    /** The artist has singles, compilations or appearances: the switch shows only then. */
    val hasExtras: Boolean
)

/** The dialog's numbers: only what is known without loading the releases (see [artistReleases], [artistTracks]). */
fun artistCounts(page: ArtistPage): ArtistCounts {
    val appearances = artistAppearances(page).mapTo(HashSet()) { it.ref }
    val albums = artistReleases(page, withExtras = false)
    val releases = artistReleases(page, withExtras = true).filter { it.ref !in appearances }
    fun tracksOf(list: List<Album>) = list.sumOf { it.trackCount }
    return ArtistCounts(
        albums = albums.size,
        albumTracks = tracksOf(albums),
        releases = releases.size,
        releaseTracks = tracksOf(releases),
        popular = page.popularTracks.size,
        appearances = appearances.size,
        hasExtras = releases.size > albums.size || appearances.isNotEmpty()
    )
}
