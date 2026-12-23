package org.tegro.yamp.data.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.tegro.yamp.R

/**
 * The one worker that drains the download queue (5a-6, docs/downloads.md, "Worker and scheduling"): the queued files of every
 * account and item, first come, first served, one at a time. It survives closing the app and a reboot (the queue is in Room),
 * waits for a connection and shows its progress in a notification. Automatic runs are not expedited; a foreground service the
 * system refuses is tolerated; it is retried only when the network is gone, and rows that only wait for Plus end it with success.
 * The notification's «Cancel» stops every download after the file in progress ([DownloadStopReceiver]): nothing is removed.
 */
open class ItemDownloadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun itemDownloads(): ItemDownloads

        fun likedDownloads(): LikedDownloads

        /** Only for the diagnostic log: a download run marks itself as background work. */
        fun trace(): org.tegro.yamp.data.diagnostics.PlaybackTrace
    }

    protected val deps: Dependencies = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)

    /** What this work does: drains the queue. Work of an older build adds its own step first ([LikedTracksDownloadWorker]). */
    protected open suspend fun download(onFile: suspend (Int, Int, String) -> Unit): DownloadOutcome =
        deps.itemDownloads().drain { current, total, title, _ -> onFile(current, total, title) }

    /** The quality upgrade is told apart in the notification and keeps WorkManager's own cancel. */
    protected open val upgrade: Boolean get() = false

    override suspend fun doWork(): Result {
        val trace = deps.trace()
        trace.begin(org.tegro.yamp.data.diagnostics.PlaybackTrace.Bg.DOWNLOAD)
        val done = try {
            download { current, total, title -> goForeground(foregroundInfo(current, total, title)) }
        } finally {
            trace.end(org.tegro.yamp.data.diagnostics.PlaybackTrace.Bg.DOWNLOAD)
        }
        // A track that cannot be had (gone from the catalogue, not for this region) failed every run, so with the rest done the job
        // waited "for the network" forever on a good connection: retried only when the network is gone (upstream 1.14.12)
        if (done.failed > 0 && DownloadOutcome.shouldRetry(done.failed, online = ItemDownloads.isOnline(applicationContext))) return Result.retry()
        return Result.success(workDataOf(KEY_DONE to done.done, KEY_FAILED to done.failed))
    }

    /**
     * A queued run may start when the app is no longer on screen, where Android 12+ refuses a foreground service: it goes on as
     * ordinary work then, rather than failing and taking the runs queued behind it with it.
     */
    private suspend fun goForeground(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // A stopped work: it ends the run as before (an IllegalStateException too, so it is let through first)
            throw e
        } catch (e: IllegalStateException) {
            android.util.Log.w("ItemDownloadWorker", "No foreground service for the download", e)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0, "")

    private fun foregroundInfo(done: Int, total: Int, title: String): ForegroundInfo {
        val context = applicationContext
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.download_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val cancel = if (upgrade) {
            WorkManager.getInstance(context).createCancelPendingIntent(id)
        } else {
            PendingIntent.getBroadcast(
                context, 0, Intent(context, DownloadStopReceiver::class.java).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (upgrade) R.string.download_upgrade_title else R.string.download_notification_title))
            .setContentText(if (total > 0) context.getString(R.string.download_progress_count, done, total) + " · " + title else null)
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, context.getString(R.string.download_cancel), cancel)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        /** In the finished job's output: how many were downloaded, how many could not be. */
        const val KEY_DONE = "done"
        const val KEY_FAILED = "failed"
        private const val CHANNEL_ID = "yandex_music_lite_downloads"
        private const val NOTIFICATION_ID = 4201
    }
}

/**
 * The notification's «Cancel» (user, 2026-12-07 and 2026-12-09): with one queue and one notification it is a global stop. Every
 * item stops after the file in progress, which finishes and stays; no prompt, nothing is removed. A stop of ours, not WorkManager's
 * cancel, which would abort the fetch.
 */
class DownloadStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val items = EntryPointAccessors.fromApplication(context.applicationContext, ItemDownloadWorker.Dependencies::class.java).itemDownloads()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                items.stopAll()
            } finally {
                pending.finish()
            }
        }
    }
}
