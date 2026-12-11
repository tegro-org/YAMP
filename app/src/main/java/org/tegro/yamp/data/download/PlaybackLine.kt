package org.tegro.yamp.data.download

import org.tegro.yamp.domain.player.NextTrack

/**
 * Whether playback needs the line, so the downloader starts no file now (docs/downloads.md, "Not starving playback"): music is
 * playing and the playing track is not whole on disk yet, or has just opened, or is buffering; or the NEXT track's file is still on
 * its way to disk (its link is being resolved or its whole file written ahead), which the keeper and the next-track cacher are
 * writing. Decided from what the controller already exposes ([NextTrack]); it reads and changes nothing in playback.
 *
 * The next-track part has a limit: a next track whose file does not reach the disk within [NEXT_WAIT_MAX_MS] (a stream the
 * cacher cannot write whole, a stuck write) stops holding the downloader back, so a download is never starved for good. The limit
 * runs again for the next track after it.
 */
internal class PlaybackLine(private val clock: () -> Long) {
    private var waitingFor: String? = null
    private var since = 0L

    fun busy(playing: Boolean, buffering: Boolean, progressMs: Long, playingWhole: Boolean, next: NextTrack): Boolean {
        if (!playing) {
            waitingFor = null
            return false
        }
        if (buffering || progressMs < SETTLE_MS || !playingWhole) return true
        val onItsWay = next is NextTrack.Loading || (next is NextTrack.Ready && !next.onDisk)
        if (!onItsWay) {
            waitingFor = null
            return false
        }
        val now = clock()
        if (waitingFor != next.trackId) {
            waitingFor = next.trackId
            since = now
        }
        return now - since < NEXT_WAIT_MAX_MS
    }

    companion object {
        /** A track that has just opened counts as busy for this long (the line is split while it starts). */
        const val SETTLE_MS = 3_000L
        const val NEXT_WAIT_MAX_MS = 60_000L
    }
}
