package org.tegro.yamp.data.account

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.domain.queue.PlayQueue

/** The decisions of a sign-out (D62), apart from the work, so they can be checked on their own. */
internal object SignOutPlan {
    /** Rank the stored queues before creating any missing entry queues. Edits count, not just listens. */
    fun fallback(staying: List<AccountId>, queues: List<PlayQueue>): PlayQueue? {
        val order = staying.mapIndexed { index, id -> id.value to index }.toMap()
        return queues.filter { it.account in order && it.origin != PlaybackController.OFFLINE_MIX_ORIGIN }
            .minWithOrNull(compareByDescending<PlayQueue> { it.updatedAt }
                .thenBy { order[it.account] }.thenBy { it.sortOrder }.thenBy { it.id })
    }
}
