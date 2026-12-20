package org.tegro.yamp.data.download

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the connection counts as back ([networkBack]), in virtual time: only an online that settles after an offline, once per return. */
class NetworkBackTest {
    private val settle = 5_000L

    /** Feeds [states] (a state, then the milliseconds to wait) and returns the times at which a return was seen. */
    private fun kotlinx.coroutines.test.TestScope.returns(vararg states: Pair<Boolean, Long>, tail: Long = 10_000): List<Long> {
        val source = MutableSharedFlow<Boolean>(extraBufferCapacity = 32)
        val seen = mutableListOf<Long>()
        backgroundScope.launch { source.networkBack(settle).collect { seen += testScheduler.currentTime } }
        runCurrent()
        for ((state, wait) in states) {
            source.tryEmit(state)
            advanceTimeBy(wait)
        }
        advanceTimeBy(tail)
        return seen
    }

    @Test
    fun offlineThenOnlineIsOneReturnAfterTheSettleTime() = runTest {
        assertEquals(listOf(1_000L + settle), returns(false to 1_000, true to 0))
    }

    @Test
    fun onlineAtTheStartIsNoReturn() = runTest {
        assertEquals(emptyList<Long>(), returns(true to 1_000))
    }

    @Test
    fun staysOfflineIsNoReturn() = runTest {
        assertEquals(emptyList<Long>(), returns(false to 1_000, false to 60_000))
    }

    @Test
    fun aFlappingConnectionIsOneReturnAfterItHasHeld() = runTest {
        val seen = returns(false to 100, true to 100, false to 100, true to 100, false to 100, true to 100)
        assertEquals(1, seen.size)
        // from the last change, not from the first
        assertEquals(500L + settle, seen.single())
    }

    @Test
    fun backAndGoneAgainBeforeItHeldIsNoReturnUntilItHolds() = runTest {
        // up for 1 s, down again: that return never settled; the next one does
        val seen = returns(false to 100, true to 1_000, false to 10_000, true to 0)
        assertEquals(listOf(100L + 1_000 + 10_000 + settle), seen)
    }

    @Test
    fun twoOutagesAreTwoReturns() = runTest {
        val seen = returns(false to 1_000, true to 20_000, false to 1_000, true to 0)
        assertEquals(2, seen.size)
    }
}
