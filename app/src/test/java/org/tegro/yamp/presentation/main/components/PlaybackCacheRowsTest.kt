package org.tegro.yamp.presentation.main.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.R
import org.tegro.yamp.domain.repository.SettingsRepository

/** The Playback cache row on Settings → Storage: every size says what it holds (docs/playback-cache.md, "Settings UI and strings"). */
class PlaybackCacheRowsTest {

    @Test
    fun everySizeHasItsOwnDescription() {
        val lines = SettingsRepository.STREAM_CACHE_SIZES_MB.map { playbackCacheEstimateRes(it) }
        assertEquals("one line per size, none shared", lines.size, lines.toSet().size)
    }

    @Test
    fun theFiniteSizesDescribeTheirTracksAndOffAndUnlimitedSayWhatTheyAre() {
        assertEquals(R.string.settings_playback_cache_estimate_off, playbackCacheEstimateRes(0))
        assertEquals(R.string.settings_playback_cache_estimate_1, playbackCacheEstimateRes(1024))
        assertEquals(R.string.settings_playback_cache_estimate_5, playbackCacheEstimateRes(5120))
        assertEquals(R.string.settings_playback_cache_estimate_10, playbackCacheEstimateRes(10240))
        assertEquals(R.string.settings_playback_cache_estimate_20, playbackCacheEstimateRes(20480))
        assertEquals(R.string.settings_playback_cache_unlimited_hint, playbackCacheEstimateRes(SettingsRepository.UNLIMITED_CACHE_MB))
    }

    @Test
    fun theRowOffersSixSizesWithOffFirstAndUnlimitedLast() {
        val sizes = SettingsRepository.STREAM_CACHE_SIZES_MB
        assertEquals(6, sizes.size)
        assertEquals(0, sizes.first())
        assertEquals(SettingsRepository.UNLIMITED_CACHE_MB, sizes.last())
        assertTrue(SettingsRepository.DEFAULT_STREAM_CACHE_MB in sizes)
    }
}
