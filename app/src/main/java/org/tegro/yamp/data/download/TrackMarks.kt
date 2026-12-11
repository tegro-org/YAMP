package org.tegro.yamp.data.download

import kotlinx.coroutines.flow.StateFlow
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.domain.queue.TrackRef
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the track rows mark (5a-6, docs/downloads.md, "Badge"): the downloaded badge and, offline, the grey of a row that is neither
 * downloaded nor complete in the Playback cache. Both come from in-memory sets, never from a file, a Room query or the cache's
 * own locks: [downloaded] is the index's set, [cacheTick] says the cache's set of complete tracks moved, and [inCache] reads it.
 */
@Singleton
class TrackMarks @Inject constructor(
    index: DownloadIndex,
    private val cache: StreamCache,
    private val sound: SoundMode,
    private val context: AccountContext
) {
    /** The tracks that are downloaded and readable now: the badge (the playability of a FLAC copy in compatible sound is not asked). */
    val downloaded: StateFlow<Set<String>> = index.downloadedIds

    /** Ticks when the cache's complete set changes; a row asks [inCache] again. */
    val cacheTick: StateFlow<Int> = cache.version

    /** A complete copy that plays is in the Playback cache for the account the row belongs to. Memory only. */
    fun inCache(ref: TrackRef, account: org.tegro.yamp.domain.account.AccountId?): Boolean {
        val owner = account ?: context.accountOf(ref)
        return cache.hasPlayable(owner?.value, ref.id, sound.compatibleFor(owner))
    }
}
