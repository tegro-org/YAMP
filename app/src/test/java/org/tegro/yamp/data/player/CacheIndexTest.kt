package org.tegro.yamp.data.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure parts of the Playback cache's index (docs/playback-cache.md): which copy is better, and who goes first. */
class CacheIndexTest {

    @Test
    fun aKeyIsTakenApartIntoAccountTrackAndQuality() {
        val parsed = CacheQuality.parse("jellyfin@host/user|abc|direct:flac-ogg")!!
        assertEquals("jellyfin@host/user", parsed.account)
        assertEquals("abc", parsed.trackId)
        assertEquals("direct:flac-ogg", parsed.quality)
        assertEquals("jellyfin@host/user|abc|", parsed.prefix)
        assertNull(CacheQuality.parse("nokey"))
        assertNull(CacheQuality.parse("a|b"))
    }

    @Test
    fun yandexQualitiesRankLosslessThenBitrateThenAacOverMp3() {
        assertTrue(CacheQuality.isBetter("flac-1411", "mp3-320"))
        assertTrue(CacheQuality.isBetter("flac-mp4-1411", "aac-256"))
        assertTrue(CacheQuality.isBetter("mp3-320", "aac-192"))
        assertTrue(CacheQuality.isBetter("aac-192", "mp3-192"))
        assertFalse(CacheQuality.isBetter("mp3-192", "aac-192"))
        assertFalse(CacheQuality.isBetter("mp3-320", "mp3-320"))
        assertTrue(CacheQuality.isBetter("mp3-128", "default"))
    }

    @Test
    fun jellyfinDirectBeatsLossyAndAHigherLossyBeatsALowerOne() {
        assertTrue(CacheQuality.isBetter("direct", "lossy-320"))
        assertTrue(CacheQuality.isBetter("lossy-320", "lossy-128"))
        assertFalse(CacheQuality.isBetter("lossy-128", "lossy-320"))
    }

    @Test
    fun aConvertedStreamsSuffixDoesNotChangeTheRank() {
        assertEquals(CacheQuality.rank("direct"), CacheQuality.rank("direct:flac-ogg"))
        assertFalse(CacheQuality.isBetter("direct:flac-ogg", "direct"))
        assertFalse(CacheQuality.isBetter("direct", "direct:flac-ogg"))
    }

    @Test
    fun onlyAFlacIsLosslessAndAPlainDirectIsNot() {
        assertTrue(CacheQuality.isLossless("flac-1411"))
        assertTrue(CacheQuality.isLossless("flac-mp4-1411"))
        assertTrue(CacheQuality.isLossless("direct:flac-ogg"))
        assertFalse(CacheQuality.isLossless("direct"))
        assertFalse(CacheQuality.isLossless("mp3-320"))
        assertFalse(CacheQuality.isLossless("lossy-320"))
    }

    private fun entry(track: String, added: Long, played: Long? = null, quality: String = "mp3-320") =
        CachedTrack("a", track, "a|$track|$quality", 100L, added, played)

    private fun pick(
        keys: List<String>,
        entries: List<CachedTrack>,
        busy: Set<String> = emptySet(),
        upcoming: Map<String, Int> = emptyMap(),
        allowUpcoming: Boolean = false,
        everything: Boolean = false,
        touched: Map<String, Long> = emptyMap()
    ) = EvictionPolicy.pick(
        keys.associateWith { EvictionPolicy.KeyStat(100L, touched[it] ?: 0L) },
        { prefix -> entries.firstOrNull { it.prefix == prefix } },
        { it in busy }, upcoming, allowUpcoming, everything, emptySet()
    )

    @Test
    fun playedFirstThenNeverPlayedOldestWrittenFirst() {
        val entries = listOf(entry("1", added = 1), entry("2", added = 2), entry("3", added = 3, played = 50), entry("4", added = 4, played = 40))
        val keys = entries.map { it.key }
        assertEquals(listOf("a|4|mp3-320"), pick(keys, entries)!!.keys)
        assertEquals(listOf("a|3|mp3-320"), pick(keys - "a|4|mp3-320", entries)!!.keys)
        assertEquals(listOf("a|1|mp3-320"), pick(keys - setOf("a|4|mp3-320", "a|3|mp3-320"), entries)!!.keys)
    }

    @Test
    fun anotherKeyOfATrackWithACompleteOneGoesBeforeEverything() {
        val entries = listOf(entry("1", added = 1, played = 5), entry("2", added = 2))
        val keys = listOf("a|1|mp3-320", "a|1|flac-1411", "a|2|mp3-320")
        val victim = pick(keys, entries)!!
        assertEquals(listOf("a|1|flac-1411"), victim.keys)
    }

    @Test
    fun aBusyKeyIsNeverTakenUnlessTheCacheIsOff() {
        val entries = listOf(entry("1", added = 1), entry("2", added = 2))
        val keys = entries.map { it.key }
        assertEquals(listOf("a|2|mp3-320"), pick(keys, entries, busy = setOf("a|1|mp3-320"))!!.keys)
        assertNull(pick(keys, entries, busy = keys.toSet()))
        assertTrue(pick(keys, entries, busy = keys.toSet(), everything = true) != null)
    }

    @Test
    fun upcomingTracksGoLastFurthestFirstAndOnlyForAPlayingStream() {
        val entries = (1..5).map { entry(it.toString(), added = it.toLong()) }
        val keys = entries.map { it.key }
        val upcoming = mapOf("a|1|" to 0, "a|2|" to 1, "a|3|" to 2, "a|4|" to 3)
        // Not upcoming first
        assertEquals(listOf("a|5|mp3-320"), pick(keys, entries, upcoming = upcoming, allowUpcoming = true)!!.keys)
        // Then, for a playing stream, the furthest upcoming one: never the playing (0) and the next (1)
        val left = keys - "a|5|mp3-320"
        assertNull("not for a keeper's write", pick(left, entries, upcoming = upcoming, allowUpcoming = false))
        assertEquals(listOf("a|4|mp3-320"), pick(left, entries, upcoming = upcoming, allowUpcoming = true)!!.keys)
        assertEquals(listOf("a|3|mp3-320"), pick(left - "a|4|mp3-320", entries, upcoming = upcoming, allowUpcoming = true)!!.keys)
        assertNull("the playing and the next track stay", pick(listOf("a|1|mp3-320", "a|2|mp3-320"), entries, upcoming = upcoming, allowUpcoming = true))
    }

    @Test
    fun aKeyWithNoCompleteCopyGoesWithTheUnplayedByWhenItWasTouched() {
        val entries = listOf(entry("1", added = 100))
        val keys = listOf("a|1|mp3-320", "a|2|mp3-320", "k")
        val touched = mapOf("a|2|mp3-320" to 50L, "k" to 200L)
        assertEquals(listOf("a|2|mp3-320"), pick(keys, entries, touched = touched)!!.keys)
        assertEquals(listOf("a|1|mp3-320"), pick(keys - "a|2|mp3-320", entries, touched = touched)!!.keys)
    }

    // 5a-6, step 8: a row greyed offline asks again when the cache's set of complete tracks moves

    @Test
    fun theVersionTicksOnEveryChangeOfTheCompleteSetAndOnNothingElse() {
        val index = CacheIndex()
        val entry = CachedTrack("yandex:1", "7", "yandex:1|7|mp3-320", 10, added = 1)
        assertEquals(0, index.version.value)

        index.put(entry)
        assertEquals(1, index.version.value)

        assertFalse("a stale key drops nothing", index.removeKey(entry.prefix, "yandex:1|7|mp3-128"))
        assertEquals(1, index.version.value)
        assertTrue(index.removeKey(entry.prefix, entry.key))
        assertEquals(2, index.version.value)

        index.put(entry)
        index.removeIf { false }
        assertEquals("removing nothing does not tick", 3, index.version.value)
        index.removeIf { true }
        assertEquals(4, index.version.value)
        index.clear()
        assertEquals(5, index.version.value)
    }
}
