package org.tegro.yamp.data.player

import android.os.SystemClock
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener

/**
 * The engine's measurements for the journal: audio underruns (the sound card ran out of samples — an audible
 * click or stutter, as opposed to a STALL, which is the network running dry) and how long each start took.
 * Main thread only, like the engine.
 */
class EngineDiagnostics(
    private val journal: PlaybackJournal?,
    /** "active", "outgoing" or "standby": the player's part in the engine right now. */
    private val roleOf: (ExoPlayer) -> String
) {
    /** Underruns per player: the last one written to the journal, and how many were left out since. */
    private val underrunLoggedAt = longArrayOf(0L, 0L)
    private val underrunsSuppressed = intArrayOf(0, 0)
    /** When each player last started sounding (elapsedRealtime). */
    private val soundingSince = longArrayOf(0L, 0L)

    /** The audio format each player decodes now (from its decoder input), shown as a FORMAT line when a track sounds. */
    private val inputFormats = arrayOfNulls<androidx.media3.common.Format>(2)
    private val players = arrayOfNulls<ExoPlayer>(2)

    /** AudioTracks opened since the engine was created (one per playback-service lifetime). */
    private var outputsOpened = 0

    private val lastCause = arrayOfNulls<String>(2)
    private val releasedAt = arrayOfNulls<Long>(2)

    private fun stateName(state: Int) = when (state) {
        androidx.media3.common.Player.STATE_IDLE -> "idle"
        androidx.media3.common.Player.STATE_BUFFERING -> "buffering"
        androidx.media3.common.Player.STATE_READY -> "ready"
        else -> "ended"
    }

    /** Listens to [player]'s underruns and its start ([playerIdx]: 0 for A, 1 for B). */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun attach(player: ExoPlayer, playerIdx: Int) {
        players[playerIdx] = player
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) soundingSince[playerIdx] = SystemClock.elapsedRealtime()
                if (isPlaying) sounding(player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_READY) ready(player)
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                underrun(player, playerIdx, bufferSizeMs, elapsedSinceLastFeedMs)
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                val before = inputFormats[playerIdx]
                val changed = before != null &&
                    Triple(before.sampleRate, before.channelCount, before.sampleMimeType) !=
                    Triple(format.sampleRate, format.channelCount, format.sampleMimeType)
                if (before != null && changed) {
                    lastCause[playerIdx] = "input ${before.sampleMimeType?.substringAfter('/')} ${before.sampleRate}→" +
                        "${format.sampleMimeType?.substringAfter('/')} ${format.sampleRate}"
                }
                inputFormats[playerIdx] = format
            }

            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                lastCause[playerIdx] = "sink error ${audioSinkError.javaClass.simpleName}: ${audioSinkError.message?.take(80)}"
            }

            override fun onAudioTrackReleased(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
            ) {
                releasedAt[playerIdx] = android.os.SystemClock.elapsedRealtime()
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
            ) {
                output(player, playerIdx, audioTrackConfig)
            }
        })
    }

    /**
     * A player opened a new AudioTrack: the output was (re)configured. Logged for every one, so a stutter at a track
     * start can be matched with an output change (a new rate or encoding makes the sound card re-open the stream).
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun output(player: ExoPlayer, playerIdx: Int, config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
        val name = if (playerIdx == 0) "A" else "B"
        outputsOpened++
        val parts = listOfNotNull(
            // How many AudioTracks this service opened so far: F4 measures the rebuilds per skip with it
            "#$outputsOpened",
            "player $name ${roleOf(player)}",
            encodingName(config.encoding),
            "${config.sampleRate} Hz",
            channelsName(config.channelConfig),
            "buf ${config.bufferSize} B",
            // One session for the whole service lifetime (D70): a different number here means it was lost
            "session ${player.audioSessionId}",
            "offload".takeIf { config.offload },
            "tunneling".takeIf { config.tunneling },
            // Why this AudioTrack: the player's state and position, a format change or sink error seen since the last
            // one, and how long after its previous AudioTrack was released (mid-track rebuilds, 2026-11-16)
            "why: ${stateName(player.playbackState)} pos ${player.currentPosition / 1000} s" +
                (lastCause[playerIdx]?.let { ", $it" } ?: "") +
                (releasedAt[playerIdx]?.let { ", prev released ${android.os.SystemClock.elapsedRealtime() - it} ms ago" } ?: "")
        )
        lastCause[playerIdx] = null
        releasedAt[playerIdx] = null
        journal?.record(PlaybackJournal.Kind.OUTPUT, player.mediaMetadata.title?.toString(), parts.joinToString(" "))
    }

    /** The FORMAT line for [player]'s track: codec, rate, channels, bitrate (what the stream turned out to be). */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun format(player: ExoPlayer, title: CharSequence?) {
        val idx = players.indexOfFirst { it === player }.takeIf { it >= 0 } ?: return
        val f = inputFormats[idx] ?: return
        val unset = androidx.media3.common.Format.NO_VALUE
        val parts = listOfNotNull(
            f.sampleMimeType ?: f.codecs,
            f.sampleRate.takeIf { it != unset }?.let { "$it Hz" },
            f.channelCount.takeIf { it != unset }?.let { "$it ch" },
            f.bitrate.takeIf { it != unset }?.let { "${it / 1000} kbps" },
            // A progressive stream sent with no length (a server transcode) can't seek and can't resume mid-way
            if (player.isCurrentMediaItemSeekable) "seekable" else "not seekable",
            player.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0 }?.let { "duration ${it / 1000} s" } ?: "length unknown"
        )
        journal?.record(PlaybackJournal.Kind.FORMAT, title?.toString(), parts.joinToString(" "))
    }

    /** At most one line per player per [UNDERRUN_LOG_INTERVAL_MS]; the ones in between are counted into the next line. */
    fun underrun(player: ExoPlayer, playerIdx: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - underrunLoggedAt[playerIdx] < UNDERRUN_LOG_INTERVAL_MS) {
            underrunsSuppressed[playerIdx]++
            return
        }
        val more = underrunsSuppressed[playerIdx].takeIf { it > 0 }?.let { " (+$it more)" }.orEmpty()
        underrunLoggedAt[playerIdx] = now
        underrunsSuppressed[playerIdx] = 0
        val name = if (playerIdx == 0) "A" else "B"
        journal?.record(
            PlaybackJournal.Kind.UNDERRUN,
            player.mediaMetadata.title?.toString(),
            "player $name ${roleOf(player)} buf $bufferSizeMs ms gap $elapsedSinceLastFeedMs ms$more" +
                // A sink writes one buffer before play (D98): its first underrun is the start, under a rise from silence
                if (now - soundingSince[playerIdx] < START_UNDERRUN_MS) " (start: held before play, rising from 0)" else ""
        )
    }

    /**
     * When a start was asked for and what it went through, written as one TIMING line once the track sounds
     * (plays, at whatever volume a crossfade gives it): from the user's skip (if one led here), from the request
     * to the engine, to the stream link in hand, to READY.
     */
    private class StartTiming(val player: ExoPlayer, val title: CharSequence?, val skipAt: Long?, val requestAt: Long, val linkAt: Long, var readyAt: Long = 0L)

    private var timing: StartTiming? = null

    /** When the user last skipped; taken by the next start. */
    private var skipRequestedAt: Long? = null

    fun skipRequested() {
        skipRequestedAt = SystemClock.elapsedRealtime()
    }

    /** When a start was asked for (before its link is looked up); taken by the next [started]. */
    private var requestAt = 0L

    /** [onlyIfUnset]: the engine's own mark, which keeps an earlier one from the controller. */
    fun requested(onlyIfUnset: Boolean = false) {
        if (onlyIfUnset && requestAt > 0L) return
        requestAt = SystemClock.elapsedRealtime()
    }

    /** The engine has the link and hands the track to [player], [ready] already (a warmed-up standby). */
    fun started(player: ExoPlayer, title: CharSequence?, ready: Boolean) {
        val now = SystemClock.elapsedRealtime()
        timing = StartTiming(player, title, skipRequestedAt, requestAt.takeIf { it > 0L } ?: now, now, if (ready) now else 0L)
        skipRequestedAt = null
        requestAt = 0L
    }

    /** The track queued behind silence has reached [player] (it was READY and playing all along, maybe). */
    fun arrived(player: ExoPlayer) {
        if (player.playbackState == androidx.media3.common.Player.STATE_READY) ready(player)
        if (player.isPlaying) sounding(player)
    }

    fun ready(player: ExoPlayer) {
        val t = timing ?: return
        if (t.player === player && t.readyAt == 0L) t.readyAt = SystemClock.elapsedRealtime()
    }

    fun sounding(player: ExoPlayer) {
        val t = timing ?: return
        if (t.player !== player) return
        timing = null
        val now = SystemClock.elapsedRealtime()
        val from = t.skipAt ?: t.requestAt
        val parts = listOfNotNull(
            t.skipAt?.let { "skip→request ${t.requestAt - it} ms" },
            "→link ${t.linkAt - from} ms",
            t.readyAt.takeIf { it > 0L }?.let { "→ready ${it - from} ms" },
            "→sounding ${now - from} ms"
        )
        // The account the track was resolved under goes to the diagnostic log line only
        journal?.record(
            PlaybackJournal.Kind.TIMING, t.title?.toString(), parts.joinToString(", "),
            fileOnly = journal.trace.accountOf(player.currentMediaItem?.mediaId)
        )
        format(player, t.title)
    }

    private companion object {
        const val UNDERRUN_LOG_INTERVAL_MS = 500L
        /** An underrun this soon after a player started sounding is its start (D98). */
        const val START_UNDERRUN_MS = 300L

        fun encodingName(encoding: Int): String = when (encoding) {
            androidx.media3.common.C.ENCODING_PCM_16BIT -> "pcm16"
            androidx.media3.common.C.ENCODING_PCM_FLOAT -> "pcm-float"
            androidx.media3.common.C.ENCODING_PCM_24BIT -> "pcm24"
            androidx.media3.common.C.ENCODING_PCM_32BIT -> "pcm32"
            else -> "enc $encoding"
        }

        fun channelsName(config: Int): String = when (config) {
            android.media.AudioFormat.CHANNEL_OUT_MONO -> "mono"
            android.media.AudioFormat.CHANNEL_OUT_STEREO -> "stereo"
            else -> "ch-mask $config"
        }
    }
}
