package org.tegro.yamp.data.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import java.util.concurrent.ConcurrentHashMap

/**
 * What an account has downloaded, for its offline mix (docs/downloads.md, "The offline mix"): the `DONE` songs of every item of
 * the account (likes, single songs, albums, artists, playlists, folders) and its liked songs that have a file, also with no
 * likes item (a file kept by its like alone counts as that account's download, as on the Downloaded page). Another account's
 * downloads are not in it, and "This device" has none. The player asks only the memory ([idsOf]); [tracksOf] reads the rows
 * on IO when the mix is built.
 */
interface OfflineDownloads {
    /** The ids of [account]'s downloads now, whether or not they play in the current sound. From memory. */
    fun idsOf(account: AccountId): Set<String>

    /** Reads what memory may lack for [account] (its saved likes) on IO, so [idsOf] is current. */
    suspend fun refresh(account: AccountId) = Unit

    /** [account]'s downloads as tracks (a stored snapshot each). Reads the rows: IO only. */
    suspend fun tracksOf(account: AccountId): List<Track>

    /** Nothing is downloaded (tests, nothing wired). */
    object None : OfflineDownloads {
        override fun idsOf(account: AccountId): Set<String> = emptySet()
        override suspend fun tracksOf(account: AccountId): List<Track> = emptyList()
    }
}

/**
 * [OfflineDownloads] over the downloads' index: the members of the account's items are in the index's memory; the account's
 * saved likes (Yandex only: a Jellyfin favourite is not kept on the device, its favourites item holds what was downloaded) are
 * read from the likes the app already keeps, never the network, and remembered here. They are read again at start and when the files
 * change, and by [refresh].
 */
@OptIn(FlowPreview::class)
internal class IndexOfflineDownloads(
    private val index: DownloadIndex,
    private val likes: LikesReader,
    private val accounts: DownloadAccounts,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : OfflineDownloads {
    private val liked = ConcurrentHashMap<String, Set<String>>()

    init {
        scope.launch {
            index.downloadedIds.debounce(SETTLE_MS).collect { accounts.yandex().forEach { refresh(it) } }
        }
    }

    override fun idsOf(account: AccountId): Set<String> {
        val held = index.heldBy(account.value)
        val likedHere = liked[account.value].orEmpty()
        if (likedHere.isEmpty()) return held
        val onDevice = index.downloadedIds.value
        return held + likedHere.filter { it in onDevice }
    }

    // A likes list that cannot be read changes nothing: what was known stays
    override suspend fun refresh(account: AccountId) {
        if (account.provider != Provider.YANDEX) return
        (likes.likedIds(account) as? LikesRead.Ok)?.let { liked[account.value] = it.ids }
    }

    override suspend fun tracksOf(account: AccountId): List<Track> {
        refresh(account)
        val ids = idsOf(account)
        if (ids.isEmpty()) return emptyList()
        val onDevice = index.downloadedIds.value
        return index.rowsOf(ids).filter { it.trackId in onDevice }.map { it.toTrack() }
    }

    private companion object {
        const val SETTLE_MS = 2_000L
    }
}
