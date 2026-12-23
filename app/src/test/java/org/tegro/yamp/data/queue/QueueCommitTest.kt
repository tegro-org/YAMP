package org.tegro.yamp.data.queue

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridge
import org.tegro.yamp.di.DefaultDispatchers
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.QueueStore
import org.tegro.yamp.domain.queue.TrackRef

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class QueueCommitTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val a = AccountId.jellyfin("home", "alex")
    private val b = AccountId.jellyfin("home", "sam")
    private val song = Track(TrackRef.of("jellyfin@home", "song"), "Song", emptyList(), null, null, null, false)

    private suspend fun database(test: suspend (QueueManager, Gate, CoroutineScope) -> Unit) {
        val db = Room.databaseBuilder(context, CacheDatabase::class.java, "rollback.db").build()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val store = Gate(RoomQueueStore(db))
            test(QueueManager(store, QueueTrackBridge(db.dao(), Json), scope, DefaultDispatchers), store, scope)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            db.close()
        }
    }

    private class Gate(private val room: RoomQueueStore) : QueueStore by room {
        var before: () -> Unit = {}
        var after: () -> Unit = {}
        override suspend fun <T> atomic(block: suspend () -> T): T =
            room.atomic { block().also { before() } }.also { after() }
    }

    @Test fun failedCommit() = rollback(IllegalStateException("rollback"))
    @Test fun cancelledCommit() = rollback(CancellationException("cancelled"))

    private fun rollback(failure: Exception) = runBlocking {
        var first = 0L
        var second = 0L
        database { queues, gate, scope ->
            queues.load()
            first = queues.playList(a, listOf(song), 0, "Library", "A", null, false) { true }!!.queue.id
            second = queues.playList(b, listOf(song, song), 1, "Library", "B", 4100L, false) { true }!!.queue.id
            queues.switchTo(first, 2500L)
            val seen = mutableListOf<Long?>()
            val collector = scope.launch(Dispatchers.Unconfined) { queues.active.collect { seen.add(it?.queue?.id) } }
            gate.before = { throw failure }
            val error = runCatching { queues.switchTo(second, 9999L) }.exceptionOrNull()
            assertEquals(failure.message, error?.message)
            collector.cancelAndJoin()
            assertEquals(listOf(first), seen)
            assertEquals(first, queues.active.value?.queue?.id)
        }
        database { queues, gate, _ ->
            gate.before = { throw failure }
            assertTrue(runCatching { queues.load() }.isFailure)
            assertFalse(queues.loaded.value)
            assertEquals(null, queues.active.value)
            gate.before = {}
            queues.load()
            assertEquals(first, queues.active.value?.queue?.id)
            assertEquals(4100L, queues.queue(first)?.positionMs)
            assertEquals(2500L, queues.queue(second)?.positionMs)
            queues.switchTo(second, 4100L)
            assertEquals(1, queues.active.value?.cursorIndex)
            assertEquals(2, queues.active.value?.size)
        }
    }

    @Test fun cancellationAfterCommitKeepsTheCommittedSelection() = runBlocking {
        database { queues, gate, scope ->
            val request = scope.launch {
                val caller = coroutineContext.job
                gate.after = { caller.cancel() }
                queues.playList(a, listOf(song), 0, "Library", "A", null, false) { true }
            }
            request.join()
            assertTrue(request.isCancelled)
            assertEquals(a.value, queues.active.value?.queue?.account)
        }
        database { queues, _, _ ->
            queues.load()
            assertEquals(a.value, queues.active.value?.queue?.account)
        }
    }
}
