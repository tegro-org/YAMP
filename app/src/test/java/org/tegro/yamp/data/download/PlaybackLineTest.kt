package org.tegro.yamp.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.player.NextTrack

/** The downloader yields to playback (docs/downloads.md, "Not starving playback"): the playing track, and now the next one too. */
class PlaybackLineTest {
    private var now = 0L
    private val line = PlaybackLine { now }

    private fun busy(
        playing: Boolean = true,
        buffering: Boolean = false,
        progressMs: Long = 30_000L,
        playingWhole: Boolean = true,
        next: NextTrack = NextTrack.Ready("2", onDisk = true)
    ) = line.busy(playing, buffering, progressMs, playingWhole, next)

    @Test
    fun nothingPlayingMeansNothingToYieldTo() {
        assertFalse(busy(playing = false, playingWhole = false, next = NextTrack.Loading("2")))
    }

    @Test
    fun thePlayingTrackNotWholeOnDiskJustOpenedOrBufferingHoldsTheDownloaderBack() {
        assertTrue(busy(playingWhole = false))
        assertTrue(busy(progressMs = 1_000L))
        assertTrue(busy(buffering = true))
        assertFalse("settled: whole on disk, past the opening, next on disk", busy())
    }

    @Test
    fun aNextTrackStillOnItsWayToDiskHoldsItBackAndOneOnDiskOrAbsentDoesNot() {
        assertTrue("its link is being resolved or its file written", busy(next = NextTrack.Loading("2")))
        assertTrue("held warm, its file not whole on disk yet", busy(next = NextTrack.Ready("2", onDisk = false)))
        assertFalse(busy(next = NextTrack.Ready("2", onDisk = true)))
        assertFalse("a next track that failed is the keeper's business, not a reason to wait", busy(next = NextTrack.Failed("2", "no link")))
        assertFalse(busy(next = NextTrack.None))
    }

    @Test
    fun aNextTrackThatNeverReachesTheDiskIsWaitedForAMinuteAtMostAndTheLimitRunsAgainForTheNextOne() {
        assertTrue(busy(next = NextTrack.Loading("2")))
        now += PlaybackLine.NEXT_WAIT_MAX_MS - 1
        assertTrue(busy(next = NextTrack.Loading("2")))
        now += 1
        assertFalse("a minute is enough: the download goes on", busy(next = NextTrack.Loading("2")))
        // Across files: the same track is not waited for again
        now += 5_000L
        assertFalse(busy(next = NextTrack.Ready("2", onDisk = false)))
        // The next one after it gets its minute
        assertTrue(busy(next = NextTrack.Loading("3")))
        // The track in front still wins whatever the clock says
        assertEquals(true, busy(playingWhole = false, next = NextTrack.Ready("3", onDisk = true)))
    }
}
