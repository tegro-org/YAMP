package org.tegro.yamp.data.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind

/** D62, D116 (docs/phase-11-equall-accounts-v2.md §3.3): where playback goes when the playing account is gone. */
class SignOutPlanTest {
    private val anna = AccountId.yandex("1001")
    private val rock = AccountId.yandex("2002")
    private val home = AccountId.jellyfin("srv1", "u1")

    private fun queue(id: Long, account: AccountId?, updatedAt: Long, kind: QueueKind = QueueKind.STATIC) =
        PlayQueue(id = id, name = "q$id", kind = kind, account = account?.value, updatedAt = updatedAt)

    @Test
    fun theMostRecentlyUpdatedQueueOfAStayingAccountTakesOverWhateverItsProvider() {
        val queues = listOf(queue(1, anna, 10, QueueKind.WAVE), queue(2, home, 30), queue(3, anna, 20))

        assertEquals(SignOutPlan.Fallback.Queue(2), SignOutPlan.fallback(queues, listOf(anna, home)))
        assertEquals(SignOutPlan.Fallback.Queue(3), SignOutPlan.fallback(queues, listOf(anna)))
    }

    @Test
    fun aQueueOfASignedOutAccountIsNeverChosen() {
        val queues = listOf(queue(1, rock, 99), queue(2, null, 98), queue(3, anna, 1))

        assertEquals(SignOutPlan.Fallback.Queue(3), SignOutPlan.fallback(queues, listOf(anna, home)))
    }

    @Test
    fun withNoStayingQueueTheFirstAccountInOrderTakesItsDefaultQueue() {
        val queues = listOf(queue(1, rock, 99))

        assertEquals(SignOutPlan.Fallback.DefaultQueue(home), SignOutPlan.fallback(queues, listOf(home, anna)))
        assertEquals(SignOutPlan.Fallback.DefaultQueue(anna), SignOutPlan.fallback(queues, listOf(anna, home)))
    }

    @Test
    fun anOfflineMixIsNeverTheFallback() {
        val mix = queue(2, home, 99).copy(origin = org.tegro.yamp.data.player.PlaybackController.OFFLINE_MIX_ORIGIN)

        assertEquals(SignOutPlan.Fallback.Queue(1), SignOutPlan.fallback(listOf(queue(1, anna, 1), mix), listOf(anna, home)))
        assertEquals(SignOutPlan.Fallback.DefaultQueue(home), SignOutPlan.fallback(listOf(mix), listOf(home)))
    }

    @Test
    fun theLastAccountLeavingLeavesNoQueueActive() {
        assertNull(SignOutPlan.fallback(listOf(queue(1, anna, 5)), emptyList()))
    }
}
