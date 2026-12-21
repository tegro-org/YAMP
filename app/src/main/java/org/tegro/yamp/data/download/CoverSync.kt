package org.tegro.yamp.data.download

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.cache.OriginCoverWrite
import org.tegro.yamp.data.diagnostics.DiagnosticLog
import org.tegro.yamp.data.cache.TrackCoverWrite
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.fitsQueueOf
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** Why a cover run was asked for: the journal's run line says it (the first request of a burst names the run). */
enum class CoverSyncWhy(val label: String) {
    START("start"),
    PULL("pull"),
    AFTER_DOWNLOAD("after-download"),
    NETWORK_BACK("network-back"),

    /** Rows lost their hash because their file was gone ([CoverCleanup]). */
    CLEANUP("cleanup"),
    UNKNOWN("unknown");

    companion object {
        fun of(label: String?): CoverSyncWhy = entries.firstOrNull { it.label == label } ?: UNKNOWN
    }
}

/** What one [CoverSync] run did: images written ([stored]), images found already there or fetched once for several rows ([reused]), URLs that failed. */
data class CoverSyncResult(val stored: Int, val reused: Int, val failed: Int, val rows: Int) {
    val summary: String get() = "Covers: stored $stored, reused $reused, failed $failed ($rows rows)"
}

/**
 * Gives every download its local cover (5c-2, docs/phase-5c-download-covers-and-badges.md §3, §4): capture of new downloads and the
 * backfill of old ones are this one run. It finds the rows and origins that have a cover URL and no `coverHash`, stores each distinct
 * owner and URL once through [CoverStore], writes the hashes (one transaction per batch), and lets a row with no cover of its own take its
 * origin's. A URL that fails is skipped and found again by the next run. It never touches an audio file, never fails a download and
 * is not counted by the banner's [DownloadStatus]. Blocking on the network: run it off the main thread ([CoverSyncWorker]).
 */
@Singleton
class CoverSync internal constructor(
    private val index: DownloadIndex,
    private val store: CoverStore,
    private val session: (AccountId) -> Long? = { 0L },
    /** One line of the journal (tag `COVERS`, no URL, token or id ever); may be called from any thread but the main one. */
    private val journal: (String) -> Unit = {}
) {
    @Inject
    constructor(index: DownloadIndex, store: CoverStore, log: DiagnosticLog, accounts: DownloadAccounts, activity: DownloadActivity, gate: PlusGate) :
        this(index, store, { owner ->
            activity.generation(owner).takeIf { accounts.contains(owner) && !activity.isLeaving(owner) && !gate.blocks(owner) }
        }, { log.event(StoredCovers.JOURNAL_TAG, it) })

    /**
     * One run. Its journal lines: `run start (pull): 14 rows without a hash` (all download rows and items with a NULL hash; of those
     * [CoverCandidates] have a URL to fetch), then `run end: stored 2, reused 1, failed 0 (14 rows)`, or `run failed: IOException`.
     * The summary also goes to logcat.
     */
    suspend fun run(why: CoverSyncWhy = CoverSyncWhy.UNKNOWN): CoverSyncResult {
        journal("run start (${why.label}): ${index.rowsWithoutCoverHash()} rows without a hash")
        try {
            val run = Run()
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!run.nextBatch()) break
            }
            // Items now have their hashes: a track with no cover of its own takes its item's (a copy, no fetch)
            val rows = run.rows + index.inheritOriginCovers()
            return CoverSyncResult(run.stored, run.reused, run.failed, rows).also {
                Log.i(TAG, it.summary)
                journal("run end: ${it.summary.removePrefix("Covers: ")}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            journal("run cut")
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Only the kind of failure: a message may carry a URL
            journal("run failed: ${e.javaClass.simpleName}")
            throw e
        }
    }

    private data class Resource(val account: AccountId, val generation: Long, val url: String)

    private inner class Run {
        private val attempted = HashSet<Resource>()
        var stored = 0
        var reused = 0
        var failed = 0
        var rows = 0

        private fun resource(owner: String, url: String?): Resource? {
            val account = AccountId(owner)
            val generation = session(account) ?: return null
            return Resource(account, generation, url ?: return null).takeUnless { it in attempted }
        }

        /** Bound before deduplication: two users on one server may have different image permissions. */
        suspend fun nextBatch(): Boolean {
            val found = index.coverCandidates()
            val origins = found.origins.mapNotNull { origin -> resource(origin.account, origin.coverUrl)?.let { it to origin.id } }
            val tracks = found.tracks.mapNotNull { row ->
                val ref = TrackRef.parse(row.ref) ?: return@mapNotNull null
                found.holders[row.trackId].orEmpty().sortedBy { it != row.fetchAccount }.firstNotNullOfOrNull { holder ->
                    if (!ref.fitsQueueOf(AccountId(holder))) null else resource(holder, row.coverUrl)
                }?.let { it to row.trackId }
            }
            val batch = (origins.map { it.first } + tracks.map { it.first }).distinct().take(BATCH_URLS)
            if (batch.isEmpty()) return false
            val resolved = batch.associateWith { fetch(it) }.filterKeys { session(it.account) == it.generation }
            val originWrites = origins.mapNotNull { (key, id) -> resolved[key]?.let { OriginCoverWrite(id, key.url, it) } }
            val trackWrites = tracks.mapNotNull { (key, id) -> resolved[key]?.let { TrackCoverWrite(id, key.url, it, key.account.value) } }
            rows += index.writeCovers(trackWrites, originWrites)
            lostFiles((originWrites.map { it.hash } + trackWrites.map { it.hash }).distinct())
            return true
        }

        /**
         * A release ([CoverCleanup]) may have deleted a file between its being stored and its hash being written (it saw no row for it):
         * the hashes of files that are not there are taken back, the rows are found again by the next run.
         */
        private suspend fun lostFiles(hashes: List<String>) {
            val lost = hashes.filter { !store.file(it).isFile }
            if (lost.isEmpty()) return
            rows -= index.clearCovers(lost)
            failed += lost.size
        }

        private suspend fun fetch(resource: Resource): String? {
            currentCoroutineContext().ensureActive()
            attempted += resource
            if (session(resource.account) != resource.generation) return null
            val saved = store.save(resource.url, resource.account)
            if (saved == null) {
                failed++
            } else {
                if (saved.created) stored++ else reused++
            }
            return saved?.hash
        }
    }

    private companion object {
        const val TAG = "CoverSync"
        const val BATCH_URLS = 25
    }
}

/** The one unique work that runs [CoverSync]; the scheduler and the worker agree on its name through here. */
internal const val COVER_SYNC_WORK = "download_covers"

/**
 * Starts [CoverSync] as WorkManager's unique work (KEEP: a run that is queued or running already covers a new request, and it reads the
 * rows when it starts), on any connection like the audio downloads. A request is only an enqueue, made off the caller's thread
 * and debounced, so a burst of finished files makes one.
 */
@Singleton
class CoverSyncScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The reason of the first request of the burst being debounced: it names the run. */
    private val pending = AtomicReference<CoverSyncWhy?>(null)

    init {
        @OptIn(FlowPreview::class)
        requests.debounce(SETTLE_MS).onEach { enqueue(pending.getAndSet(null) ?: CoverSyncWhy.UNKNOWN) }.launchIn(scope)
    }

    /** Asks for a run soon, for [why]; never blocks. */
    fun request(why: CoverSyncWhy) {
        pending.compareAndSet(null, why)
        requests.tryEmit(Unit)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun enqueue(why: CoverSyncWhy) {
        try {
            val work = OneTimeWorkRequestBuilder<CoverSyncWorker>()
                .setInputData(workDataOf(CoverSyncWorker.KEY_WHY to why.label))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresStorageNotLow(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(COVER_SYNC_WORK, ExistingWorkPolicy.KEEP, work)
        } catch (e: Exception) {
            Log.w(TAG, "The cover run was not queued: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "CoverSyncScheduler"
        const val SETTLE_MS = 2_000L
    }
}

/** The worker of [COVER_SYNC_WORK]: one [CoverSync] run. Its dependencies come through an entry point, as the download worker's do. */
class CoverSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun coverSync(): CoverSync
    }

    override suspend fun doWork(): Result {
        val sync = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).coverSync()
        // Rows it could not do stay without a hash and are found by the next run: no retry here, a failed URL would only loop
        runCatching { sync.run(CoverSyncWhy.of(inputData.getString(KEY_WHY))) }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w("CoverSync", "A cover run failed: ${it.javaClass.simpleName}")
        }
        return Result.success()
    }

    companion object {
        /** The input data key that carries the run's [CoverSyncWhy] label. */
        const val KEY_WHY = "why"
    }
}
