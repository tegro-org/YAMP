package org.tegro.yamp.data.player.fakes

import org.tegro.yamp.data.player.AheadCache
import org.tegro.yamp.domain.provider.ResolvedStream

/** The cache as the keeper sees it, by hand: [save] records the keys it was asked to write and makes them complete. */
class FakeAheadCache : AheadCache {
    @Volatile override var ready = true
    override val usedBytes = 0L
    @Volatile var room = true
    val saved = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** What the index does once a key is complete: the track counts as held from then on. */
    @Volatile var onSaved: (String) -> Unit = { }
    val removed = java.util.concurrent.CopyOnWriteArrayList<String>()

    override fun hasRoomAhead(expectedBytes: Long) = room
    override fun makeRoomAhead(expectedBytes: Long, keep: Set<String>) = room
    override fun fitsLimit() = true
    override fun expectedBytes(stream: ResolvedStream) = 5L * 1024 * 1024
    override suspend fun save(stream: ResolvedStream, stopNow: () -> Boolean, yieldTo: () -> Boolean): AheadCache.Save {
        if (stopNow()) return AheadCache.Save.ABORTED
        saved += stream.cacheKey.orEmpty()
        onSaved(stream.cacheKey.orEmpty())
        return AheadCache.Save.SAVED
    }
    override fun remove(key: String) {
        removed += key
    }
}
