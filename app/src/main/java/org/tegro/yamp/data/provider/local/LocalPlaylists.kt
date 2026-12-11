package org.tegro.yamp.data.provider.local

import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.data.provider.local.db.PlaylistEntity
import org.tegro.yamp.data.provider.local.db.PlaylistEntryEntity
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError

/** A stored playlist with its entries in order (positions 0 until [entries]`.size`). */
class StoredPlaylist(val playlist: PlaylistEntity, val entries: List<PlaylistEntryEntity>)

/**
 * The device's playlists in `local.db` (docs/playlist-editing.md, "This device"): user data, kept by a rescan. Blocking
 * on purpose — [LocalPlaylistEditor] and [LocalProvider] call it off the main thread. Every change is one transaction,
 * so a failure leaves the list as it was; a change ticks [LocalLibrary.version] through Room's invalidation tracker.
 *
 * Entries hold the track ref as it was added. The refs the caller names are compared after [follow] (the same-volume
 * move aliases, D95), so a moved or renamed file is still the same entry. Positions are kept contiguous.
 * [Outcome.Err] [ProviderError.NotFound] = no such playlist, [ProviderError.Conflict] = a slot no longer matches.
 */
class LocalPlaylists(private val db: LocalDatabase, private val now: () -> Long = System::currentTimeMillis) {
    private val dao get() = db.playlists()

    /** Every playlist with its entries, oldest first. */
    fun all(): List<StoredPlaylist> = db.runInTransaction<List<StoredPlaylist>> {
        val entries = dao.allEntries().groupBy { it.playlistId }
        dao.playlists().map { StoredPlaylist(it, entries[it.id].orEmpty()) }
    }

    fun find(id: Long): StoredPlaylist? = db.runInTransaction<StoredPlaylist?> {
        dao.playlist(id)?.let { StoredPlaylist(it, dao.entries(id)) }
    }

    /** A new playlist holding [refs] (a track once, however often it is named). */
    fun create(title: String, refs: List<String>, follow: (String) -> String): StoredPlaylist = db.runInTransaction<StoredPlaylist> {
        val at = now()
        val id = dao.insertPlaylist(PlaylistEntity(title = title, createdAt = at, updatedAt = at))
        val fresh = refs.distinctBy(follow)
        dao.insertEntries(fresh.mapIndexed { position, ref -> PlaylistEntryEntity(playlistId = id, position = position, trackRef = follow(ref)) })
        StoredPlaylist(requireNotNull(dao.playlist(id)), dao.entries(id))
    }

    /** Appends the refs the playlist does not hold yet; how many were added. */
    fun add(id: Long, refs: List<String>, follow: (String) -> String): Outcome<Int> = db.runInTransaction<Outcome<Int>> {
        if (dao.playlist(id) == null) return@runInTransaction Outcome.Err(ProviderError.NotFound)
        val entries = dao.entries(id)
        val held = entries.mapTo(HashSet()) { follow(it.trackRef) }
        val fresh = refs.map(follow).distinct().filter { it !in held }
        if (fresh.isNotEmpty()) {
            dao.insertEntries(fresh.mapIndexed { n, ref -> PlaylistEntryEntity(playlistId = id, position = entries.size + n, trackRef = ref) })
            dao.touch(id, now())
        }
        Outcome.Ok(fresh.size)
    }

    /** Removes the entries at [slots]; none is touched unless every slot matches. */
    fun remove(id: Long, slots: List<PlaylistSlot>, follow: (String) -> String): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        if (dao.playlist(id) == null) return@runInTransaction Outcome.Err(ProviderError.NotFound)
        val entries = dao.entries(id)
        if (slots.any { !matches(entries, it, follow) }) return@runInTransaction Outcome.Err(ProviderError.Conflict)
        val gone = slots.map { it.index }.toSet()
        if (gone.isEmpty()) return@runInTransaction Outcome.Ok(Unit)
        gone.map { entries[it].entryId }.chunked(SQL_CHUNK).forEach(dao::deleteEntries)
        renumber(entries.filterIndexed { index, _ -> index !in gone })
        dao.touch(id, now())
        Outcome.Ok(Unit)
    }

    /** Moves the entry of [from] so that it ends at index [to]. */
    fun move(id: Long, from: PlaylistSlot, to: Int, follow: (String) -> String): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        if (dao.playlist(id) == null) return@runInTransaction Outcome.Err(ProviderError.NotFound)
        val entries = dao.entries(id)
        if (!matches(entries, from, follow) || to !in entries.indices) return@runInTransaction Outcome.Err(ProviderError.Conflict)
        if (to == from.index) return@runInTransaction Outcome.Ok(Unit)
        val order = entries.toMutableList()
        order.add(to, order.removeAt(from.index))
        renumber(order)
        dao.touch(id, now())
        Outcome.Ok(Unit)
    }

    fun rename(id: Long, title: String): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        if (dao.playlist(id) == null) return@runInTransaction Outcome.Err(ProviderError.NotFound)
        dao.rename(id, title, now())
        Outcome.Ok(Unit)
    }

    /**
     * The heart of the playlist (docs/favourites.md §6): a flag on the row, so a rescan, a rename and every edit keep it. Nothing
     * is written when the playlist already is as asked (the time of the favourite stays); a favourite is not an edit, so
     * `updatedAt` stays too.
     */
    fun setFavourite(id: Long, on: Boolean): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        val playlist = dao.playlist(id) ?: return@runInTransaction Outcome.Err(ProviderError.NotFound)
        if (playlist.favourite != on) dao.setFavourite(id, on, if (on) now() else null)
        Outcome.Ok(Unit)
    }

    /** The favourite playlists' ids, the newest favourite first. */
    fun favouriteIds(): List<Long> = dao.favouriteIds()

    /** Deletes the playlist and, by the foreign key, its entries. */
    fun delete(id: Long): Outcome<Unit> = db.runInTransaction<Outcome<Unit>> {
        if (dao.playlist(id) == null) return@runInTransaction Outcome.Err(ProviderError.NotFound)
        dao.delete(id)
        Outcome.Ok(Unit)
    }

    private fun matches(entries: List<PlaylistEntryEntity>, slot: PlaylistSlot, follow: (String) -> String): Boolean {
        val entry = entries.getOrNull(slot.index) ?: return false
        return follow(entry.trackRef) == follow(slot.track.value)
    }

    /** Writes the positions 0.. for [order], only where one changed. */
    private fun renumber(order: List<PlaylistEntryEntity>) {
        order.forEachIndexed { position, entry -> if (entry.position != position) dao.setPosition(entry.entryId, position) }
    }

    private companion object {
        /** SQLite's 999-variable limit on old devices. */
        const val SQL_CHUNK = 500
    }
}
