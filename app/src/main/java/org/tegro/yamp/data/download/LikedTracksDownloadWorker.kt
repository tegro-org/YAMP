package org.tegro.yamp.data.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.tegro.yamp.R
import org.tegro.yamp.domain.account.AccountId
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/**
 * Downloads liked tracks for offline listening. Runs in WorkManager, so it survives closing the app and
 * a reboot, waits for a connection and shows progress in a notification. The work itself is [LikedDownloads]'s: every
 * account's likes, one account's ([KEY_ACCOUNT]), one track just liked ([KEY_TRACK_ID]) or the quality upgrade
 * ([KEY_UPGRADE]). With [KEY_AUTO] only the accounts whose own auto-download is on (Settings → Accounts → the account)
 * take part. The notification's "Cancel" cancels the whole queue.
 */
class LikedTracksDownloadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun likedDownloads(): LikedDownloads
    }

    private val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)

    override suspend fun doWork(): Result {
        val request = DownloadRequest(
            account = inputData.getString(KEY_ACCOUNT)?.let(::AccountId),
            auto = inputData.getBoolean(KEY_AUTO, false),
            upgrade = inputData.getBoolean(KEY_UPGRADE, false),
            trackId = inputData.getString(KEY_TRACK_ID),
            sequence = inputData.getLong(KEY_SEQUENCE, 0L)
        )
        val done = deps.likedDownloads().run(request) { current, total, title ->
            goForeground(foregroundInfo(current, total, title, request.upgrade))
        }
        // A track that cannot be had (gone from the catalogue, not for this region) failed every run, so with the
        // rest done the job waited "for the network" forever on a good connection. Retried only when it is gone
        // (upstream 1.14.12)
        if (done.failed > 0 && DownloadOutcome.shouldRetry(done.failed, online = isOnline())) return Result.retry()
        return Result.success(workDataOf(KEY_DONE to done.done, KEY_FAILED to done.failed))
    }

    /**
     * A queued run may start when the app is no longer on screen, where Android 12+ refuses a foreground service: it
     * goes on as ordinary work then, rather than failing and taking the runs queued behind it with it.
     */
    private suspend fun goForeground(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // A stopped work: it ends the run as before (an IllegalStateException too, so it is let through first)
            throw e
        } catch (e: IllegalStateException) {
            android.util.Log.w("LikedTracksDownload", "No foreground service for the download", e)
        }
    }

    /** Whether the device has a network now. Unknown counts as online, so a broken check never retries forever. */
    private fun isOnline(): Boolean = runCatching {
        val manager = applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
        manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0, "", inputData.getBoolean(KEY_UPGRADE, false))

    private fun foregroundInfo(done: Int, total: Int, title: String, upgrade: Boolean): ForegroundInfo {
        val context = applicationContext
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.download_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (upgrade) R.string.download_upgrade_title else R.string.download_notification_title))
            .setContentText(if (total > 0) context.getString(R.string.download_progress_count, done, total) + " · " + title else null)
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, context.getString(R.string.download_cancel), WorkManager.getInstance(context).createCancelPendingIntent(id))
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_TRACK_ID = "track_id"
        const val KEY_UPGRADE = "upgrade_quality"
        /** An automatic run (not the user's button): only the accounts with auto-download on. */
        const val KEY_AUTO = "auto"
        /** Only this account's (`AccountId.value`). */
        const val KEY_ACCOUNT = "account"
        /** The run's number, for an account's "Cancel". */
        const val KEY_SEQUENCE = "sequence"

        /** In the finished job's output: how many were downloaded, how many could not be. */
        const val KEY_DONE = "done"
        const val KEY_FAILED = "failed"
        private const val CHANNEL_ID = "yandex_music_lite_downloads"
        private const val NOTIFICATION_ID = 4201
    }
}
