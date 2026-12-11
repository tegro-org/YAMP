package org.tegro.yamp.provider.jellyfin

import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.PlaylistUnavailableReason
import org.tegro.yamp.domain.provider.gated
import org.tegro.yamp.domain.queue.MediaRef

/**
 * What a Jellyfin account may do to playlists, by the server's version (docs/playlist-editing.md, "Limits and
 * errors"): from 10.9 everything; 10.8 has no rename / visibility (`POST /Playlists/{id}` arrived in 10.9); anything
 * older, or a version nobody could read, is read-only — editing endpoints were not verified there.
 */
class JellyfinPlaylistEditor(
    private val lib: JellyfinLibrary,
    /** The account's stored server version, read at every call so a refreshed value takes effect. */
    private val serverVersion: () -> String?
) : PlaylistEdit {

    override val supports: Set<PlaylistOp> get() = opsFor(serverVersion())

    /** An old or unreadable server version is the only reason this account can be read-only. */
    override val unavailableReason: PlaylistUnavailableReason? get() =
        if (supports.isEmpty()) PlaylistUnavailableReason.SERVER_VERSION else null

    override suspend fun create(title: String, tracks: List<Track>): Outcome<Playlist> = gated(PlaylistOp.CREATE) {
        lib.createPlaylist(title, tracks.map { it.ref.id }, sendPrivate = knowsVisibility(serverVersion()))
    }

    override suspend fun add(playlist: MediaRef, tracks: List<Track>): Outcome<Int> = gated(PlaylistOp.ADD) {
        lib.addToPlaylist(playlist.id, tracks.map { it.ref.id })
    }

    override suspend fun remove(playlist: MediaRef, at: List<PlaylistSlot>): Outcome<Unit> = gated(PlaylistOp.REMOVE) {
        lib.removeFromPlaylist(playlist.id, at)
    }

    override suspend fun move(playlist: MediaRef, from: PlaylistSlot, to: Int): Outcome<Unit> = gated(PlaylistOp.MOVE) {
        lib.movePlaylistItem(playlist.id, from, to)
    }

    override suspend fun rename(playlist: MediaRef, title: String): Outcome<Unit> = gated(PlaylistOp.RENAME) {
        lib.renamePlaylist(playlist.id, title)
    }

    override suspend fun setPublic(playlist: MediaRef, public: Boolean): Outcome<Unit> = gated(PlaylistOp.SET_PUBLIC) {
        lib.setPlaylistPublic(playlist.id, public)
    }

    override suspend fun delete(playlist: MediaRef): Outcome<Unit> = gated(PlaylistOp.DELETE) {
        lib.deletePlaylist(playlist.id)
    }

    companion object {
        private val VERSION = Regex("""^\s*v?(\d+)\.(\d+)""")

        /** `major.minor` of "10.9.11" / "12.4.0-rc1"; null for anything else (blank, garbage, "10"). */
        fun parse(version: String?): Pair<Int, Int>? {
            val match = VERSION.find(version.orEmpty()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            return major to minor
        }

        internal fun atLeast(version: String?, major: Int, minor: Int): Boolean {
            val (m, n) = parse(version) ?: return false
            return m > major || (m == major && n >= minor)
        }

        /** From 10.9 a playlist can be public and the server's default is public, so a new one says "private". */
        fun knowsVisibility(version: String?): Boolean = atLeast(version, 10, 9)

        /** The gate table of docs/playlist-editing.md; an unknown version is never guessed optimistically. */
        fun opsFor(version: String?): Set<PlaylistOp> = when {
            atLeast(version, 10, 9) -> PlaylistOp.entries.toSet()
            atLeast(version, 10, 8) -> PlaylistOp.entries.toSet() - PlaylistOp.RENAME - PlaylistOp.SET_PUBLIC
            else -> emptySet()
        }
    }
}
