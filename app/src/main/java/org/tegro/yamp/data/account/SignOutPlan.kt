package org.tegro.yamp.data.account

import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.PlayQueue

/** Where playback goes when the playing queue's account is gone (D62, D116), apart from the work, so it can be checked on its own. */
internal object SignOutPlan {
    sealed interface Fallback {
        /** A queue a staying account already has. */
        data class Queue(val queueId: Long) : Fallback

        /** No staying account has a queue: this account's default one, made if need be. */
        data class DefaultQueue(val account: AccountId) : Fallback
    }

    /**
     * A sign-out of the playing account, or a stranded queue at start: the most recently updated queue among the
     * [staying] accounts, of any provider; else the first of [staying] — which is in the account order — with its
     * default queue; null when none stays. A queue of a signed-out account is never chosen, nor is an offline mix: the
     * app made it for a time without a connection.
     */
    fun fallback(queues: List<PlayQueue>, staying: List<AccountId>): Fallback? {
        val keys = staying.mapTo(HashSet()) { it.value }
        val latest = queues.filter { it.account in keys && it.origin != PlaybackController.OFFLINE_MIX_ORIGIN }.maxByOrNull { it.updatedAt }
        return latest?.let { Fallback.Queue(it.id) } ?: staying.firstOrNull()?.let(Fallback::DefaultQueue)
    }
}
