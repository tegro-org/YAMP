package org.tegro.yamp.data.download

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** State of a download job: idle, waiting (for a connection, or its turn), or running. */
enum class DownloadQueueState { IDLE, WAITING, RUNNING }

/**
 * Schedules offline downloads in WorkManager (they survive the app being closed). The queue itself is in the index
 * ([ItemDownloads]); this starts the one worker that drains it, and the quality upgrade's own work.
 */
@Singleton
class DownloadScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val activity: DownloadActivity
) {
    private val workManager get() = WorkManager.getInstance(context)

    private val enqueueLock = Mutex()

    /** True while saved tracks are being re-downloaded in a better quality. */
    val isUpgradingQuality: Flow<Boolean> = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWorkFlow(UPGRADE_WORK)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } }

    /**
     * Starts the worker that drains the queue. Appended, so a row added while it finishes is not lost; one that has not started yet
     * already covers the new row (it reads the queue when it starts). The user's own request may run expedited; an automatic one
     * stays ordinary work and goes foreground only when it has files to fetch.
     */
    suspend fun enqueueItems(userAsked: Boolean) = enqueueLock.withLock {
        val waiting = workManager.getWorkInfosForUniqueWorkFlow(ITEMS_WORK).first()
            .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        if (waiting) return@withLock
        val request = OneTimeWorkRequestBuilder<ItemDownloadWorker>()
            .setConstraints(constraints())
            // Expedited work posts its notification before it knows there is anything to do (API < 31): an automatic run, often
            // with nothing to fetch, stays ordinary
            .apply { if (userAsked) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build()
        workManager.enqueueUniqueWork(ITEMS_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request).await()
        Unit
    }

    /** Re-downloads saved tracks, of every account, that the server now offers in a better quality. */
    suspend fun upgradeDownloadedQuality() {
        val request = OneTimeWorkRequestBuilder<LikedTracksDownloadWorker>()
            .setConstraints(constraints())
            .setInputData(workDataOf(LikedTracksDownloadWorker.KEY_UPGRADE to true, LikedTracksDownloadWorker.KEY_SEQUENCE to activity.nextSequence()))
            .build()
        workManager.enqueueUniqueWork(UPGRADE_WORK, ExistingWorkPolicy.KEEP, request)
    }

    /** Stops the quality upgrade (its own Cancel); downloads are stopped through [ItemDownloads.stop]. */
    fun cancelUpgrade() {
        workManager.cancelUniqueWork(UPGRADE_WORK)
    }

    // Any connection is fine: the app does not police the user's traffic — they know their own data plan.
    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresStorageNotLow(true)
        .build()

    private companion object {
        const val ITEMS_WORK = "download_items"
        const val UPGRADE_WORK = "upgrade_downloaded_quality"
    }
}
