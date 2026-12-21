package org.tegro.yamp.data.network

import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * What the player needs from the stream resolver: a playable link for a Yandex track id, what it is, and
 * whether a copy on the device beats it. [TrackPreloadManager] is the only implementation; the interface is
 * the seam that lets the controller and the engine be tested with a fake (ARCHITECTURE E6) and the first
 * step toward the per-provider `StreamResolver` (C4). Upstream-hot code stays in [TrackPreloadManager] (A3).
 *
 * Links belong to the account that asked for them (docs/phase-2a-accounts.md §4): quality follows its
 * subscription, and a link resolved for one account is never handed to another. No account means no link.
 */
internal interface TrackUrlResolver {
    /** The quality of the link last resolved for the track, if any. */
    fun qualityOf(trackId: String, account: AccountId?): TrackPreloadManager.StreamQuality?

    /** What the service offered for the track ("FLAC · 16/44"), for the quality details. */
    fun offeredOf(trackId: String, account: AccountId?): String?

    /** A link resolved earlier and still fresh, without a network round trip. */
    fun getResolvedUrl(trackId: String, account: AccountId?): String?

    /** Resolves or waits for the link in flight; null when the service has nothing. */
    suspend fun getOrFetchUrl(trackId: String, account: AccountId?): String?

    /** The ordinary (MP3/AAC) stream, for copies that must play on every decoder. */
    suspend fun resolveOrdinaryStream(trackId: String, account: AccountId?): TrackPreloadManager.ResolvedStream?

    /** The downloaded file that can play, if one exists (a cached copy is the Playback cache index's, not this). */
    fun playableCopy(trackId: String): File?
    fun playableCopy(trackId: String, account: AccountId): File? = playableCopy(trackId)

    /** Main-thread friendly: a playable copy is known to exist. */
    fun hasPlayableCopy(trackId: String): Boolean
    fun hasPlayableCopy(trackId: String, account: AccountId): Boolean = hasPlayableCopy(trackId)

    /**
     * Compatible sound for [account] on the network in use: a lossless copy would play silent, so the Playback cache
     * offers none (the same rule as for a downloaded file, [hasPlayableCopy]). From memory.
     */
    fun isCompatibleSound(account: AccountId?): Boolean = false

    /** Forgets a link that failed, so the next request resolves afresh. */
    fun evictUrl(trackId: String, account: AccountId?)

    /** Warms links for the tracks about to play. */
    fun preloadTracks(trackIds: List<String>, account: AccountId?)

    /** Forgets every link (account change, sound mode change). */
    fun clearCache()
}
