package org.tegro.yamp.data.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import org.tegro.yamp.data.player.AccountQualityStore
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.fitsQueueOf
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
    quality: AccountQualityStore
) {
    /** The tracks that are downloaded and readable now: the badge (the playability of a FLAC copy in compatible sound is not asked). */
    val downloaded: StateFlow<Set<String>> = index.downloadedIds

    /** A quality change can invalidate an otherwise unchanged copy. */
    val cacheTick: StateFlow<Int> = combine(
        cache.version, sound.compatible, quality.choices, quality.metered, index.availabilityVersion
    ) { _, _, _, _, _ -> Unit }
        .scan(0) { version, _ -> version + 1 }
        .stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.Eagerly, 0)

    /** A complete copy that plays is in the Playback cache for the account the row belongs to. Memory only. */
    fun inCache(ref: TrackRef, account: org.tegro.yamp.domain.account.AccountId?): Boolean {
        if (account == null || !ref.fitsQueueOf(account)) return false
        return cache.hasPlayable(account.value, ref.id, sound.compatibleFor(account))
    }
}
