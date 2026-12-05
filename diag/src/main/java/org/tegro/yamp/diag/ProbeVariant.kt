package org.tegro.yamp.diag

/** What the probe does on start, one per row of the screen. */
enum class ProbeVariant(val id: String, val label: String, val detail: String) {
    SESSION_ONLY(
        "session",
        "A · report playing",
        "Media session PLAYING with a track's metadata; no audio, no audio focus"
    ),
    FOCUS_ONLY(
        "focus",
        "B · focus + report playing",
        "Media audio focus requested, session PLAYING; no audio"
    ),
    SILENCE_500(
        "silence500",
        "C · silence 500 ms",
        "Silent audio at player volume 0, focus, session PLAYING"
    ),
    SILENCE_100(
        "silence100",
        "D1 · silence 100 ms",
        "The shortest claim worth trying"
    ),
    SILENCE_1500(
        "silence1500",
        "D2 · silence 1500 ms",
        "Longer claim, for units that switch their output slowly"
    ),
    AUDIO_NO_SESSION(
        "audionosession",
        "E · audio, no session",
        "Silent audio without a media session: does the audio alone matter?"
    ),
    REAL_AUDIO_ZERO(
        "realzero",
        "F · real audio at volume 0",
        "A 1 s tone decoded at player volume 0, focus, session PLAYING"
    );

    companion object {
        fun of(id: String?): ProbeVariant = entries.firstOrNull { it.id == id } ?: SILENCE_500
    }
}
