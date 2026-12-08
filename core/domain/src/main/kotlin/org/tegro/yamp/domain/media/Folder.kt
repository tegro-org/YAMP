package org.tegro.yamp.domain.media

import org.tegro.yamp.domain.queue.MediaRef

/**
 * A folder of a library browsed by its file tree (Phase 4b, docs/multi-source-player.md §Phase 4b). [childCount]:
 * items right inside it (folders and tracks), [trackCount]: tracks anywhere under it — null when the service didn't
 * say. [cover] is the folder's own image (or the album's, for an album folder); none → the drawn placeholder.
 * [available] false: its storage is not connected (a local folder on an absent USB stick, D96) — listed, dimmed, not
 * playable.
 */
data class Folder(
    val ref: MediaRef,
    val title: String,
    val cover: Cover?,
    val childCount: Int? = null,
    val trackCount: Int? = null,
    val available: Boolean = true
)

/**
 * The one album a folder's level holds, when every track names it: the album title and its year, for the level's
 * head. A folder of loose files from several albums has none.
 */
data class FolderAlbum(val title: String, val year: Int?)

/** One level of the tree: its subfolders in [NaturalOrder], then the loose tracks in disc / track order. */
data class FolderLevel(
    val folders: List<Folder>,
    val tracks: List<Track>,
    /** The level's one album, when all its tracks are from it; providers that cannot tell leave it null. */
    val album: FolderAlbum? = null
)
