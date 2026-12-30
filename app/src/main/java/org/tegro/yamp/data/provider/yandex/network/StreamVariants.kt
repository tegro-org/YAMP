package org.tegro.yamp.data.provider.yandex.network

import org.tegro.yamp.data.dto.DownloadInfoResponseDto
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.network.StreamOffer

/**
 * Which of the streams `download-info` offers to play: the best first. A higher bitrate wins; at the
 * same bitrate AAC goes first (it sounds better than MP3 at an equal rate). Previews (30-second
 * fragments) are never chosen while a full track is offered.
 */
object StreamVariants {

    /** Codecs ExoPlayer plays from these links, by preference at an equal bitrate. */
    private val SUPPORTED = listOf("aac", "mp3")

    fun ranked(offered: List<DownloadInfoResponseDto>): List<DownloadInfoResponseDto> {
        val full = offered.filter { !it.preview && it.codec.lowercase() in SUPPORTED }
        val ranked = full.sortedWith(
            compareByDescending<DownloadInfoResponseDto> { it.bitrateInKbps }.thenBy { SUPPORTED.indexOf(it.codec.lowercase()) }
        )
        return ranked.ifEmpty { offered.filter { !it.preview }.ifEmpty { offered }.take(1) }
    }

    /** The economy mode's cap (Settings → Accounts → the account → «Экономное, до 128 кбит/с»). */
    const val ECONOMY_KBPS = 128

    /**
     * The economy order: Yandex converts nothing, so the variant closest to [capKbps] without going over comes first
     * (AAC before MP3 at an equal rate, as in [ranked]), then the ones above it from the lowest up.
     */
    fun economy(offered: List<DownloadInfoResponseDto>, capKbps: Int = ECONOMY_KBPS): List<DownloadInfoResponseDto> {
        val ranked = ranked(offered)
        val (within, above) = ranked.partition { it.bitrateInKbps <= capKbps }
        return within + above.sortedBy { it.bitrateInKbps }
    }

    /** True when [candidate] is a better stream than [current] (what a downloaded file has). */
    fun isBetter(candidate: TrackPreloadManager.StreamQuality, current: TrackPreloadManager.StreamQuality): Boolean =
        if (candidate.isLossless && !current.isLossless) true
        else if (!candidate.isLossless && current.isLossless) false
        else candidate.bitrateKbps > current.bitrateKbps ||
            (candidate.bitrateKbps == current.bitrateKbps && rank(candidate.codec) < rank(current.codec))

    /** "AAC 192 · MP3 192 · MP3 128" — what the server offered, best first. */
    fun describe(offered: List<DownloadInfoResponseDto>): List<StreamOffer.Variant> =
        offered.sortedWith(compareByDescending<DownloadInfoResponseDto> { it.bitrateInKbps }.thenBy { rank(it.codec) })
            .map { StreamOffer.Variant("${it.codec.uppercase()} ${it.bitrateInKbps}", it.preview) }

    private val CODEC_PREFERENCE = listOf("flac", "flac-mp4", "aac", "mp3")
    private fun rank(codec: String) = CODEC_PREFERENCE.indexOf(codec.lowercase()).let { if (it < 0) CODEC_PREFERENCE.size else it }
}
