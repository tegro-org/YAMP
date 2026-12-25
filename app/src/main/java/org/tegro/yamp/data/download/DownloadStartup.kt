package org.tegro.yamp.data.download

import android.util.Log
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.OfflineMix
import org.tegro.yamp.data.provider.jellyfin.JellyfinOnDevice
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.domain.account.AccountId
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The downloads' part of the app's start (docs/downloads.md, steps 2 and 3), run beside the Playback cache's own: [prepare]
 * indexes the files the index does not know (the b431 layout, a card put in, a file fetched as the process died) and
 * drops what has no file, then the cache builds its index with [isDownloadedFor], then [settle] decides the files that no
 * account holds. All on IO; nothing here runs between tracks.
 */
@Singleton
class DownloadStartup internal constructor(
    private val index: DownloadIndex,
    private val downloads: TrackDownloadManager,
    private val cleanup: DownloadCleanup,
    private val backfill: DownloadIndexBackfill,
    /** The orphan sweep of the local covers runs after [settle] (5c-4); null for what is built without it. */
    private val covers: CoverCleanup? = null
) {
    @Inject
    constructor(
        index: DownloadIndex,
        downloads: TrackDownloadManager,
        cleanup: DownloadCleanup,
        likes: LikesReader,
        accounts: DownloadAccounts,
        cache: PlaylistCacheManager,
        covers: CoverCleanup,
        signInGate: org.tegro.yamp.data.account.SignInGate
    ) : this(
        index, downloads, cleanup,
        DownloadIndexBackfill(
            index = index,
            folders = downloads::folders,
            qualityIn = downloads::qualityIn,
            ownersOf = { id -> ownerLines(downloads.folders().firstOrNull()?.second, id) },
            deleteOwner = downloads::deleteOwnerSidecar,
            likes = likes,
            accounts = accounts,
            snapshots = { ids -> cache.cachedTracks(ids).mapValues { OfflineMix.snapshotOf(it.value) } },
            deleteTemps = downloads::deleteLeftoverTemps,
            held = { !signInGate.mayRemove }
        ),
        covers
    )

    /** Indexes unknown files and drops rows with no file. Must finish before the cache's index is built. */
    // Whatever goes wrong here must not stop the cache from building its index: it is logged and the rows stay as they are
    @Suppress("TooGenericExceptionCaught")
    suspend fun prepare(): BackfillResult = try {
        backfill.run()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Backfill failed; the rows stay as they are", e)
        index.changed()
        BackfillResult()
    }

    /**
     * The Playback cache's startup sweep asks, for each of its tracks, whether it is a download already: a Yandex download
     * is one of any account, a Jellyfin download one of its server's tracks. From memory.
     */
    fun isDownloadedFor(account: String, trackId: String): Boolean {
        val owners = downloads.ownersOf(trackId)
        return (owners.isEmpty() || JellyfinOnDevice.sameServer(owners, AccountId(account))) && downloads.isKnownDownloaded(trackId)
    }

    /**
     * After the cache has its index and its size: the files no account holds move into the cache or go (the keep rule), then the local
     * covers that nothing references go too (the rows that lost their last file have just released theirs).
     */
    // A failure leaves the rows for the next start to settle: it is logged, never thrown into the startup
    @Suppress("TooGenericExceptionCaught")
    suspend fun settle(): CleanupResult {
        val result = try {
            cleanup.settleLeftovers().also { Log.i(TAG, "Leftovers: ${it.moved} moved to the cache, ${it.deleted} deleted, ${it.kept} kept") }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Leftover downloads were not settled", e)
            CleanupResult()
        }
        sweepCovers()
        return result
    }

    // The covers are not worth stopping the startup for: logged, the next start sweeps again
    @Suppress("TooGenericExceptionCaught")
    private suspend fun sweepCovers() {
        try {
            covers?.sweep()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The cover sweep failed", e)
        }
    }

    private companion object {
        const val TAG = "DownloadIndex"

        fun ownerLines(dir: File?, trackId: String): List<String> =
            runCatching { File(dir ?: return emptyList(), "$trackId.owner").readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
    }
}
