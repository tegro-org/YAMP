package org.tegro.yamp.data.download

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.cache.CoverRef
import org.tegro.yamp.data.cache.DownloadDao
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.MembersChange
import org.tegro.yamp.data.cache.OriginCoverWrite
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.cache.TrackCoverWrite
import org.tegro.yamp.domain.account.AccountId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** An item the user chose (or an account's likes) with its counts: what progress, menus and Settings rows read. */
data class OriginState(
    val origin: DownloadOriginEntity,
    val total: Int,
    val done: Int,
    val pending: Int,
    val failed: Int,
    val bytes: Long,
    /** A single-song item whose song the same account's likes download holds too: its Settings row is hidden. */
    val likeHeld: Boolean = false
) {
    val id: Long get() = origin.id
}

/**
 * What is a download, why, and where its bytes are (5a-6, docs/downloads.md): the `DOWNLOAD` rows of the cache database
 * ([DownloadDao]) with the sets every reader asks, held in memory so no row, scan or `stat` is needed on the main thread
 * or between tracks. Refreshed from Room on IO after each write, and when the card comes or goes.
 *
 * It owns data only: it never reads a likes list nor touches a file. The keep rule that needs them (a file stays while an
 * account has a reason or a signed-in account likes it) is applied by [DownloadCleanup], which asks this index for the
 * rows and writes the outcome back. Not to be confused with the Playback cache's `CacheIndex`.
 */
@Singleton
class DownloadIndex internal constructor(
    private val daoOf: () -> DownloadDao,
    /** Whether the card's folder is there: a `CARD` row while it is not is not a download that can play. */
    private val cardMounted: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Inject
    constructor(@ApplicationContext context: Context, card: CardStorage) :
        this({ CacheDatabase.get(context).downloads() }, { card.cardRoot() != null })

    private val dao by lazy(daoOf)

    /** Held by every change of the rows and by every decision that deletes a file on them: check, then act. */
    private val mutex = Mutex()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _downloadedIds = MutableStateFlow<Set<String>>(emptySet())

    /** The tracks that are `DONE` and whose file can be read now (any account's: the badge is device-wide). */
    val downloadedIds: StateFlow<Set<String>> = _downloadedIds.asStateFlow()

    private val _availabilityVersion = MutableStateFlow(0)
    internal val availabilityVersion = _availabilityVersion.asStateFlow()

    private val _sizeBytes = MutableStateFlow(0L)

    /** Σ bytes of those tracks: the Downloads total, files held by a like alone included. */
    val sizeBytes: StateFlow<Long> = _sizeBytes.asStateFlow()

    private val _cardOut = MutableStateFlow(0)

    /** How many `DONE` files sit on the SD card while it is not inserted: they do not play and stay (Settings says so). */
    val cardOut: StateFlow<Int> = _cardOut.asStateFlow()

    private val _origins = MutableStateFlow<List<OriginState>>(emptyList())

    /** Every item with its counts, refreshed with the rows (after each write): progress and the items' menus. */
    val origins: StateFlow<List<OriginState>> = _origins.asStateFlow()

    private val _coverRefs = MutableStateFlow<List<CoverRef>>(emptyList())

    /** Every cover key with a local image (download rows and origins), refreshed with the rows: what [StoredCovers] indexes (5c-3). */
    val coverRefs: StateFlow<List<CoverRef>> = _coverRefs.asStateFlow()

    /**
     * The one release path of the local covers (5c-4, docs/phase-5c-download-covers-and-badges.md §6), set by [CoverCleanup]: every row or
     * origin that goes, and every origin whose cover changes, shows here as a hash that [reload] saw before and no longer sees; a write
     * hands those hashes to it once the rows are published ([drainDroppedCovers]), and it deletes a file only if no row references the
     * hash any more. A hash lost while no hook is set is for the startup sweep.
     */
    @Volatile
    var onCoversDropped: (suspend (Set<String>) -> Unit)? = null

    /** The hashes some row or origin referenced at the last [reload] (guarded by it), and those that lost every reference since the last drain. */
    private var knownCovers: Set<String> = emptySet()
    private val droppedCovers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile
    private var owners: Map<String, Set<String>> = emptyMap()

    /** Per account: the `DONE` songs its items hold, readable now ([itemTracks]: without its likes item's). */
    @Volatile
    private var held: Map<String, Set<String>> = emptyMap()

    @Volatile
    private var heldByItems: Map<String, Set<String>> = emptyMap()

    @Volatile
    private var locations: Map<String, String> = emptyMap()

    /** The rows that are about to be published, for what keeps a side file per track (the quality sidecars). Runs on IO. */
    @Volatile
    var onLoaded: (List<StoredTrackEntity>) -> Unit = {}

    private val ready = CountDownLatch(1)

    /** Reads the rows once, off the thread that asked; every question waits for it a moment ([WAIT_MS]) at most. */
    fun start() {
        scope.launch { reload() }
    }

    /** Re-reads the rows (and the card's presence) and publishes the sets. Blocking, on IO. */
    // A storage error is logged and the sets stay as they were: the player must never fail on the index
    @Suppress("TooGenericExceptionCaught")
    @Synchronized
    fun reload() {
        try {
            val rows = dao.doneRows()
            val mounted = if (rows.any { it.location == Downloads.CARD }) cardMounted() else false
            val present = rows.filter { it.location != Downloads.CARD || mounted }
            onLoaded(present)
            locations = present.associate { it.trackId to it.location }
            val previousOwners = owners
            owners = dao.jellyfinOwners().groupBy({ it.trackId }, { it.account }).mapValues { it.value.toSet() }
            val members = dao.accountMembers().filter { it.trackId in locations }
            held = members.groupBy({ it.account }, { it.trackId }).mapValues { it.value.toSet() }
            heldByItems = members.filter { it.type != Downloads.LIKES && it.type != Downloads.FAVOURITES }
                .groupBy({ it.account }, { it.trackId }).mapValues { it.value.toSet() }
            val counts = dao.originCounts().associateBy { it.originId }
            val held = dao.songOriginsHeldByLikes().toSet()
            _origins.value = dao.origins().map { origin ->
                val c = counts[origin.id]
                OriginState(origin, c?.total ?: 0, c?.done ?: 0, c?.pending ?: 0, c?.failed ?: 0, c?.bytes ?: 0L, origin.id in held)
            }
            _sizeBytes.value = present.sumOf { it.bytes }
            _cardOut.value = rows.size - present.size
            _downloadedIds.value = present.mapTo(HashSet()) { it.trackId }
            if (previousOwners != owners) _availabilityVersion.update { it + 1 }
            _coverRefs.value = dao.coverRefs()
            val referenced = dao.coverHashes().toHashSet()
            if (onCoversDropped != null) droppedCovers += knownCovers - referenced
            knownCovers = referenced
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The download rows could not be read", e)
        } finally {
            ready.countDown()
        }
    }

    private fun awaitReady() {
        if (ready.count > 0L) runCatching { ready.await(WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    /** The first read is over (or gave up). */
    val isLoaded: Boolean get() = ready.count == 0L

    /** Waits for the first read, a moment at most: for a reader that has more than the sets to answer from. */
    fun awaitLoaded() = awaitReady()

    /** Whether [trackId] is a download that can be read now. From memory. */
    fun isDownloaded(trackId: String): Boolean {
        awaitReady()
        return trackId in _downloadedIds.value
    }

    /** The accounts a Jellyfin download is saved for: those whose origins hold it. Empty for a Yandex track. From memory. */
    fun ownersOf(trackId: String): Set<String> {
        awaitReady()
        return owners[trackId].orEmpty()
    }

    /**
     * The `DONE` songs that [account]'s items hold, likes item included, readable now: its downloads for the offline mix (docs/downloads.md).
     * A song a like holds with no item is not here (the account's likes say). From memory.
     */
    fun heldBy(account: String): Set<String> {
        awaitReady()
        return held[account].orEmpty()
    }

    /** [heldBy] without the account's likes item: what the Downloaded page lists beside the likes (songs and items). From memory. */
    fun itemTracksOf(account: String): Set<String> {
        awaitReady()
        return heldByItems[account].orEmpty()
    }

    /** A file is not where its row says: it stops counting at once, and an internal row goes (the card may only be out). */
    fun fileMissing(trackId: String) {
        val internal = locations[trackId] != Downloads.CARD
        _downloadedIds.update { it - trackId }
        if (!internal) return
        scope.launch {
            locked { deleteRow(trackId) }
            reload()
            drainDroppedCovers()
        }
    }

    // --- writes: one transaction each, then the sets are read again ---

    /** Runs [block] on IO with the rows held: nothing else changes them meanwhile. No reload. */
    suspend fun <T> locked(block: suspend DownloadDao.() -> T): T = withContext(Dispatchers.IO) { mutex.withLock { dao.block() } }

    private suspend fun <T> write(block: DownloadDao.() -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { dao.block() }.also {
            reload()
            drainDroppedCovers()
        }
    }

    /** Tells the sets that rows changed under [locked]; the covers that lost their last reference are released. */
    suspend fun changed() = withContext(Dispatchers.IO) {
        reload()
        drainDroppedCovers()
    }

    /**
     * Hands the hashes that lost their last reference to [onCoversDropped]; never with the rows held. A failure puts them back for the next
     * drain (the startup sweep is the net behind that), and a cancelled caller does not leave them half done.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun drainDroppedCovers() {
        val release = onCoversDropped ?: return
        val hashes = droppedCovers.toSet()
        if (hashes.isEmpty()) return
        droppedCovers.removeAll(hashes)
        withContext(kotlinx.coroutines.NonCancellable) {
            try {
                release(hashes)
            } catch (e: Exception) {
                droppedCovers += hashes
                Log.w(TAG, "Cover files were not released: ${e.javaClass.simpleName}")
            }
        }
    }

    /** A complete file: its row and the [holds] it now has, in one transaction (absorption included). */
    suspend fun recordFile(row: StoredTrackEntity, holds: List<DownloadHold>) {
        write { recordDone(row, holds, clock()) }
        // Replacing a lossless file can change playability without changing the set of track IDs.
        _availabilityVersion.update { it + 1 }
    }

    /** [holds] join a file that is already `DONE` (nothing was fetched); false when no `DONE` row is there to join. */
    suspend fun holdFile(trackId: String, snapshot: DownloadTrack?, holds: List<DownloadHold>): Boolean =
        write { holdDone(trackId, snapshot, holds, clock()) }

    /** Files moved between the storages: their rows follow. */
    suspend fun moved(items: List<org.tegro.yamp.data.cache.MovedFile>) {
        if (items.isNotEmpty()) write { moved(items) }
    }

    /**
     * The likes (Jellyfin: favourites) of [account] hold [tracks] that are on the device: the account's origin is made
     * and they join it. Nothing is added for a track with no row, and nothing is removed. How many joined.
     */
    suspend fun holdLikes(account: AccountId, tracks: List<DownloadTrack>): Int {
        if (tracks.isEmpty()) return 0
        return write {
            val originId = ensureOrigin(likesHold(account), null, null, clock())
            val before = memberIds(originId).size
            addMembers(originId, tracks, clock(), queue = false)
            memberIds(originId).size - before
        }
    }

    /**
     * A fresh, successful likes list of [account]: members of its likes origin that are no longer liked leave it. Nothing
     * is added. The tracks left with no member are returned for the cleanup to decide.
     */
    suspend fun reconcileLikes(account: AccountId, liked: List<DownloadTrack>): List<String> = write {
        val origin = origin(account.value, Downloads.likesType(account.value), "") ?: return@write emptyList()
        val current = memberIds(origin.id).toSet()
        val keep = liked.filter { it.trackId in current }
        setMembers(origin.id, keep, clock(), queue = false)?.released.orEmpty()
    }

    /** [trackId] leaves the likes origin of [account] (an unlike). True when no member of any account holds it now. */
    suspend fun removeLike(account: AccountId, trackId: String): Boolean = write {
        val origin = origin(account.value, Downloads.likesType(account.value), "")
        if (origin == null) memberCount(trackId) == 0 else removeMember(origin.id, trackId)
    }

    /** The origin goes with its members; the tracks nothing holds now. */
    suspend fun removeOrigin(originId: Long): List<String> = write { removeOrigin(originId) }

    /** Every origin of [account] goes; the tracks nothing holds now. */
    suspend fun removeAccount(account: AccountId): List<String> = write { removeAccount(account.value) }

    /** Every origin of every account goes; every track is released. */
    suspend fun removeAllOrigins(): List<String> = write { removeAllOrigins() }

    /** The likes origin of [account], if it has one. */
    suspend fun likesOrigin(account: AccountId): DownloadOriginEntity? = withContext(Dispatchers.IO) {
        dao.origin(account.value, Downloads.likesType(account.value), "")
    }

    suspend fun holdersOf(account: AccountId, trackId: String): List<DownloadOriginEntity> = withContext(Dispatchers.IO) {
        dao.holdersOf(account.value, trackId)
    }

    suspend fun rowsWithoutMembers(): List<StoredTrackEntity> = withContext(Dispatchers.IO) { dao.rowsWithoutMembers() }

    suspend fun rowsOf(trackIds: Collection<String>): List<StoredTrackEntity> = withContext(Dispatchers.IO) {
        trackIds.distinct().chunked(CHUNK).flatMap { dao.rowsIn(it) }
    }

    /** Every `DONE` download row: what the quality upgrade offers a better copy of. */
    suspend fun doneRows(): List<StoredTrackEntity> = withContext(Dispatchers.IO) { dao.doneRows() }

    suspend fun allRowIds(): Set<String> = withContext(Dispatchers.IO) { dao.rowIds().toSet() }

    /** The backfill's write: every row not there yet, every hold of it; what is there stays. How many rows were new. */
    suspend fun adopt(rows: List<StoredTrackEntity>, holds: Map<String, List<DownloadHold>>): Int {
        if (rows.isEmpty()) return 0
        return write { adopt(rows, holds, clock()) }
    }

    /** The members a refresh or a likes sync wrote may have changed what is absorbed; the change as the DAO reports it. */
    suspend fun setMembers(originId: Long, tracks: List<DownloadTrack>, queue: Boolean, requeue: Boolean = queue): MembersChange? =
        write { setMembers(originId, tracks, clock(), queue, requeue) }

    /** Adds [tracks] after the members the origin has; nothing is removed. Null when the origin no longer exists. */
    suspend fun addMembers(originId: Long, tracks: List<DownloadTrack>, queue: Boolean, requeue: Boolean = queue): MembersChange? =
        write { addMembers(originId, tracks, clock(), queue, requeue) }

    /** The origin of [hold], made or updated; its id. A user's tap or a trigger that may create an item. */
    suspend fun ensureOrigin(hold: DownloadHold, subtitle: String?, coverUrl: String?): Long =
        write { ensureOrigin(hold, subtitle, coverUrl, clock()) }

    /** Sign-out and removal cannot race the eligibility check or recreate a stale refresh's origin. */
    internal suspend fun startItem(
        spec: ItemSpec, tracks: List<DownloadTrack>, replace: Boolean, requeue: Boolean,
        expectedId: Long?, eligible: () -> Boolean
    ): Pair<Long, MembersChange>? = write {
        if (!eligible()) return@write null
        if (expectedId != null && origin(spec.account.value, spec.type, spec.itemRef)?.id != expectedId) return@write null
        val now = clock()
        val id = ensureOrigin(spec.hold(), spec.subtitle, spec.coverUrl, now)
        val change = if (replace) setMembers(id, tracks, now, true, requeue) else addMembers(id, tracks, now, true, requeue)
        change?.let { id to it }
    }

    // --- covers (5c-2): `CoverSync`'s reads and writes ---

    /** The download rows and the origins that have a cover URL and no local image yet. */
    suspend fun coverCandidates(): CoverCandidates = withContext(Dispatchers.IO) {
        CoverCandidates(dao.originsWithoutCover(), dao.tracksWithoutCover(), dao.coverHolders().groupBy({ it.trackId }, { it.account }))
    }

    /** How many download rows and items have no local image yet (with or without a cover URL). */
    suspend fun rowsWithoutCoverHash(): Int = withContext(Dispatchers.IO) { dao.rowsWithoutCoverHash() }

    /** A batch of image hashes, in one transaction; a row whose URL changed meanwhile is left alone. How many rows were written. */
    suspend fun writeCovers(tracks: List<TrackCoverWrite>, origins: List<OriginCoverWrite>): Int =
        if (tracks.isEmpty() && origins.isEmpty()) 0 else write { writeCovers(tracks, origins) }

    /** Rows with no cover of their own take their origin's hash. How many. */
    suspend fun inheritOriginCovers(): Int = write { inheritOriginCovers() }

    /** Rows and origins that hold any of [hashes] forget them (their file is gone): the next cover run stores the images again. How many rows. */
    suspend fun clearCovers(hashes: Collection<String>): Int = if (hashes.isEmpty()) 0 else write { clearCovers(hashes.toList()) }

    /** The origin of an item; null when it is not downloaded by [account]. */
    suspend fun originOf(account: AccountId, type: String, itemRef: String): DownloadOriginEntity? =
        withContext(Dispatchers.IO) { dao.origin(account.value, type, itemRef) }

    suspend fun originById(id: Long): DownloadOriginEntity? = withContext(Dispatchers.IO) { dao.originById(id) }

    /** The ids of [originId]'s members, in the item's order. */
    suspend fun memberIdsOf(originId: Long): List<String> = withContext(Dispatchers.IO) { dao.memberIds(originId) }

    /** The origins that hold [trackId] (of every account). */
    suspend fun originsHolding(trackId: String): List<Long> = withContext(Dispatchers.IO) { dao.originsHolding(trackId) }

    /** The accounts whose origins hold [trackId]. */
    suspend fun accountsHolding(trackId: String): List<String> = withContext(Dispatchers.IO) { dao.accountsHolding(trackId) }

    /** The queued rows some item holds, oldest first. */
    suspend fun pendingHeld(): List<StoredTrackEntity> = withContext(Dispatchers.IO) { dao.pendingHeld() }

    /** Whether the row of [trackId] is still there (a removal that nothing else wanted deletes it). */
    suspend fun hasRow(trackId: String): Boolean = withContext(Dispatchers.IO) { dao.row(trackId) != null }

    /** The row of [trackId]. */
    suspend fun rowOf(trackId: String): StoredTrackEntity? = withContext(Dispatchers.IO) { dao.row(trackId) }

    /** The origin's queued rows that nothing else holds, except [current], are marked failed. How many. */
    suspend fun stop(originId: Long, current: String?): Int = write { stop(originId, current) }

    /** The members of [originId] no other origin holds, with their rows: what removing the item may free. */
    suspend fun exclusiveRows(originId: Long): List<StoredTrackEntity> = withContext(Dispatchers.IO) {
        dao.exclusiveMembers(originId).chunked(CHUNK).flatMap { dao.rowsIn(it) }
    }

    /** The rows of [originId]'s members in the item's order (the details of a Settings row, the Downloaded page). */
    suspend fun memberRows(originId: Long): List<StoredTrackEntity> = withContext(Dispatchers.IO) { dao.memberRows(originId) }

    /** One failed row goes to the end of the queue («Retry»). True when it was failed. */
    suspend fun requeueOne(originId: Long, account: AccountId, trackId: String): Boolean =
        write { requeueOne(originId, account.value, trackId, clock()) } > 0

    /** Failed rows some item holds go to the end of the queue. How many. */
    suspend fun requeueFailed(): Int = write { requeueFailed(clock()) }

    /** A queued row failed (not for want of a connection). */
    suspend fun markFailed(trackId: String) {
        write { setState(trackId, Downloads.FAILED, clock()) }
    }

    private fun likesHold(account: AccountId) = DownloadHold(account.value, Downloads.likesType(account.value))

    private companion object {
        const val TAG = "DownloadIndex"
        const val WAIT_MS = 1_000L
        const val CHUNK = 500
    }
}

/** What [DownloadIndex.coverCandidates] found: origins first, so the rows that have no cover of their own can take theirs. */
data class CoverCandidates(
    val origins: List<DownloadOriginEntity>,
    val tracks: List<StoredTrackEntity>,
    val holders: Map<String, List<String>>
)

/** An index over an in-memory database that never leaves the process: for what is built without Hilt (tests). */
internal fun inMemoryDownloadIndex(context: Context, cardMounted: () -> Boolean = { false }): DownloadIndex {
    val db = androidx.room.Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    return DownloadIndex({ db.downloads() }, cardMounted)
}
