package org.tegro.yamp.data.download

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The image loader's lookups as the journal shows them ([CoverLookupStats]): the first miss of each key per reason with a key tag and no
 * URL, a per-reason budget of distinct keys, and at most one counter line per period, only when a counter moved. Virtual time; fake hosts.
 */
class CoverLookupStatsTest {
    private fun url(id: Int, px: Int = 400, host: String = "https://media.example.test") =
        "$host/Items/item$id/Images/Primary?fillWidth=$px&fillHeight=$px&tag=t$id"

    private val lines = mutableListOf<String>()

    @Test
    fun theFirstMissOfAKeyIsOneLineWhateverItsSizeOrHost() = runTest {
        val stats = CoverLookupStats({ lines += it }, backgroundScope)
        stats.noEntry(url(1))
        stats.noEntry(url(1))
        stats.noEntry(url(1, px = 1000))
        stats.noEntry(url(1, host = "http://192.0.2.1:8096"))
        stats.noEntry(url(2))
        runCurrent()

        assertEquals(2, lines.size)
        assertTrue(lines.toString(), lines.all { Regex("miss no-entry key#[0-9a-f]{8}").matches(it) })
        assertTrue("two different keys", lines[0] != lines[1])
    }

    @Test
    fun aMissWithAnotherReasonIsItsOwnLine() = runTest {
        val stats = CoverLookupStats({ lines += it }, backgroundScope)
        stats.noEntry(url(1))
        stats.fileMissing(url(1))
        stats.fileMissing(url(1, px = 200))
        runCurrent()

        val tag = lines[0].substringAfterLast(' ')
        assertEquals(listOf("miss no-entry $tag", "miss file-missing $tag"), lines)
    }

    @Test
    fun eachReasonShowsAtMostThirtyKeysSoStreamedCoversCannotHideAMissingFile() = runTest {
        val stats = CoverLookupStats({ lines += it }, backgroundScope)
        for (id in 1..200) stats.noEntry(url(id))
        stats.fileMissing(url(500))
        runCurrent()

        assertEquals(CoverLookupStats.MAX_KEYS, lines.count { it.startsWith("miss no-entry") })
        assertEquals(1, lines.count { it.startsWith("miss file-missing") })
        // and the budget is spent only on distinct keys
        val again = lines.size
        for (id in 1..200) stats.noEntry(url(id))
        runCurrent()
        assertEquals(again, lines.size)
    }

    @Test
    fun theCountersAreOneLinePerPeriodAndOnlyWhenTheyMoved() = runTest {
        val stats = CoverLookupStats({ lines += it }, backgroundScope, periodMs = 60_000)
        repeat(40) { stats.hit() }
        repeat(12) { stats.noEntry(url(1)) }
        stats.fileMissing(url(2))
        runCurrent()
        lines.clear()

        advanceTimeBy(60_001)
        assertEquals(listOf("lookups 60s: hit 40, no-entry 12, file-missing 1"), lines)

        // a quiet minute says nothing
        advanceTimeBy(60_000)
        assertEquals(1, lines.size)

        // the next line counts what is new
        stats.hit()
        stats.hit()
        advanceTimeBy(60_000)
        assertEquals("lookups 60s: hit 2, no-entry 0, file-missing 0", lines.last())
        assertEquals(2, lines.size)
    }

    @Test
    fun nothingIsWrittenBeforeTheFirstLookupAndNoUrlEverIs() = runTest {
        val stats = CoverLookupStats({ lines += it }, backgroundScope)
        advanceTimeBy(300_000)
        assertTrue(lines.isEmpty())

        stats.noEntry(url(7, host = "https://secret.example.test:8096"))
        stats.fileMissing(url(8))
        advanceTimeBy(60_001)
        assertTrue(lines.toString(), lines.none { "example" in it || "item" in it || "Items" in it || "tag" in it || "8096" in it })
        assertTrue(lines.toString(), lines.last().startsWith("lookups 60s:"))
    }

    @Test
    fun flushIsWhatTheTimerCalls() = runTest {
        val stats = CoverLookupStats({ lines += it }, backgroundScope)
        stats.hit()
        stats.flush()
        stats.flush()
        assertEquals(listOf("lookups 60s: hit 1, no-entry 0, file-missing 0"), lines)
    }
}
