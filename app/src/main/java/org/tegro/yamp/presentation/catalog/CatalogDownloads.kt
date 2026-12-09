package org.tegro.yamp.presentation.catalog

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
}

internal class AppCatalogDownloads(
    manager: TrackDownloadManager,
    private val items: ItemDownloads
) : CatalogDownloads {
    override val savedIds: StateFlow<Set<String>> = manager.downloadedTrackIds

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
