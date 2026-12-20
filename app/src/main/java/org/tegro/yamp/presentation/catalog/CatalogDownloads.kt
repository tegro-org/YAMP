package org.tegro.yamp.presentation.catalog

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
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

    /**
     * The items the user downloaded that are complete, as [completeItemKey]s: the download badge of the folder, album, artist and
     * playlist rows (5c-1). Nothing by default (previews, tests).
     */
    val completeItems: Flow<Set<String>> get() = flowOf(emptySet())

    /** What the account downloaded apart from its likes: its songs and one group per item (the Downloaded page). */
    fun downloaded(account: AccountId): Flow<AccountDownloads> = emptyFlow()

    /** An item the account downloaded, with all its stored members: the page of that item offline. Null when it is none of its items. */
    suspend fun stored(account: AccountId, type: String, itemRef: String): StoredItem? = null
}

/** The key of an item in [CatalogDownloads.completeItems]: its account, the origin type ([Downloads]) and the item's ref. */
fun completeItemKey(account: String, type: String, itemRef: String): String = "$account|$type|$itemRef"

/** The item types that show the download badge: songs and the likes / favourites item are page-level downloads, not list items. */
private val BADGED = setOf(Downloads.ALBUM, Downloads.ARTIST, Downloads.PLAYLIST, Downloads.FOLDER)

/**
 * The keys of the items that are whole on the device (5c-1, docs/phase-5c-download-covers-and-badges.md "Item badge"): a folder, album,
 * artist or playlist whose origin has songs and every one of them is down, none queued or failed. A partial, waiting or failed item has
 * none; This device never has an origin. Pure.
 */
fun completeItemKeys(items: List<org.tegro.yamp.data.download.ItemState>): Set<String> =
    items.filter { it.origin.type in BADGED && it.total > 0 && it.done == it.total && it.pending == 0 && it.failed == 0 }
        .mapTo(HashSet()) { completeItemKey(it.origin.account, it.origin.type, it.origin.itemRef) }

/** A downloaded item as stored (docs/downloads.md, "Downloaded page"): its snapshot and every member in the item's order. */
class StoredItem(val origin: DownloadOriginEntity, val tracks: List<Track>)

internal class AppCatalogDownloads(
    manager: TrackDownloadManager,
    private val items: ItemDownloads,
    private val library: DownloadedLibrary
) : CatalogDownloads {
    override val savedIds: StateFlow<Set<String>> = manager.downloadedTrackIds

    override val completeItems: Flow<Set<String>> = items.items.map(::completeItemKeys).distinctUntilChanged()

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
