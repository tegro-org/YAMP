package org.tegro.yamp.presentation.catalog

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.download.AccountDownloads
import org.tegro.yamp.data.download.DownloadedLibrary
import org.tegro.yamp.data.download.toTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.DownloadQueueState
import org.tegro.yamp.data.download.ItemDownloads
import org.tegro.yamp.data.download.ItemPhase
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.domain.account.AccountId

/** The download of one account's likes / favourites as its page shows it (5a-5, 5a-6): that account's likes item alone. */
data class PageDownload(
    val state: DownloadQueueState = DownloadQueueState.IDLE,
    val progress: DownloadProgressInfo? = null,
    /** Waiting while another download runs: for its turn, not for the network. */
    val waitingForTurn: Boolean = false,
    /** The likes item's first run has not ended: its Cancel asks first. */
    val cancelAsks: Boolean = false
)

/** What the catalog pages need of the downloads: the files on the device and one account's likes item. */
internal interface CatalogDownloads {
    /** The ids of the tracks that have a file on the device: the downloaded badge and the Downloaded list. */
    val savedIds: StateFlow<Set<String>>

    fun of(account: AccountId): Flow<PageDownload>

    /** What the account downloaded apart from its likes: its songs and one group per item (the Downloaded page). */
    fun downloaded(account: AccountId): Flow<AccountDownloads> = emptyFlow()

    /** An item the account downloaded, with all its stored members: the page of that item offline. Null when it is none of its items. */
    suspend fun stored(account: AccountId, type: String, itemRef: String): StoredItem? = null
}

/** A downloaded item as stored (docs/downloads.md, "Downloaded page"): its snapshot and every member in the item's order. */
class StoredItem(val origin: DownloadOriginEntity, val tracks: List<Track>)

internal class AppCatalogDownloads(
    manager: TrackDownloadManager,
    private val items: ItemDownloads,
    private val library: DownloadedLibrary
) : CatalogDownloads {
    override val savedIds: StateFlow<Set<String>> = manager.downloadedTrackIds

    override fun downloaded(account: AccountId): Flow<AccountDownloads> = library.of(account)

    override suspend fun stored(account: AccountId, type: String, itemRef: String): StoredItem? {
        val origin = items.itemsNow().firstOrNull { it.origin.account == account.value && it.origin.type == type && it.origin.itemRef == itemRef }?.origin
            ?: return null
        val tracks = items.membersOf(origin.id).map { it.toTrack() }
        return if (tracks.isEmpty()) null else StoredItem(origin, tracks)
    }

    override fun of(account: AccountId): Flow<PageDownload> = items.items.map { list ->
        val likes = list.firstOrNull { it.isLikes && it.origin.account == account.value }
        if (likes == null || !likes.active) PageDownload()
        else PageDownload(
            state = if (likes.phase == ItemPhase.RUNNING) DownloadQueueState.RUNNING else DownloadQueueState.WAITING,
            progress = likes.progress.takeIf { likes.phase == ItemPhase.RUNNING && it.total > 0 },
            waitingForTurn = likes.behindOthers,
            cancelAsks = likes.cancelAsks
        )
    }.distinctUntilChanged()
}
