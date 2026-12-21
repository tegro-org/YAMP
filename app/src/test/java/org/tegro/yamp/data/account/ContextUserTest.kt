package org.tegro.yamp.data.account

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridgeApi
import org.tegro.yamp.data.queue.FakeQueueStore
import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.queue.QueueEntry

class ContextUserTest {
    @Test
    fun aMissingQueueOrRemovedOwnerHasNoFallbackEvenWithAnotherLogin() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = object : DispatcherProvider {
            override val main = dispatcher
            override val io = dispatcher
            override val default = dispatcher
        }
        val bridge = object : QueueTrackBridgeApi {
            override suspend fun remember(tracks: List<Track>) = Unit
            override suspend fun recall(entries: List<QueueEntry>) = emptyList<Track>()
        }
        val queues = QueueManager(FakeQueueStore(), bridge, backgroundScope, dispatchers)
        val auth = FakeAuthRepository()
        val other = UserAccount(uid = "2", token = "second")
        auth.saveOrUpdateAccount(other)
        val context = AccountContext(auth, queues)
        queues.load()
        assertNull(context.queueOwner())
        val queue = queues.create("Second", account = other.accountId().value)
        queues.switchTo(queue.id, null)
        assertEquals(other.accountId(), context.queueOwner())
        auth.removeAccount(other.uid)
        assertNull(context.queueOwner())
    }
}
