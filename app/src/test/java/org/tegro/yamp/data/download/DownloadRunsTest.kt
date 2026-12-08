package org.tegro.yamp.data.download

import androidx.work.WorkInfo.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId

/** The download queue as its work's tags tell it (5a-5): what is already queued, and each account's own state. */
class DownloadRunsTest {
    private val a = AccountId.yandex("301").value
    private val b = AccountId.yandex("302").value

    private fun run(state: State, account: String? = null, auto: Boolean = false, sequence: Long = 5) =
        QueuedRun(state, account, auto, sequence)

    @Test
    fun theTagsSayWhoseRunItIs() {
        val tags = QueuedRun.tags(AccountId(b), auto = true, sequence = 7).toSet() + "org.tegro.yamp.SomeWorker"
        assertEquals(QueuedRun(State.BLOCKED, b, true, 7), QueuedRun.of(State.BLOCKED, tags))
        assertEquals("work queued by the version before", QueuedRun(State.ENQUEUED, null, false, 0), QueuedRun.of(State.ENQUEUED, setOf("x")))
    }

    @Test
    fun aRunNotStartedYetCoversTheSameRequest() {
        assertTrue(alreadyQueued(listOf(run(State.BLOCKED, auto = true)), null, auto = true, cancelled = emptyMap()))
        assertTrue("the user's run covers an automatic one", alreadyQueued(listOf(run(State.ENQUEUED)), null, auto = true, cancelled = emptyMap()))
        assertFalse("an automatic one doesn't cover the user's", alreadyQueued(listOf(run(State.BLOCKED, auto = true)), null, false, emptyMap()))
        assertFalse("a started one has made its list", alreadyQueued(listOf(run(State.RUNNING)), null, false, emptyMap()))
        assertFalse(alreadyQueued(listOf(run(State.SUCCEEDED)), null, false, emptyMap()))
        assertFalse("another account's", alreadyQueued(listOf(run(State.BLOCKED, a)), b, false, emptyMap()))
        assertFalse("cut short by a later Cancel", alreadyQueued(listOf(run(State.BLOCKED)), null, false, mapOf(b to 9L)))
        assertTrue(alreadyQueued(listOf(run(State.BLOCKED, sequence = 10)), null, false, mapOf(b to 9L)))
    }

    @Test
    fun anAccountWaitsForItsQueuedRunOnly() {
        val running = RunProgress(1, mapOf(a to AccountDownload(0, 3, true)))
        val queue = listOf(run(State.RUNNING, a, sequence = 1), run(State.BLOCKED, b, sequence = 2))
        assertEquals(DownloadQueueState.RUNNING, accountStateOf(a, queue, running, emptyMap()))
        assertEquals(DownloadQueueState.WAITING, accountStateOf(b, queue, running, emptyMap()))
        assertEquals("B's Cancel", DownloadQueueState.IDLE, accountStateOf(b, queue, running, mapOf(b to 3L)))
        assertEquals("A is not touched by it", DownloadQueueState.RUNNING, accountStateOf(a, queue, running, mapOf(b to 3L)))
        assertEquals("A's Cancel stops its mark at once", DownloadQueueState.IDLE, accountStateOf(a, queue, running, mapOf(a to 3L)))
        assertNull(accountProgressOf(a, running, mapOf(a to 3L)))
        assertEquals(3, accountProgressOf(a, running, emptyMap())?.total)
        assertNull(accountProgressOf(b, running, emptyMap()))
    }

    @Test
    fun aQueuedRunOfEveryAccountMakesEachWaitWhenTheUserAskedForIt() {
        assertEquals(DownloadQueueState.WAITING, accountStateOf(a, listOf(run(State.ENQUEUED)), null, emptyMap()))
        assertEquals(DownloadQueueState.IDLE, accountStateOf(a, listOf(run(State.ENQUEUED, auto = true)), null, emptyMap()))
        assertEquals(DownloadQueueState.IDLE, accountStateOf(a, listOf(run(State.SUCCEEDED)), null, emptyMap()))
    }

    @Test
    fun aQueuedRunOfACancelledAccountIsNotShownAsWaiting() {
        val cancelled = mapOf(b to 9L)
        assertTrue(run(State.ENQUEUED, b).cancelledWhole(cancelled))
        assertFalse(run(State.ENQUEUED, a).cancelledWhole(cancelled))
        assertFalse("a run of every account goes on for the others", run(State.ENQUEUED).cancelledWhole(cancelled))
    }
}
