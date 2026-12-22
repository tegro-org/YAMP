package org.tegro.yamp.data.download

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.data.provider.jellyfin.JellyfinOnDevice
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.service
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether a track plays with no network at all (the «no network» banner, docs/link-banner-offline-aware.md): a download that plays,
 * or a complete copy in the Playback cache. Asked of in-memory sets only (the download index, the cache index): never a file, never a
 * query. A Jellyfin file counts only for the account whose server holds it (another server's item of the same id is another file); a
 * lossless copy does not count in compatible sound (it would be silent); This device always does.
 */
@Singleton
class OfflineAvailability internal constructor(
    /** A download of the track is readable now (the index's set; any account's). */
    private val downloaded: (trackId: String) -> Boolean,
    /** The accounts a Jellyfin download is saved for. */
    private val ownersOf: (trackId: String) -> Set<String>,
    /** The saved copy would be silent for [account] (lossless in compatible sound). */
    private val silentCopy: (trackId: String, account: AccountId?) -> Boolean,
    /** A complete copy that plays is in the Playback cache for [account]. */
    private val cached: (ref: TrackRef, account: AccountId?) -> Boolean,
    /** The signed-in account a track belongs to (a Jellyfin server's, This device); null for Yandex. */
    private val accountOf: (ref: TrackRef) -> AccountId?,
    /** Ticks when the downloaded set or the cache's complete set moves: a verdict is asked again. */
    private val changes: Flow<*>
) {
    @Inject
    constructor(
        downloads: TrackDownloadManager,
        marks: TrackMarks,
        context: AccountContext,
        sound: SoundMode
    ) : this(
        downloaded = downloads::isKnownDownloaded,
        ownersOf = downloads::ownersOf,
        silentCopy = { id, account -> sound.compatibleFor(account) && downloads.downloadedQuality(id)?.isLossless == true },
        cached = marks::inCache,
        accountOf = context::accountOf,
        changes = combine(marks.downloaded, marks.cacheTick) { _, tick -> tick }
    )

    /** Emits when an answer of [isAvailable] may have changed. */
    val moved: Flow<*> get() = changes

    /**
     * Whether [track] plays with no network under [playing], the playing entry's account (the track's own account decides for another
     * service's; a Jellyfin track on the playing account's server is judged under the playing user, else the first signed-in user of
     * that server: the Playback cache is per user). Memory only; may wait a moment for the first read of the download index: not for the main thread.
     */
    fun isAvailable(track: Track, playing: AccountId?): Boolean {
        val ref = track.ref
        val service = ref.service
        if (service == Provider.LOCAL) return true
        val own = playingOnServerOf(ref, playing) ?: accountOf(ref)
        val account = own ?: playing
        val id = ref.id
        val saved = downloaded(id) &&
            (service != Provider.JELLYFIN || (own != null && JellyfinOnDevice.sameServer(ownersOf(id), own))) &&
            !silentCopy(id, account)
        return saved || cached(ref, account)
    }

    /** [playing] when it is a Jellyfin account of the server [ref] names; else null (the caller falls back to the server's first account). */
    private fun playingOnServerOf(ref: TrackRef, playing: AccountId?): AccountId? {
        if (playing == null || playing.provider != Provider.JELLYFIN || ref.service != Provider.JELLYFIN) return null
        val server = playing.id.substringBeforeLast('/')
        return playing.takeIf { server == ref.ref.instance }
    }
}
