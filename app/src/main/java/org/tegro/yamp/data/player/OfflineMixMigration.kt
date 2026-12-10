package org.tegro.yamp.data.player

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.tegro.yamp.R
import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.domain.queue.QueueSummary
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one-time rename of the offline mix queue (5a-6, docs/downloads.md, "Upgrade and side effects"): the queue was called
 * «Что есть на устройстве» (one text in every language), it is «Офлайн-микс» / "Offline mix" now. A queue made by an older build is
 * renamed once, **unless the user gave it a name of their own** (any name but the old one). Done once per install (a flag), so a user
 * who later chooses the old name again keeps it. The queue stays what it was otherwise: it still belongs to the account that made it,
 * and is refilled with its own account's tracks when that account next uses its mix.
 */
@Singleton
class OfflineMixMigration internal constructor(
    private val queues: QueueManager,
    private val newName: () -> String,
    private val done: () -> Boolean,
    private val markDone: () -> Unit
) {
    @Inject
    constructor(@ApplicationContext context: Context, queues: QueueManager) : this(
        queues,
        { context.getString(R.string.queue_offline_mix_name) },
        { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false) },
        { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY, true) } }
    )

    /** Waits for the queues to be read, renames the ones that still carry the old name; true when it did the pass. Runs on IO. */
    suspend fun run(): Boolean {
        if (done()) return false
        // The queue list is a flow that starts empty: no queue at all within the wait means none to rename, and the pass is tried again next start
        val all = withTimeoutOrNull(WAIT_MS) { queues.queues.first { it.isNotEmpty() } } ?: return false
        renamed(all).forEach { queues.rename(it.queue.id, newName()) }
        markDone()
        return true
    }

    companion object {
        private const val PREFS = "offline_mix"
        private const val KEY = "renamed"
        private const val WAIT_MS = 20_000L

        /** What the queue was called before 5a-6, in every language. */
        const val LEGACY_NAME = "Что есть на устройстве"

        /** The mix queues of [all] that still have the old name: the ones a user renamed are left. */
        fun renamed(all: List<QueueSummary>): List<QueueSummary> =
            all.filter { it.queue.origin == PlaybackController.OFFLINE_MIX_ORIGIN && it.queue.name == LEGACY_NAME }
    }
}
