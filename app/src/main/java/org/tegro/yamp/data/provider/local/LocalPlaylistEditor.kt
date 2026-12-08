package org.tegro.yamp.data.provider.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.gated
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.provider.local.LocalRefs
import kotlin.coroutines.cancellation.CancellationException

/**
 * Editing the playlists of "This device" (docs/playlist-editing.md): everything but [PlaylistOp.SET_PUBLIC] — a list on
 * the device is private by nature. Only local tracks can be in them; a track of another provider is dropped. Removing
 * and moving go by position and are checked against the stored list ([ProviderError.Conflict] when it changed). It
 * never touches the network, so it works offline. A write ticks [LocalLibrary.version] (the provider's `changes`).
 * [toPlaylist] makes the domain playlist of a stored one (the provider's reads).
 */
class LocalPlaylistEditor(
    private val playlists: LocalPlaylists,
    private val index: LocalLibrary,
    private val toPlaylist: (IndexSnapshot, StoredPlaylist) -> Playlist
) : PlaylistEdit {

    override val supports: Set<PlaylistOp> = PlaylistOp.entries.toSet() - PlaylistOp.SET_PUBLIC

    override suspend fun create(title: String, tracks: List<Track>): Outcome<Playlist> = gated(PlaylistOp.CREATE) {
        val name = title.trim().ifEmpty { return@gated emptyTitle() }
        edited { s -> Outcome.Ok(toPlaylist(s, playlists.create(name, ownRefs(tracks), s::follow))) }
    }

    override suspend fun add(playlist: MediaRef, tracks: List<Track>): Outcome<Int> = gated(PlaylistOp.ADD) {
        val id = LocalRefs.playlistId(playlist) ?: return@gated Outcome.Err(ProviderError.NotFound)
        edited { s -> playlists.add(id, ownRefs(tracks), s::follow) }
    }

    override suspend fun remove(playlist: MediaRef, at: List<PlaylistSlot>): Outcome<Unit> = gated(PlaylistOp.REMOVE) {
        val id = LocalRefs.playlistId(playlist) ?: return@gated Outcome.Err(ProviderError.NotFound)
        edited { s -> playlists.remove(id, at, s::follow) }
    }

    override suspend fun move(playlist: MediaRef, from: PlaylistSlot, to: Int): Outcome<Unit> = gated(PlaylistOp.MOVE) {
        val id = LocalRefs.playlistId(playlist) ?: return@gated Outcome.Err(ProviderError.NotFound)
        edited { s -> playlists.move(id, from, to, s::follow) }
    }

    override suspend fun rename(playlist: MediaRef, title: String): Outcome<Unit> = gated(PlaylistOp.RENAME) {
        val id = LocalRefs.playlistId(playlist) ?: return@gated Outcome.Err(ProviderError.NotFound)
        val name = title.trim().ifEmpty { return@gated emptyTitle() }
        edited { playlists.rename(id, name) }
    }

    override suspend fun setPublic(playlist: MediaRef, public: Boolean): Outcome<Unit> = gated(PlaylistOp.SET_PUBLIC) {
        Outcome.Err(ProviderError.Unsupported(PlaylistOp.SET_PUBLIC))
    }

    override suspend fun delete(playlist: MediaRef): Outcome<Unit> = gated(PlaylistOp.DELETE) {
        val id = LocalRefs.playlistId(playlist) ?: return@gated Outcome.Err(ProviderError.NotFound)
        edited { playlists.delete(id) }
    }

    /** The refs of the local tracks among [tracks] (a track of another provider cannot be in a device playlist). */
    private fun ownRefs(tracks: List<Track>): List<String> =
        tracks.filter { it.ref.provider == LocalRefs.PROVIDER && LocalRefs.path(it.ref.value) != null }.map { it.ref.value }

    private fun <T> emptyTitle(): Outcome<T> = Outcome.Err(ProviderError.Unknown("The playlist title is empty"))

    /** [block] off the main thread, with the snapshot that resolves moved files; a database failure is an error value (D73). */
    // The provider boundary: whatever the database throws stops here and becomes an error value
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> edited(block: (IndexSnapshot) -> Outcome<T>): Outcome<T> {
        val snapshot = index.snapshot()
        return withContext(Dispatchers.IO) {
            try {
                block(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome.Err(ProviderError.Unknown(e.message))
            }
        }
    }
}
