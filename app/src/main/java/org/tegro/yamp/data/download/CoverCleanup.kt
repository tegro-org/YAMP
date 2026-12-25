package org.tegro.yamp.data.download

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** What one [CoverCleanup.sweep] did: files deleted as orphans, stale temporary files deleted, hashes of rows whose file was gone cleared. */
data class CoverSweepResult(val orphans: Int = 0, val temps: Int = 0, val cleared: Int = 0) {
    val summary: String get() = "Cover sweep: $orphans orphan file(s), $temps temporary file(s) deleted, $cleared missing file(s) cleared from their rows"
}

/**
 * The cleanup of the local covers (5c-4, docs/phase-5c-download-covers-and-badges.md §6): **a file goes when no row references its hash.**
 * The rows are the truth, there is no count.
 *
 *  - [release] is the one path every removal takes. [DownloadIndex] notices each hash a write left without a row or an origin (a download
 *    row deleted, an origin removed by the user, a sign-out, «Remove all», absorption of a single song, a file that is gone, an origin
 *    whose cover changed, the implicit loss that moves a file into the Playback cache and drops its DOWNLOAD row) and hands it here when
 *    the write is done; the file is deleted only if the check, made with the rows held, still finds no reference.
 *  - [sweep] is the net under it, at startup: files nobody references and stale temporary files go (nothing younger than [MIN_AGE_MS], a
 *    store may be in flight), and a row whose file is gone forgets its hash so [CoverSync] stores the image again.
 *
 * The check and the delete are one step under the index's lock, the same lock a [CoverSync] batch writes its hashes under, so a hash that
 * is written is never one whose file was just deleted unseen (the run verifies its files after writing). The in-memory index of covers is
 * told first, so nothing is sent to a file that is about to go.
 */
@Singleton
class CoverCleanup internal constructor(
    private val index: DownloadIndex,
    private val store: CoverStore,
    /** [StoredCovers.forget]. */
    private val forget: (Set<String>) -> Unit,
    /** Asks for a cover run: rows that lost their hash are stored again. */
    private val requestSync: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Inject
    constructor(
        index: DownloadIndex,
        store: CoverStore,
        covers: StoredCovers,
        sync: CoverSyncScheduler,
        signInGate: org.tegro.yamp.data.account.SignInGate
    ) : this(index, store, covers::forget, { sync.request(CoverSyncWhy.CLEANUP) }) {
        held = { !signInGate.mayRemove }
    }

    /** True while an account must sign in again or the list cannot be read (D126): the sweep waits for a later start. */
    internal var held: () -> Boolean = { false }

    init {
        index.onCoversDropped = ::release
    }

    /**
     * Deletes the image of each of [hashes] that no row or origin references now. How many files went. Blocking IO inside; never from
     * the main thread.
     */
    suspend fun release(hashes: Collection<String>): Int {
        val wanted = hashes.distinct()
        if (wanted.isEmpty()) return 0
        return index.locked {
            val used = wanted.chunked(CHUNK).flatMapTo(HashSet()) { referencedCovers(it) }
            val unused = wanted.filter { it !in used }.toSet()
            forget(unused)
            unused.count { store.delete(it) }.also {
                if (it > 0) Log.i(TAG, "Cover release: $it file(s) deleted, ${used.size} still used")
            }
        }
    }

    /**
     * The startup sweep (off the main thread): see the class comment. A file or a row that a store in flight is about to use is left to
     * the next start.
     */
    suspend fun sweep(): CoverSweepResult = if (held()) CoverSweepResult() else withContext(Dispatchers.IO) {
        val result = index.locked {
            val used = coverHashes().toSet()
            val limit = clock() - MIN_AGE_MS
            var orphans = 0
            var temps = 0
            for (file in store.entries()) {
                if (file.lastModified() > limit) continue
                val name = file.name
                val isImage = name.endsWith(CoverStore.EXTENSION)
                val hash = name.removeSuffix(CoverStore.EXTENSION)
                when {
                    isImage && hash in used -> Unit
                    isImage -> {
                        forget(setOf(hash))
                        if (file.delete()) orphans++
                    }
                    // A temporary file of a store that crashed, or anything else that does not belong in the folder
                    else -> if (file.delete()) temps++
                }
            }
            val missing = used.filter { !store.file(it).isFile }
            Triple(orphans, temps, missing)
        }
        val cleared = index.clearCovers(result.third)
        if (cleared > 0) requestSync()
        CoverSweepResult(result.first, result.second, cleared).also { Log.i(TAG, it.summary) }
    }

    private companion object {
        const val TAG = "CoverCleanup"
        const val CHUNK = 500

        /** A file younger than this may belong to a store whose hash is not written yet. */
        const val MIN_AGE_MS = 5 * 60 * 1000L
    }
}
