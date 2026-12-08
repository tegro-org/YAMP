package org.tegro.yamp.presentation.catalog

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.tegro.yamp.data.download.DownloadQueueState
import org.tegro.yamp.data.download.DownloadScheduler
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.domain.account.AccountId

/** The download of one account's likes / favourites as its page shows it (5a-5): that account's alone. */
data class PageDownload(
    val state: DownloadQueueState = DownloadQueueState.IDLE,
    val progress: DownloadProgressInfo? = null,
    /** Waiting while another download runs: for its turn, not for the network. */
    val waitingForTurn: Boolean = false
)

/** What the catalog pages need of the downloads: the files on the device and one account's own run. */
internal interface CatalogDownloads {
    /** The ids of the tracks that have a file on the device: the downloaded badge and the Downloaded list. */
    val savedIds: StateFlow<Set<String>>

    fun of(account: AccountId): Flow<PageDownload>

    /** The header button: [account]'s likes / favourites. */
    suspend fun download(account: AccountId)

    /** Stops [account]'s downloads; the other accounts' go on. */
    fun cancel(account: AccountId)
}

internal class AppCatalogDownloads(
    manager: TrackDownloadManager,
    private val scheduler: DownloadScheduler
) : CatalogDownloads {
    override val savedIds: StateFlow<Set<String>> = manager.downloadedTrackIds

    override fun of(account: AccountId): Flow<PageDownload> =
        combine(scheduler.stateOf(account), scheduler.progressOf(account), scheduler.downloadAllState) { own, progress, all ->
            PageDownload(own, progress, waitingForTurn = own == DownloadQueueState.WAITING && all == DownloadQueueState.RUNNING)
        }.distinctUntilChanged()

    override suspend fun download(account: AccountId) = scheduler.downloadLikedOf(account)

    override fun cancel(account: AccountId) = scheduler.cancel(account)
}
