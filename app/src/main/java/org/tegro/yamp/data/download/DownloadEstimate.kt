package org.tegro.yamp.data.download

import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.domain.account.AccountId
import javax.inject.Inject
import javax.inject.Singleton

/** What the size popup says (docs/downloads.md, Flows 3): how many tracks, about how many bytes, and what the device has free. */
data class DownloadPlan(
    val tracks: Int,
    /** Of them, already on the device: not fetched again, counted as nothing. */
    val onDevice: Int,
    val bytes: Long,
    val freeBytes: Long
) {
    /** The estimate fits where the files go; when it does not, nothing starts. */
    val fits: Boolean get() = bytes <= freeBytes
}

/** The estimate is pure: duration × the bitrate the account downloads in, files already on the device counting nothing. */
object DownloadEstimate {
    /** A track with no known length counts as an average song. */
    const val UNKNOWN_DURATION_MS = 3 * 60_000L

    /** A lossless file, nominal. */
    const val LOSSLESS_KBPS = 900

    fun bytes(tracks: List<DownloadTrack>, onDevice: (String) -> Boolean, kbps: Int): Long =
        tracks.filterNot { onDevice(it.trackId) }.sumOf { (it.durationMs ?: UNKNOWN_DURATION_MS) * kbps / 8L }

    /** The rate [account] downloads in: the compatible sound is MP3 (economy 192, else 320), the original sound is lossless. */
    fun kbps(compatible: Boolean, economy: Boolean): Int = when {
        !compatible -> LOSSLESS_KBPS
        economy -> 192
        else -> 320
    }
}

/** Counts a download before it starts (the size popup): the tracks of one or more accounts, one file per track. */
@Singleton
class DownloadPlanner @Inject constructor(
    private val downloads: TrackDownloadManager,
    private val soundMode: SoundMode
) {
    /** [entries]: each account with the tracks it would download. A track two accounts hold is one file, counted once. */
    suspend fun plan(entries: List<Pair<AccountId, List<DownloadTrack>>>): DownloadPlan {
        val seen = HashSet<String>()
        var tracks = 0
        var onDevice = 0
        var bytes = 0L
        for ((account, list) in entries) {
            val fresh = list.filter { seen.add(it.trackId) }
            tracks += fresh.size
            onDevice += fresh.count { downloads.isKnownDownloaded(it.trackId) }
            bytes += DownloadEstimate.bytes(fresh, downloads::isKnownDownloaded, DownloadEstimate.kbps(soundMode.compatibleFor(account), soundMode.economyFor(account)))
        }
        return DownloadPlan(tracks, onDevice, bytes, downloads.freeBytes())
    }
}
