package org.tegro.yamp.data.player.fakes

import org.tegro.yamp.data.network.StreamOffer
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.network.TrackUrlResolver
import org.tegro.yamp.domain.account.AccountId

/**
 * Stream links by track id, no network. [getOrFetchUrl] answers from [urls] at once, or waits on
 * [pending] when a test sets one (a slow link). Nothing is resolved ahead of time ([getResolvedUrl] is
 * null), so the controller always goes through the suspending path, as it does on a cold start.
 */
class FakeTrackUrlResolver : TrackUrlResolver {
    val urls = mutableMapOf<String, String>()
    /** Track ids with a downloaded copy: they play from "" without a link. */
    val copies = mutableSetOf<String>()
    /** Of [copies], the lossless ones: not playable in compatible sound (silent). */
    val losslessCopies = mutableSetOf<String>()
    /** When set, [getOrFetchUrl] waits for it before answering. */
    var pending: CompletableDeferred<Unit>? = null

    val fetched = mutableListOf<String>()
    /** The account each [getOrFetchUrl] was for, in call order (`null` = nobody). */
    val fetchedFor = mutableListOf<AccountId?>()
    val evicted = mutableListOf<String>()
    val preloaded = mutableListOf<List<String>>()

    fun url(trackId: String) = "https://stream.example/$trackId.mp3"

    /** What the stream of a track is (the quality part of its cache key); none: unknown, key "default". */
    val qualities = mutableMapOf<String, TrackPreloadManager.StreamQuality>()

    override fun qualityOf(trackId: String, account: AccountId?): TrackPreloadManager.StreamQuality? = qualities[trackId]
    override fun offeredOf(trackId: String, account: AccountId?): StreamOffer? = null
    override fun getResolvedUrl(trackId: String, account: AccountId?): String? = null

    override suspend fun getOrFetchUrl(trackId: String, account: AccountId?): String? {
        fetched += trackId
        fetchedFor += account
        pending?.await()
        return urls[trackId]
    }

    override suspend fun resolveOrdinaryStream(trackId: String, account: AccountId?): TrackPreloadManager.ResolvedStream? = null
    override fun playableCopy(trackId: String, account: AccountId?): File? = null
    override fun hasPlayableCopy(trackId: String, account: AccountId?): Boolean =
        trackId in copies && !(trackId in losslessCopies && isCompatibleSound(account))

    /** The account's sound is compatible: a lossless copy in the cache is not offered. */
    var compatibleSound = false
    /** Accounts whose sound is compatible whatever [compatibleSound] says. */
    val compatibleAccounts = mutableSetOf<AccountId>()
    override fun isCompatibleSound(account: AccountId?): Boolean = compatibleSound || account in compatibleAccounts

    override fun evictUrl(trackId: String, account: AccountId?) {
        evicted += trackId
    }

    override fun preloadTracks(trackIds: List<String>, account: AccountId?) {
        preloaded += trackIds
    }

    override fun clearCache() = urls.clear()
}
