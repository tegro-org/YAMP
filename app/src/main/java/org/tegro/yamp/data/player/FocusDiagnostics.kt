package org.tegro.yamp.data.player

import android.media.AudioAttributes
import android.media.AudioManager
import org.tegro.yamp.data.diagnostics.PlaybackTrace
import java.util.concurrent.Executor

/**
 * One `FOCUS` line in the diagnostic log for every audio-focus callback, with what the service saw at that moment (docs/diagnostic-log.md, "Why did the music stick").
 * It only observes: [onChange] takes the numbers that cost nothing on the main thread (the code, the clock, the main looper's lag, two
 * volatile flags), tells the [PlaybackTrace] which focus event came last, and hands the rest — the audio mode, whether music is active,
 * the sounds playing — to [offMain], where the binder calls and the write happen. The listener's own work does not depend on any of it.
 */
class FocusDiagnostics(
    private val trace: PlaybackTrace,
    /** How late the main looper runs now ([org.tegro.yamp.data.diagnostics.MainLagMonitor.lagNowMs]). */
    private val lagNowMs: () -> Long,
    /** "Keep playing under announcements" and "Resume when nothing else plays", as the service holds them. */
    private val settings: () -> Pair<Boolean, Boolean>,
    /** The platform's answers, read off the main thread. */
    private val audio: () -> AudioState,
    private val write: (String) -> Unit,
    private val offMain: Executor
) {
    /** What [AudioManager] says: the mode, whether any music plays, and the usage of every active player (ours among them). */
    data class AudioState(val mode: Int, val musicActive: Boolean, val usages: List<Int>)

    /** A focus callback with code [focusChange] has just arrived on the main thread. */
    fun onChange(focusChange: Int) {
        val at = trace.now()
        val lag = lagNowMs()
        val duckedBefore = trace.ducked
        val (duckSetting, resumeSetting) = settings()
        trace.focus(shortName(focusChange))
        offMain.execute {
            val state = runCatching { audio() }.getOrNull()
            runCatching { write(line(focusChange, at, lag, duckedBefore, duckSetting, resumeSetting, state)) }
        }
    }

    internal companion object {
        /** `GAIN`, `LOSS`, `TRANSIENT`, `CAN_DUCK`; anything else as `code N`. */
        fun shortName(code: Int): String = when (code) {
            AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
            AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "TRANSIENT"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "CAN_DUCK"
            else -> "code $code"
        }

        fun modeName(mode: Int): String = when (mode) {
            AudioManager.MODE_NORMAL -> "NORMAL"
            AudioManager.MODE_RINGTONE -> "RINGTONE"
            AudioManager.MODE_IN_CALL -> "IN_CALL"
            AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
            else -> "mode $mode"
        }

        /** The usage of a sound in a word or two; the rest as `u<N>`. */
        fun usageName(usage: Int): String = when (usage) {
            AudioAttributes.USAGE_UNKNOWN -> "UNKNOWN"
            AudioAttributes.USAGE_MEDIA -> "MEDIA"
            AudioAttributes.USAGE_VOICE_COMMUNICATION -> "VOICE_COMM"
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING -> "VOICE_SIGNAL"
            AudioAttributes.USAGE_ALARM -> "ALARM"
            AudioAttributes.USAGE_NOTIFICATION -> "NOTIFICATION"
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> "RINGTONE"
            AudioAttributes.USAGE_NOTIFICATION_EVENT -> "NOTIF_EVENT"
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY -> "ACCESSIBILITY"
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> "NAVIGATION"
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION -> "SONIFICATION"
            AudioAttributes.USAGE_GAME -> "GAME"
            ASSISTANT -> "ASSISTANT"
            else -> "u$usage"
        }

        private const val ASSISTANT = 16

        /**
         * `LOSS(-1) t=123456 lag=0ms mode=NORMAL music=yes ducked=no duck_setting=on resume_setting=off active=MEDIA,NAVIGATION`. [at]
         * is `elapsedRealtime`; `ducked` is the engine's state before the listener acted. A state the platform would not give is `?`.
         */
        fun line(code: Int, at: Long, lagMs: Long, ducked: Boolean, duckSetting: Boolean, resumeSetting: Boolean, state: AudioState?): String =
            "${shortName(code)}($code) t=$at lag=${lagMs}ms " +
                "mode=${state?.let { modeName(it.mode) } ?: "?"} " +
                "music=${state?.let { yesNo(it.musicActive) } ?: "?"} " +
                "ducked=${yesNo(ducked)} duck_setting=${onOff(duckSetting)} resume_setting=${onOff(resumeSetting)} " +
                "active=${state?.usages?.takeIf { it.isNotEmpty() }?.joinToString(",") { usageName(it) } ?: if (state == null) "?" else "none"}"

        private fun yesNo(b: Boolean) = if (b) "yes" else "no"
        private fun onOff(b: Boolean) = if (b) "on" else "off"
    }
}
