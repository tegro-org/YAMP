package org.tegro.yamp.data.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind

/**
 * The context account (Phase 11 §3.3, D116) is derived from the queues and the account list, never from a stored "active
 * account": the active Yandex queue's account, else the most recently updated Yandex queue's, else the first Yandex account in
 * the user's order that may play, else none.
 */
class ContextUserTest {
    private val anna = AccountId.yandex("1001")
    private val rock = AccountId.yandex("2002")
    private val boris = AccountId.yandex("3003")
    private val home = AccountId.jellyfin("srv1", "u1")

    private fun queue(id: Long, account: AccountId?, updatedAt: Long, kind: QueueKind = QueueKind.STATIC) =
        PlayQueue(id = id, name = "q$id", kind = kind, account = account?.value, updatedAt = updatedAt)

    @Test
    fun theActiveQueuesAccountWinsWhateverWasUpdatedLast() {
        val queues = listOf(queue(1, anna, 10), queue(2, rock, 99))

        assertEquals(anna, lastUsedYandexOf(anna.value, listOf(anna, rock), queues, emptySet()))
    }

    @Test
    fun withAJellyfinQueueActiveItIsTheAccountOfTheMostRecentlyUpdatedYandexQueue() {
        val queues = listOf(queue(1, anna, 10), queue(2, rock, 30, QueueKind.WAVE), queue(3, home, 99), queue(4, anna, 20))

        assertEquals(rock, lastUsedYandexOf(home.value, listOf(anna, rock), queues, emptySet()))
        // and with no queue active at all
        assertEquals(rock, lastUsedYandexOf(null, listOf(anna, rock), queues, emptySet()))
    }

    @Test
    fun aQueueOfASignedOutAccountGivesNoContextAndIsNeverCounted() {
        val queues = listOf(queue(1, boris, 99), queue(2, anna, 5))

        assertEquals("a removed account's queue is not the active one", anna, lastUsedYandexOf(boris.value, listOf(anna, rock), queues, emptySet()))
        assertEquals("nor the most recent", anna, lastUsedYandexOf(null, listOf(anna, rock), queues, emptySet()))
    }

    @Test
    fun aTieGoesToTheAccountEarlierInTheUsersOrder() {
        val queues = listOf(queue(1, rock, 10), queue(2, anna, 10))

        assertEquals(rock, lastUsedYandexOf(null, listOf(rock, anna), queues, emptySet()))
        assertEquals(anna, lastUsedYandexOf(null, listOf(anna, rock), queues, emptySet()))
    }

    @Test
    fun withNoYandexQueueItIsTheFirstAccountInOrderThatMayPlay() {
        val queues = listOf(queue(1, home, 50))

        assertEquals(rock, lastUsedYandexOf(home.value, listOf(rock, anna), queues, emptySet()))
        assertEquals("no Plus is skipped (D101)", anna, lastUsedYandexOf(home.value, listOf(rock, anna), queues, setOf(rock.value)))
    }

    @Test
    fun theMostRecentQueueIsNotFilteredByPlusOnlyTheLastFallbackIs() {
        val queues = listOf(queue(1, rock, 50), queue(2, anna, 10))

        assertEquals(rock, lastUsedYandexOf(null, listOf(anna, rock), queues, setOf(rock.value)))
    }

    @Test
    fun withNoYandexAccountOrOnlyRefusedOnesThereIsNone() {
        assertNull(lastUsedYandexOf(null, emptyList(), listOf(queue(1, home, 5)), emptySet()))
        assertNull(lastUsedYandexOf(null, listOf(anna), emptyList(), setOf(anna.value)))
    }

    @Test
    fun theUsersOrderListsKnownAccountsFirstAndTheRestAfterThem() {
        assertEquals(listOf(rock, anna, boris), inUserOrder(listOf(anna, rock, boris), listOf(home, rock, anna)))
    }
}
