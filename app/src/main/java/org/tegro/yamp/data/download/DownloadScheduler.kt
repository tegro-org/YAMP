package org.tegro.yamp.data.download

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.domain.account.AccountId
import javax.inject.Inject
import javax.inject.Singleton

/** State of a download job: idle, waiting (for a connection, or its turn), or running. */
enum class DownloadQueueState { IDLE, WAITING, RUNNING }

/** Maps the work states to one queue state; extracted as a pure function so it is unit-testable. */
fun queueStateOf(states: List<WorkInfo.State>): DownloadQueueState = when {
    states.any { it == WorkInfo.State.RUNNING } -> DownloadQueueState.RUNNING
    states.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED } -> DownloadQueueState.WAITING
    else -> DownloadQueueState.IDLE
}

/**
 * One run in the download queue, as its work's tags tell it: whose likes ([account] null: every account's), whether by
 * itself, and its number. Work queued by an earlier version has no tags: every account's, number 0.
 */
internal data class QueuedRun(val state: WorkInfo.State, val account: String?, val auto: Boolean, val sequence: Long) {
    val unfinished: Boolean get() = !state.isFinished

    /** Queued and not started yet. */
    val pending: Boolean get() = state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.BLOCKED

    /** A run of one account, cancelled since it was asked for: it will do nothing. */
    fun cancelledWhole(cancelled: Map<String, Long>): Boolean = account != null && sequence < (cancelled[account] ?: 0L)

    companion object {
        private const val ACCOUNT = "account="
        private const val SEQUENCE = "run="
        private const val AUTO = "auto"

        fun tags(account: AccountId?, auto: Boolean, sequence: Long): List<String> = listOfNotNull(
            account?.let { ACCOUNT + it.value },
            AUTO.takeIf { auto },
            SEQUENCE + sequence
        )

        fun of(state: WorkInfo.State, tags: Set<String>) = QueuedRun(
            state = state,
            account = tags.firstOrNull { it.startsWith(ACCOUNT) }?.removePrefix(ACCOUNT),
            auto = AUTO in tags,
            sequence = tags.firstOrNull { it.startsWith(SEQUENCE) }?.removePrefix(SEQUENCE)?.toLongOrNull() ?: 0L
        )
    }
}

/**
 * Whether a run of [account] (null: all), [auto] or the user's, adds nothing to the queue: one that has not started
 * covers it. A run that already started has made its list, and one asked for before a "Cancel" is cut short.
 */
internal fun alreadyQueued(runs: List<QueuedRun>, account: String?, auto: Boolean, cancelled: Map<String, Long>): Boolean {
    val lastCancel = if (account == null) cancelled.values.maxOrNull() ?: 0L else cancelled[account] ?: 0L
    return runs.any { it.pending && it.account == account && (!it.auto || auto) && it.sequence > lastCancel }
}

/** [account]'s own state: downloading its file now, waiting for its turn (or a connection), or nothing of it queued. */
internal fun accountStateOf(
    account: String,
    runs: List<QueuedRun>,
    running: RunProgress?,
    cancelled: Map<String, Long>
): DownloadQueueState {
    val lastCancel = cancelled[account] ?: 0L
    val share = running?.takeIf { it.sequence >= lastCancel }?.accounts?.get(account)?.takeIf { it.done < it.total }
    if (share != null) return if (share.active) DownloadQueueState.RUNNING else DownloadQueueState.WAITING
    // A queued run of every account counts when the user asked for it: an automatic one may well leave this one out
    val queued = runs.any {
        it.unfinished && it.sequence != running?.sequence && it.sequence >= lastCancel &&
            (it.account == account || it.account == null && !it.auto)
    }
    return if (queued) DownloadQueueState.WAITING else DownloadQueueState.IDLE
}

/** How far [account]'s own files are in the running run; null while it has none there. */
internal fun accountProgressOf(account: String, running: RunProgress?, cancelled: Map<String, Long>): DownloadProgressInfo? {
    val share = running?.takeIf { it.sequence >= (cancelled[account] ?: 0L) }?.accounts?.get(account)
        ?.takeIf { it.done < it.total } ?: return null
    return DownloadProgressInfo(share.done, share.total, share.title, share.artist)
}

/**
 * Schedules offline downloads in WorkManager (they survive the app being closed). The likes / favourites runs form one
 * chain, so they download one after another; an account's "Cancel" ([cancel]) cuts its part out of them without
 * cancelling work the other accounts are in.
 */
@Singleton
class DownloadScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val activity: DownloadActivity
) {
    private val workManager get() = WorkManager.getInstance(context)

    private val enqueueLock = Mutex()

    private val runs: Flow<List<QueuedRun>> get() = workManager.getWorkInfosForUniqueWorkFlow(ALL_WORK)
        .map { infos -> infos.map { QueuedRun.of(it.state, it.tags) } }

    /** True while a likes download is queued or running. */
    val isDownloadingAll: Flow<Boolean> = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWorkFlow(ALL_WORK)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } }

    /**
     * Running vs merely waiting for a connection (or storage). Waiting stays visible and cancellable so a
     * job that cannot start yet (no network) can still be dismissed.
     */
    val downloadAllState: Flow<DownloadQueueState> = combine(runs, activity.cancelled) { queued, cancelled ->
        queueStateOf(queued.filterNot { it.cancelledWhole(cancelled) }.map { it.state })
    }.distinctUntilChanged()

    /** True while saved tracks are being re-downloaded in a better quality. */
    val isUpgradingQuality: Flow<Boolean> = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWorkFlow(UPGRADE_WORK)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } }

    /** [account]'s own downloads: running, waiting for its turn, or none. */
    fun stateOf(account: AccountId): Flow<DownloadQueueState> =
        combine(runs, activity.run, activity.cancelled) { queued, running, cancelled ->
            accountStateOf(account.value, queued, running, cancelled)
        }.distinctUntilChanged()

    /** [account]'s own count and current title while a run has files of it left. */
    fun progressOf(account: AccountId): Flow<DownloadProgressInfo?> =
        combine(activity.run, activity.cancelled) { running, cancelled -> accountProgressOf(account.value, running, cancelled) }
            .distinctUntilChanged()

    /**
     * "Download all collection" (the user's button): every account's liked tracks / favourites. With [auto] (a likes
     * sync, an account's switch turned on, an app start) only the accounts whose auto-download is on take part.
     */
    suspend fun downloadAllLiked(auto: Boolean = false) = enqueueRun(account = null, auto = auto)

    /** The user's download of one account's liked tracks / favourites. */
    suspend fun downloadLikedOf(account: AccountId) = enqueueRun(account = account, auto = false)

    private suspend fun enqueueRun(account: AccountId?, auto: Boolean) = enqueueLock.withLock {
        if (alreadyQueued(runs.first(), account?.value, auto, activity.cancelled.value)) return@withLock
        val sequence = activity.nextSequence()
        val request = work(DownloadRequest(account = account, auto = auto, sequence = sequence))
            // Expedited work posts its notification before it knows there is anything to do (API < 31): an automatic
            // run, often with nothing to fetch, stays ordinary and goes foreground only when it has tracks
            .apply { if (!auto) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .apply { QueuedRun.tags(account, auto, sequence).forEach { addTag(it) } }
            .build()
        // Appended: a request made while a run is going is not lost, and runs never download side by side
        workManager.enqueueUniqueWork(ALL_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request).await()
        Unit
    }

    /** Re-downloads saved liked tracks, of every account, that the server now offers in a better quality. */
    suspend fun upgradeDownloadedQuality() {
        val request = work(DownloadRequest(upgrade = true, sequence = activity.nextSequence())).build()
        workManager.enqueueUniqueWork(UPGRADE_WORK, ExistingWorkPolicy.KEEP, request)
    }

    /** One track [account] just liked; with [auto] only when that account's auto-download is on. */
    suspend fun downloadTrack(trackId: String, account: AccountId?, auto: Boolean = false) {
        val request = work(DownloadRequest(account = account, auto = auto, trackId = trackId, sequence = activity.nextSequence())).build()
        workManager.enqueueUniqueWork("$TRACK_WORK_PREFIX${account?.value.orEmpty()}_$trackId", ExistingWorkPolicy.KEEP, request)
    }

    /** Stops [account]'s downloads, running and queued; the other accounts' go on. The file being fetched finishes. */
    fun cancel(account: AccountId) = activity.cancel(account)

    fun cancelAll() {
        workManager.cancelUniqueWork(ALL_WORK)
        workManager.cancelUniqueWork(UPGRADE_WORK)
    }

    private fun work(request: DownloadRequest): OneTimeWorkRequest.Builder =
        OneTimeWorkRequestBuilder<LikedTracksDownloadWorker>()
            .setConstraints(constraints())
            .setInputData(
                workDataOf(
                    LikedTracksDownloadWorker.KEY_ACCOUNT to request.account?.value,
                    LikedTracksDownloadWorker.KEY_AUTO to request.auto,
                    LikedTracksDownloadWorker.KEY_UPGRADE to request.upgrade,
                    LikedTracksDownloadWorker.KEY_TRACK_ID to request.trackId,
                    LikedTracksDownloadWorker.KEY_SEQUENCE to request.sequence
                )
            )

    // Any connection is fine: the app does not police the user's traffic — they know their own data plan.
    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresStorageNotLow(true)
        .build()

    private companion object {
        const val ALL_WORK = "download_liked_tracks"
        const val TRACK_WORK_PREFIX = "download_track_"
        const val UPGRADE_WORK = "upgrade_downloaded_quality"
    }
}
