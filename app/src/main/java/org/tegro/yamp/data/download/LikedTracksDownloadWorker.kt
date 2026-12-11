package org.tegro.yamp.data.download

import android.content.Context
import androidx.work.WorkerParameters
import org.tegro.yamp.domain.account.AccountId

/**
 * Work queued by an older build (a likes run, one account's, one liked track) and the quality upgrade, which is not an item
 * and keeps its own work and Cancel. Older work is a likes reconcile for what it names, then the queue ([LikedDownloads.run]):
 * it must not crash, be lost or download outside the rules. New downloads are [ItemDownloadWorker]'s. The input keys are those
 * of the older builds.
 */
class LikedTracksDownloadWorker(
    context: Context,
    params: WorkerParameters
) : ItemDownloadWorker(context, params) {

    override val upgrade: Boolean get() = inputData.getBoolean(KEY_UPGRADE, false)

    override suspend fun download(onFile: suspend (Int, Int, String) -> Unit): DownloadOutcome {
        val request = DownloadRequest(
            account = inputData.getString(KEY_ACCOUNT)?.let(::AccountId),
            auto = inputData.getBoolean(KEY_AUTO, false),
            upgrade = upgrade,
            trackId = inputData.getString(KEY_TRACK_ID),
            sequence = inputData.getLong(KEY_SEQUENCE, 0L)
        )
        return deps.likedDownloads().run(request, onFile)
    }

    companion object {
        const val KEY_TRACK_ID = "track_id"
        const val KEY_UPGRADE = "upgrade_quality"

        /** An automatic run (not the user's button): only the accounts with auto-download on. */
        const val KEY_AUTO = "auto"

        /** Only this account's (`AccountId.value`). */
        const val KEY_ACCOUNT = "account"

        /** The run's number, for an account's "Cancel" of an older build. */
        const val KEY_SEQUENCE = "sequence"
    }
}
