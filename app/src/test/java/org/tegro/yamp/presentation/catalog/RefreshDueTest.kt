package org.tegro.yamp.presentation.catalog

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshDueTest {
    @Test
    fun `the first visit asks`() {
        assertTrue(refreshDue(0L, 1_000L))
    }

    @Test
    fun `inside the ttl the data is fresh`() {
        val last = 1_000L
        assertFalse(refreshDue(last, last + REFRESH_TTL_MS - 1))
    }

    @Test
    fun `the ttl itself refreshes`() {
        val last = 1_000L
        assertTrue(refreshDue(last, last + REFRESH_TTL_MS))
    }
}
