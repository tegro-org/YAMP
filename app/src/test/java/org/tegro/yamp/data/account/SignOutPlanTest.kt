package org.tegro.yamp.data.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind

/** Phase 2a step 7 (D62): where playback goes on a sign-out, and which downloads leave with the account. */
class SignOutPlanTest {
    private val anna = AccountId.yandex("1001")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val device = AccountId.local()
    private val wave = PlayQueue(1L, "Wave", QueueKind.WAVE, account = anna.value, updatedAt = 10L)
    private val album = PlayQueue(2L, "Album", QueueKind.STATIC, account = home.value, updatedAt = 20L)
    private val road = PlayQueue(3L, "Road", QueueKind.STATIC, account = device.value, updatedAt = 30L)

    @Test
    fun theLastUpdateWinsAcrossProviders() {
        assertEquals(road, SignOutPlan.fallback(listOf(anna, home, device), listOf(wave, album, road)))
        assertEquals(album, SignOutPlan.fallback(listOf(anna, home), listOf(wave, album, road)))
    }

    @Test
    fun aRemovedOwnerOrGeneratedMixCannotTakeOver() {
        val mix = album.copy(origin = PlaybackController.OFFLINE_MIX_ORIGIN)
        assertEquals(wave, SignOutPlan.fallback(listOf(home, anna), listOf(wave, mix, road)))
        assertNull(SignOutPlan.fallback(listOf(home), listOf(mix, road)))
    }

    @Test
    fun theLastAccountLeavingLeavesNoQueueActive() {
        assertNull(SignOutPlan.fallback(emptyList(), listOf(road, wave)))
    }

    @Test
    fun tiesUseAccountOrderBeforeQueueOrderAndId() {
        val earlier = road.copy(id = 5, sortOrder = -1)
        val tied = listOf(road, earlier.copy(id = 6), album.copy(updatedAt = 30), earlier)
        assertEquals(earlier, SignOutPlan.fallback(listOf(device, home), tied))
        assertEquals(album.id, SignOutPlan.fallback(listOf(home, device), tied)?.id)
    }

    @Test
    fun unknownOwnersNeverTakeOver() {
        assertNull(SignOutPlan.fallback(listOf(anna), listOf(road.copy(account = null))))
    }
}
