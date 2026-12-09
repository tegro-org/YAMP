package org.tegro.yamp.data.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.player.OfflineMix
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.NaturalOrder
import org.tegro.yamp.domain.media.Track
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One album, artist, playlist or folder an account downloaded, with the songs of it that are on the device now, in the item's order.
 * [state] has its counts and activity (null when the index has not caught up yet); [tracks] are the `DONE` songs only.
 */
data class DownloadedGroup(val origin: DownloadOriginEntity, val state: ItemState?, val tracks: List<Track>) {
    /** The group in a media id of the car's browser: no `|` in it. */
    val key: String get() = "o${origin.id}"
}

/**
 * What an account downloaded, apart from its likes (docs/downloads.md, "The Downloaded page", "An account's downloads"): the songs it
 * downloaded one by one and one group per item. Built from the index and the stored snapshots, no network and nothing on the main
 * thread. The likes are the account's own liked songs that have a file, read by the page from the favourites it already follows.
 */
data class AccountDownloads(val songs: List<Track>, val groups: List<DownloadedGroup>) {
    /** Every song of the account's items and singles, each once, in the page's order (songs, then the groups). */
    fun items(): List<Track> = (songs + groups.flatMap { it.tracks }).distinctBy { it.ref.value }

    companion object {
        val Empty = AccountDownloads(emptyList(), emptyList())

        /** The page's order of the item sections. */
        val PAGE_ORDER = listOf(Downloads.FOLDER, Downloads.ALBUM, Downloads.ARTIST, Downloads.PLAYLIST)

        /** The car's order of the item groups: albums, artists, playlists, folders. */
        val CAR_ORDER = listOf(Downloads.ALBUM, Downloads.ARTIST, Downloads.PLAYLIST, Downloads.FOLDER)
    }
}

/** A stored row as the track the player and the pages know. */
fun StoredTrackEntity.toTrack(): Track = OfflineMix.trackOf(TrackSnapshot(ref, title, artist, album, coverUrl, durationMs))

/** [AccountDownloads] of an account, from the index (see there). */
@Singleton
class DownloadedLibrary @Inject constructor(
    private val index: DownloadIndex,
    private val items: ItemDownloads
) {
    /** Follows the account's downloads: each change of the index (a file arrived, an item came or went) is read again. */
    fun of(account: AccountId): Flow<AccountDownloads> =
        items.items.map { load(account, it) }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** The account's downloads now, for the car's browser. */
    suspend fun snapshot(account: AccountId): AccountDownloads = withContext(Dispatchers.IO) { load(account, items.itemsNow()) }

    private suspend fun load(account: AccountId, states: List<ItemState>): AccountDownloads {
        val mine = states.filter { it.origin.account == account.value }
        val readable = index.downloadedIds.value
        suspend fun tracksOf(state: ItemState): List<Track> =
            index.memberRows(state.id).filter { it.state == Downloads.DONE && it.trackId in readable }.map { it.toTrack() }
        val songs = mine.filter { it.origin.type == Downloads.SONG }.flatMap { tracksOf(it) }.distinctBy { it.ref.value }
        val groups = mine.filter { it.origin.type in AccountDownloads.PAGE_ORDER }.map { DownloadedGroup(it.origin, it, tracksOf(it)) }
        return AccountDownloads(songs, groups)
    }
}

/** The groups of [order]'s types in that order, each type by name (the page's and the car's sections). */
fun List<DownloadedGroup>.ordered(order: List<String>): List<DownloadedGroup> =
    order.flatMap { type -> filter { it.origin.type == type }.sortedWith(compareBy(NaturalOrder) { it.origin.title }) }
