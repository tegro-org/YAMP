package org.tegro.yamp.data.player.fakes

import org.tegro.yamp.data.player.CacheQuality
import org.tegro.yamp.data.player.CachedTrack
import org.tegro.yamp.data.player.PlaybackCacheView
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.provider.ResolvedStream

/**
 * The Playback cache's index as the controller sees it, by hand: [put] makes a track complete under an account, and
 * every call the controller makes is recorded. [inMemory] says whether the stream of an entry is still in memory or has
 * to be read from the cache's database (after a restart): [storedReads] counts those reads.
 */
class FakePlaybackCache : PlaybackCacheView {
    private val entries = java.util.concurrent.ConcurrentHashMap<String, CachedTrack>()
    private val streams = java.util.concurrent.ConcurrentHashMap<String, ResolvedStream>()

    var inMemory = true
    val storedReads = java.util.concurrent.atomic.AtomicInteger()
    val removed = java.util.concurrent.CopyOnWriteArrayList<String>()
    val played = java.util.concurrent.CopyOnWriteArrayList<String>()
    val snapshots = java.util.concurrent.ConcurrentHashMap<String, TrackSnapshot>()
    @Volatile
    var pushedUpcoming: List<String> = emptyList()

    /** The track is complete in the cache under [account] in [quality]; [url] is what its stored stream says; [keepStream] false: it has none (a Jellyfin stream carries headers and is not kept). */
    fun put(account: String, trackId: String, quality: String, snapshot: TrackSnapshot? = null, playedAt: Long? = null, url: String = "https://stale.example/$trackId", keepStream: Boolean = true): CachedTrack {
        val key = StreamCache.key(account, trackId, quality)
        val entry = CachedTrack(account, trackId, key, bytes = 1_000L, added = 1L, played = playedAt, snapshot = snapshot)
        entries[entry.prefixOf()] = entry
        if (keepStream) streams[key] = ResolvedStream(url, cacheKey = key)
        return entry
    }

    fun key(account: String, trackId: String): String? = entries[StreamCache.keyPrefix(account, trackId)]?.key

    private fun CachedTrack.prefixOf() = StreamCache.keyPrefix(account, trackId)

    override fun bestComplete(account: String?, trackId: String, wanted: String?, soundCompatible: Boolean): CachedTrack? {
        val entry = entries[StreamCache.keyPrefix(account, trackId)] ?: return null
        if (soundCompatible && CacheQuality.isLossless(entry.quality)) return null
        if (wanted != null && CacheQuality.isBetter(wanted, entry.quality)) return null
        return entry
    }

    override fun hasPlayable(account: String?, trackId: String, soundCompatible: Boolean) = bestComplete(account, trackId, null, soundCompatible) != null

    override fun completeTracks(account: String, soundCompatible: Boolean): List<CachedTrack> =
        entries.values.filter { it.account == account && !(soundCompatible && CacheQuality.isLossless(it.quality)) }

    override fun setUpcoming(prefixes: List<String>) {
        pushedUpcoming = prefixes
    }

    override fun markPlayed(account: String?, trackId: String) {
        played += StreamCache.keyPrefix(account, trackId)
    }

    override fun setSnapshot(account: String?, trackId: String, snapshot: TrackSnapshot) {
        snapshots[StreamCache.keyPrefix(account, trackId)] = snapshot
    }

    override fun remove(key: String) {
        removed += key
        entries.values.firstOrNull { it.key == key }?.let { entries.remove(it.prefixOf()) }
    }

    override fun rememberedStream(key: String): ResolvedStream? = if (inMemory) streams[key] else null

    override fun storedStream(key: String): ResolvedStream? {
        storedReads.incrementAndGet()
        return streams[key]
    }
}
