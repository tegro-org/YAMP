package org.tegro.yamp.data.player

import org.tegro.yamp.domain.provider.ResolvedStream

/**
 * What the controller asks of the Playback cache (docs/playback-cache.md, "Re-basing the reserve's consumers"): the
 * track index and the hints it is given. Every question is answered from memory and is safe on any thread, the main one
 * included; only [storedStream] reads the cache and belongs on IO. [StreamCache] is the one implementation; the
 * interface is the seam that lets the controller be tested with a fake index.
 */
interface PlaybackCacheView {
    /** The one complete copy of the track, if it is as good as [wanted] (a quality) or better; [wanted] null takes any. */
    fun bestComplete(account: String?, trackId: String, wanted: String?, soundCompatible: Boolean = false): CachedTrack?

    /** A complete copy that plays is in the cache: in compatible sound ([soundCompatible]) not a lossless one. */
    fun hasPlayable(account: String?, trackId: String, soundCompatible: Boolean = false): Boolean

    /** The complete tracks of [account] (the offline mix). */
    fun completeTracks(account: String, soundCompatible: Boolean = false): List<CachedTrack>

    /** The tracks the queue plays next, as [StreamCache.keyPrefix]es, the playing one first: they are not evicted. */
    fun setUpcoming(prefixes: List<String>)

    /** A track starts: its play time is kept. */
    fun markPlayed(account: String?, trackId: String)

    /** What a track is (the offline mix shows it). */
    fun setSnapshot(account: String?, trackId: String, snapshot: TrackSnapshot)

    /** [key] goes with its entry and row: a copy that did not play. */
    fun remove(key: String)

    /** The stream last seen for [key], from memory: it plays the cached copy with no link. */
    fun rememberedStream(key: String): ResolvedStream?

    /** [rememberedStream], else what was kept with the entry before a restart. Reads the cache: IO only. */
    fun storedStream(key: String): ResolvedStream?

    /** No cache (tests, nothing wired): nothing is on the device. */
    object None : PlaybackCacheView {
        override fun bestComplete(account: String?, trackId: String, wanted: String?, soundCompatible: Boolean): CachedTrack? = null
        override fun hasPlayable(account: String?, trackId: String, soundCompatible: Boolean) = false
        override fun completeTracks(account: String, soundCompatible: Boolean): List<CachedTrack> = emptyList()
        override fun setUpcoming(prefixes: List<String>) = Unit
        override fun markPlayed(account: String?, trackId: String) = Unit
        override fun setSnapshot(account: String?, trackId: String, snapshot: TrackSnapshot) = Unit
        override fun remove(key: String) = Unit
        override fun rememberedStream(key: String): ResolvedStream? = null
        override fun storedStream(key: String): ResolvedStream? = null
    }
}
