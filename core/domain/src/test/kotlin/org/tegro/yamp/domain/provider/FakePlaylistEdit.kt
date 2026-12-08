package org.tegro.yamp.domain.provider

import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef

/**
 * An in-memory [PlaylistEdit] that follows the contract of docs/playlist-editing.md: the [supports] gate, slots
 * checked against the current list ([ProviderError.Conflict]), add skips what is there, a new list is private.
 * Reusable by any test that needs a playlist editor; what it did is in [calls].
 */
class FakePlaylistEdit(
    override val supports: Set<PlaylistOp> = PlaylistOp.entries.toSet(),
    private val provider: String = "fake"
) : PlaylistEdit {
    private val lists = linkedMapOf<MediaRef, MutableList<Track>>()
    private val titles = mutableMapOf<MediaRef, String>()
    private val publics = mutableMapOf<MediaRef, Boolean>()
    private var nextId = 1

    /** Every call that got past the gate, as `op:playlist` text, in order. */
    val calls = mutableListOf<String>()

    fun tracksOf(playlist: MediaRef): List<Track>? = lists[playlist]?.toList()
    fun titleOf(playlist: MediaRef): String? = titles[playlist]
    fun isPublic(playlist: MediaRef): Boolean? = publics[playlist]
    fun playlists(): List<MediaRef> = lists.keys.toList()

    /** Puts a playlist there as if it existed on the service already. */
    fun seed(title: String, tracks: List<Track>): MediaRef {
        val ref = MediaRef(provider, "playlist", "p${nextId++}")
        lists[ref] = tracks.toMutableList()
        titles[ref] = title
        publics[ref] = false
        return ref
    }

    override suspend fun create(title: String, tracks: List<Track>): Outcome<Playlist> = gated(PlaylistOp.CREATE) {
        val ref = seed(title, tracks.distinctBy { it.ref })
        calls += "create:$ref"
        Outcome.Ok(Playlist(ref, title, lists.getValue(ref).size, cover = null, isPublic = false))
    }

    override suspend fun add(playlist: MediaRef, tracks: List<Track>): Outcome<Int> = gated(PlaylistOp.ADD) {
        val list = lists[playlist] ?: return@gated Outcome.Err(ProviderError.NotFound)
        calls += "add:$playlist"
        val present = list.map { it.ref }.toMutableSet()
        val wanted = tracks.filter { present.add(it.ref) }
        list += wanted
        Outcome.Ok(wanted.size)
    }

    override suspend fun remove(playlist: MediaRef, at: List<PlaylistSlot>): Outcome<Unit> = gated(PlaylistOp.REMOVE) {
        val list = lists[playlist] ?: return@gated Outcome.Err(ProviderError.NotFound)
        if (at.any { !matches(list, it) }) return@gated Outcome.Err(ProviderError.Conflict)
        calls += "remove:$playlist"
        at.map { it.index }.distinct().sortedDescending().forEach { list.removeAt(it) }
        Outcome.Ok(Unit)
    }

    override suspend fun move(playlist: MediaRef, from: PlaylistSlot, to: Int): Outcome<Unit> = gated(PlaylistOp.MOVE) {
        val list = lists[playlist] ?: return@gated Outcome.Err(ProviderError.NotFound)
        if (!matches(list, from) || to !in list.indices) return@gated Outcome.Err(ProviderError.Conflict)
        calls += "move:$playlist"
        list.add(to, list.removeAt(from.index))
        Outcome.Ok(Unit)
    }

    override suspend fun rename(playlist: MediaRef, title: String): Outcome<Unit> = gated(PlaylistOp.RENAME) {
        if (playlist !in lists) return@gated Outcome.Err(ProviderError.NotFound)
        calls += "rename:$playlist"
        titles[playlist] = title
        Outcome.Ok(Unit)
    }

    override suspend fun setPublic(playlist: MediaRef, public: Boolean): Outcome<Unit> = gated(PlaylistOp.SET_PUBLIC) {
        if (playlist !in lists) return@gated Outcome.Err(ProviderError.NotFound)
        calls += "setPublic:$playlist"
        publics[playlist] = public
        Outcome.Ok(Unit)
    }

    override suspend fun delete(playlist: MediaRef): Outcome<Unit> = gated(PlaylistOp.DELETE) {
        if (lists.remove(playlist) == null) return@gated Outcome.Err(ProviderError.NotFound)
        calls += "delete:$playlist"
        titles.remove(playlist)
        publics.remove(playlist)
        Outcome.Ok(Unit)
    }

    private fun matches(list: List<Track>, slot: PlaylistSlot) = list.getOrNull(slot.index)?.ref?.ref == slot.track
}
