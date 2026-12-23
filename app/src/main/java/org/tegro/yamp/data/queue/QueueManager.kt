package org.tegro.yamp.data.queue

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tegro.yamp.di.AppScope
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueuePolicy
import org.tegro.yamp.domain.queue.QueueStore
import org.tegro.yamp.domain.queue.QueueSummary
import org.tegro.yamp.domain.queue.RadioTarget
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.fitsQueueOf
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridgeApi

/**
 * The active queue in memory: its entries in play order and, aligned with them, the tracks the player works with
 * (neutral since phase 3 step 11). [cursorIndex] is -1 while nothing is current.
 */
data class ActiveQueue(
    val queue: PlayQueue,
    val entries: List<QueueEntry>,
    val tracks: List<Track>,
    val cursorIndex: Int
) {
    val cursorEntry: QueueEntry? get() = entries.getOrNull(cursorIndex)
    val cursorTrack: Track? get() = tracks.getOrNull(cursorIndex)
    val size: Int get() = entries.size
    fun indexOfEntry(entryId: Long): Int = entries.indexOfFirst { it.entryId == entryId }
}

/** An entry taken out of a queue at [index] (its place in play order then), kept so it can be put back. */
data class RemovedEntry(val index: Int, val entry: QueueEntry)

/**
 * Owns the list of queues and the active one (docs/phase-1-queues.md §3). Every operation is written to the
 * store before it returns (E3): nothing is held only in memory. The controller reads [active] and asks for
 * changes; it never edits a queue itself. One mutation at a time, in call order.
 */
@Singleton
class QueueManager @Inject constructor(
    private val store: QueueStore,
    private val tracks: QueueTrackBridgeApi,
    @AppScope private val scope: CoroutineScope,
    private val dispatchers: DispatcherProvider
) {
    private val mutex = Mutex()

    private val _active = MutableStateFlow<ActiveQueue?>(null)
    /** The active queue, or null before [load] and while there is none. */
    val active: StateFlow<ActiveQueue?> = _active.asStateFlow()

    /** Every queue for the switcher, with sizes, cursor entries and the active mark. */
    val queues: StateFlow<List<QueueSummary>> = store.summaries(store.activeQueueId())
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _loaded = MutableStateFlow(false)
    /** True once [load] has read the store (restore is read-only, DPI rule 2). */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Reads the active queue from the store. Writes nothing. */
    suspend fun load() = mutation {
        val id = store.activeQueueIdOnce()
        selection = id?.let { readActive(it) }
        loadedSuccessfully = true
    }

    // Single SELECTs already read a consistent snapshot. Avoid a writer transaction for these.
    suspend fun snapshot(): List<PlayQueue> = mutex.withLock { withContext(dispatchers.io) { store.queues() } }

    suspend fun queue(id: Long): PlayQueue? = mutex.withLock { withContext(dispatchers.io) { store.queue(id) } }

    // ---- queues

    suspend fun create(name: String, account: String): PlayQueue = mutation {
        val order = (store.queues().maxOfOrNull { it.sortOrder } ?: -1) + 1
        store.create(PlayQueue(id = 0L, name = name, kind = QueueKind.STATIC, account = account, sortOrder = order))
    }

    /** Only an explicit choice may bind an old, unassigned Yandex list. Keep the entries and cursor. */
    suspend fun assignLegacy(queueId: Long, owner: AccountId, allowed: (AccountId) -> Boolean): Boolean = mutation {
        val queue = store.queue(queueId) ?: return@mutation false
        if (queue.account != null || !queue.acceptsAdditions) return@mutation false
        if (owner.provider != org.tegro.yamp.domain.account.Provider.YANDEX || owner.id.isBlank()) return@mutation false
        val entries = store.entries(queueId)
        if (entries.any { !it.ref.fitsQueueOf(owner, owner) } || !allowed(owner)) return@mutation false
        store.update(queue.copy(account = owner.value))
        refreshIfActive(queueId)
        true
    }

    suspend fun rename(queueId: Long, name: String) = mutation {
        store.queue(queueId)?.let { store.update(it.copy(name = name)) }
        refreshIfActive(queueId)
    }

    /** Removes the queue; if it was active, the next one in the list (or none) becomes active, paused. */
    suspend fun delete(queueId: Long, visible: (String?) -> Boolean): Boolean = mutation {
        val before = store.queues()
        val index = before.indexOfFirst { it.id == queueId }
        if (index < 0) return@mutation false
        store.delete(queueId)
        if (selection?.queue?.id == queueId) {
            // Visibility limits the replacement, not which saved queue its user may explicitly delete.
            fun eligible(queue: PlayQueue) = visible(queue.account) && queue.origin != PlayQueue.OFFLINE_MIX_ORIGIN
            val next = before.drop(index + 1).firstOrNull(::eligible) ?: before.take(index).lastOrNull(::eligible)
            activate(next?.id)
        }
        true
    }

    suspend fun duplicate(queueId: Long, name: String): PlayQueue? = mutation {
        val source = store.queue(queueId) ?: return@mutation null
        val order = (store.queues().maxOfOrNull { it.sortOrder } ?: -1) + 1
        // The copy stays with the account of the queue it was made from (D57)
        val copy = store.create(source.copy(id = 0L, name = name, kind = QueueKind.STATIC, seed = null, cursorEntryId = null, positionMs = 0L, sortOrder = order))
        val entries = store.entries(queueId)
        val written = store.replaceEntries(copy.id, entries)
        val cursor = source.cursorEntryId?.let { id -> entries.indexOfFirst { it.entryId == id } }?.takeIf { it >= 0 }?.let { written[it].entryId }
        store.saveCursor(copy.id, cursor, 0L)
        copy.copy(cursorEntryId = cursor)
    }

    suspend fun clear(queueId: Long) = mutation {
        store.replaceEntries(queueId, emptyList())
        store.saveCursor(queueId, null, 0L)
        refreshIfActive(queueId)
    }

    suspend fun reorderQueues(idsInOrder: List<Long>) = mutation {
        val byId = store.queues().associateBy { it.id }
        idsInOrder.forEachIndexed { i, id -> byId[id]?.let { if (it.sortOrder != i) store.update(it.copy(sortOrder = i)) } }
    }

    /** Saves the active queue's position, then makes [queueId] active; the caller shows it paused at its cursor. */
    suspend fun switchTo(queueId: Long, currentPositionMs: Long?) = mutation {
        if (store.queue(queueId) == null) return@mutation
        if (currentPositionMs != null) selection?.let { store.saveCursor(it.queue.id, it.cursorEntry?.entryId, currentPositionMs) }
        activate(queueId)
    }

    /** Saves the active queue's position and makes no queue active (the last account signed out, D62). */
    suspend fun leave(currentPositionMs: Long?) = mutation {
        if (currentPositionMs != null) selection?.let { store.saveCursor(it.queue.id, it.cursorEntry?.entryId, currentPositionMs) }
        activate(null)
    }

    /** Any queue as stored, looked at without making it active (a removed account's queue, D62). */
    suspend fun peek(queueId: Long): ActiveQueue? = mutation { readActive(queueId) }

    /** Select and fill in one transaction. Only History may insert into an existing compatible queue. */
    internal suspend fun playList(
        source: AccountId,
        list: List<Track>,
        start: Int,
        origin: String,
        name: String,
        position: Long?,
        insert: Boolean,
        allowed: (AccountId) -> Boolean
    ): ActiveQueue? = mutation {
        if (start !in list.indices || list.any { !it.ref.fitsQueueOf(source, source) }) return@mutation null
        val current = selection
        val all = store.queues()
        val mix = origin == PlayQueue.OFFLINE_MIX_ORIGIN
        val compatible = current?.queue?.takeIf { q ->
            insert && q.acceptsAdditions &&
                list.all { it.ref.fitsQueueOf(q.account?.let(::AccountId), source) }
        }
        val target = compatible ?: all.filter {
            it.account == source.value && if (mix) it.origin == origin else it.acceptsAdditions
        }.maxWithOrNull(compareBy<PlayQueue> { it.id == current?.queue?.id }.thenBy { it.updatedAt })
        val owner = target?.account?.let(::AccountId) ?: source
        if (!allowed(owner)) return@mutation null
        val queue = target ?: store.create(
            PlayQueue(0L, name, QueueKind.STATIC, account = source.value, sortOrder = (all.maxOfOrNull { it.sortOrder } ?: -1) + 1)
        )
        if (position != null && current != null && current.queue.id != queue.id) {
            store.saveCursor(current.queue.id, current.cursorEntry?.entryId, position)
        }
        tracks.remember(list)
        val entries = if (insert) {
            val cursor = store.entries(queue.id).indexOfFirst { it.entryId == queue.cursorEntryId }
            store.insertEntries(queue.id, cursor + 1, list.map(::entryOf))
        } else {
            store.update(queue.copy(origin = origin, shuffle = false))
            store.replaceEntries(queue.id, list.map(::entryOf))
        }
        store.saveCursor(queue.id, entries[start].entryId, 0L)
        activate(queue.id)
        selection
    }

    /** Re-read the named destination under the mutation lock; never accept a partial batch. */
    internal suspend fun add(
        queueId: Long,
        list: List<Track>,
        source: AccountId,
        activeOnly: Boolean,
        next: Boolean,
        allowed: (AccountId) -> Boolean
    ): Boolean = mutation {
        val queue = store.queue(queueId) ?: return@mutation false
        val owner = queue.account?.let(::AccountId) ?: return@mutation false
        val current = selection?.takeIf { it.queue.id == queueId && it.queue.account == queue.account }
        val editable = if (activeOnly) current != null && queue.acceptsActiveEdits else queue.acceptsAdditions
        if (!editable || list.isEmpty() || !allowed(owner)) return@mutation false
        if (list.any { !it.ref.fitsQueueOf(owner, source) }) return@mutation false
        val at = when {
            next && current != null -> current.cursorIndex + 1
            queue.shuffle && current != null -> QueuePolicy.randomInsertPosition(current.cursorIndex, current.size, Random.Default)
            else -> store.entries(queueId).size
        }
        tracks.remember(list)
        store.insertEntries(queueId, at, list.map(::entryOf))
        refreshIfActive(queueId)
        true
    }

    internal suspend fun createWith(
        name: String,
        list: List<Track>,
        owner: AccountId,
        source: AccountId,
        allowed: (AccountId) -> Boolean
    ): Boolean = mutation {
        val order = (store.queues().maxOfOrNull { it.sortOrder } ?: -1) + 1
        if (list.any { !it.ref.fitsQueueOf(owner, source) } || !allowed(owner)) return@mutation false
        val created = store.create(PlayQueue(0L, name, QueueKind.STATIC, account = owner.value, sortOrder = order))
        if (list.isNotEmpty()) {
            tracks.remember(list)
            store.insertEntries(created.id, 0, list.map(::entryOf))
        }
        true
    }

    // ---- content

    suspend fun remove(entryId: Long) = mutation {
        val active = selection ?: return@mutation
        if (active.indexOfEntry(entryId) < 0 || active.cursorEntry?.entryId == entryId) return@mutation
        store.removeEntry(entryId)
        store.reorder(active.queue.id, store.entries(active.queue.id).map { it.entryId })
        refreshActive()
    }

    /**
     * Puts removed entries back where they were (Undo of a dislike): each at its old index, lowest first, so the
     * later ones land where they stood too. Returns the new entries in the same order as [removed] sorted by index.
     */
    suspend fun restore(queueId: Long, removed: List<RemovedEntry>): List<QueueEntry> = mutation {
        val written = removed.sortedBy { it.index }.flatMap { r ->
            val size = store.entries(queueId).size
            store.insertEntries(queueId, r.index.coerceIn(0, size), listOf(r.entry))
        }
        refreshIfActive(queueId)
        written
    }

    /** Moves an entry to the place of [targetEntryId] (drag in the queue sheet). */
    suspend fun move(entryId: Long, targetEntryId: Long) = mutation {
        val active = selection ?: return@mutation
        val ids = active.entries.map { it.entryId }.toMutableList()
        val from = ids.indexOf(entryId)
        val to = ids.indexOf(targetEntryId)
        if (from < 0 || to < 0 || from == to) return@mutation
        ids.add(to, ids.removeAt(from))
        store.reorder(active.queue.id, ids)
        refreshActive()
    }

    // ---- cursor and modes

    suspend fun moveCursor(entryId: Long, positionMs: Long = 0L) = mutation {
        val active = selection ?: return@mutation
        val index = active.indexOfEntry(entryId)
        if (index < 0) return@mutation
        store.saveCursor(active.queue.id, entryId, positionMs)
        selection = active.copy(queue = active.queue.copy(cursorEntryId = entryId, positionMs = positionMs), cursorIndex = index)
    }

    /** The periodic and on-pause save of where the cursor track is. */
    suspend fun savePosition(positionMs: Long, expectedEntry: Long? = null) = mutation {
        val active = selection ?: return@mutation
        if (expectedEntry != null && active.cursorEntry?.entryId != expectedEntry) return@mutation
        store.saveCursor(active.queue.id, active.cursorEntry?.entryId, positionMs)
        selection = active.copy(queue = active.queue.copy(positionMs = positionMs))
    }

    suspend fun setShuffle(on: Boolean) = mutation {
        val active = selection ?: return@mutation
        val order = if (on) QueuePolicy.shuffled(active.entries, active.cursorEntry?.entryId) else QueuePolicy.unshuffled(active.entries)
        store.reorder(active.queue.id, order)
        store.update(active.queue.copy(shuffle = on))
        refreshActive()
    }

    suspend fun setRepeat(mode: RepeatMode) = mutation {
        val active = selection ?: return@mutation
        store.update(active.queue.copy(repeat = mode))
        selection = active.copy(queue = active.queue.copy(repeat = mode))
    }

    /** The first ordinary queue of a Jellyfin or device account, created only when none exists. */
    suspend fun defaultQueue(account: String, name: String): PlayQueue = mutation {
        store.queues().filter { it.account == account && it.acceptsAdditions }.minByOrNull { it.sortOrder }
            ?: store.create(
                PlayQueue(id = 0L, name = name, kind = QueueKind.STATIC, account = account,
                    sortOrder = (store.queues().maxOfOrNull { it.sortOrder } ?: -1) + 1)
            )
    }

    // ---- dynamic queues (My Wave)

    /** The WAVE queue of an account, created empty on first use. */
    suspend fun waveQueue(account: String, name: String): PlayQueue = mutation {
        store.queues().firstOrNull { it.kind == QueueKind.WAVE && it.account == account }
            ?: store.create(PlayQueue(id = 0L, name = name, kind = QueueKind.WAVE, account = account, sortOrder = -1))
    }

    /**
     * Appends a fetched batch to a dynamic queue; what is already there is not added twice. A radio without
     * Keep drops its played head at the same time (D52), in the same mutation.
     */
    suspend fun appendFetched(queueId: Long, tracks: List<Track>) = mutation {
        val queue = store.queue(queueId) ?: return@mutation
        val existing = store.entries(queueId)
        val have = existing.map { it.ref.id }.toSet()
        val fresh = tracks.filter { it.ref.id !in have }
        if (fresh.isEmpty()) return@mutation
        this@QueueManager.tracks.remember(fresh)
        store.insertEntries(queueId, existing.size, fresh.map { entryOf(it) })
        if (queue.kind == QueueKind.RADIO) {
            val cursor = queue.cursorEntryId?.let { id -> existing.indexOfFirst { it.entryId == id } } ?: -1
            val trimmed = QueuePolicy.radioTrim(existing, cursor, queue.keepHistory)
            if (trimmed.isNotEmpty()) {
                trimmed.forEach { store.removeEntry(it) }
                store.reorder(queueId, store.entries(queueId).map { it.entryId })
            }
        }
        refreshIfActive(queueId)
    }

    // ---- radios (docs/phase-2-radio.md §3)

    /**
     * Starts a radio (D51): a new RADIO queue, or an existing radio re-seeded in place — its tracks dropped, the
     * name following the seed. [first] is what plays before the first batch (the seed track, or nothing). The
     * cursor is on the first entry; the caller switches to the queue and plays it. A new radio is bound to [account];
     * a re-seeded one keeps its own (D61).
     */
    suspend fun startRadio(
        target: RadioTarget,
        seed: String,
        name: String,
        keepHistory: Boolean,
        first: List<Track>,
        account: String,
        allowed: (AccountId) -> Boolean
    ): PlayQueue? = mutation {
        val previous = if (target is RadioTarget.Replace) {
            store.queue(target.queueId)?.takeIf { it.kind == QueueKind.RADIO } ?: return@mutation null
        } else null
        val owner = if (previous != null) previous.account?.let(::AccountId) ?: return@mutation null else AccountId(account)
        if (!allowed(owner) || first.any { !it.ref.fitsQueueOf(owner, owner) }) return@mutation null
        val queue = when (target) {
            is RadioTarget.New -> {
                val order = (store.queues().maxOfOrNull { it.sortOrder } ?: -1) + 1
                store.create(PlayQueue(id = 0L, name = name, kind = QueueKind.RADIO, account = owner.value, seed = seed, keepHistory = keepHistory, sortOrder = order))
            }
            is RadioTarget.Replace -> {
                checkNotNull(previous).copy(name = name, seed = seed, keepHistory = keepHistory, origin = null, shuffle = false)
            }
        }
        this@QueueManager.tracks.remember(first)
        val written = store.replaceEntries(queue.id, first.map { entryOf(it) })
        val cursor = written.firstOrNull()?.entryId
        store.update(queue)
        store.saveCursor(queue.id, cursor, 0L)
        refreshIfActive(queue.id)
        queue.copy(cursorEntryId = cursor, positionMs = 0L)
    }

    /** Keep on or off (D52): the flag only — the trim is tied to refills. */
    suspend fun setKeepHistory(queueId: Long, on: Boolean) = mutation {
        val queue = store.queue(queueId)?.takeIf { it.kind == QueueKind.RADIO } ?: return@mutation
        if (queue.keepHistory == on) return@mutation
        store.update(queue.copy(keepHistory = on))
        refreshIfActive(queueId)
    }

    /** A dynamic queue switches its seed (wave by track, return to My Wave): new content after the cursor. */
    suspend fun restartDynamic(queueId: Long, seed: String?, keepUpToCursor: Boolean, tracks: List<Track>) = mutation {
        val queue = store.queue(queueId) ?: return@mutation
        val active = selection?.takeIf { it.queue.id == queueId }
        val kept = active?.takeIf { keepUpToCursor && it.cursorIndex >= 0 }
        this@QueueManager.tracks.remember(tracks)
        // The playing entry and its history keep their IDs across tuning and seed changes.
        val cursor = if (kept == null) {
            store.replaceEntries(queueId, tracks.map { entryOf(it) }).firstOrNull()?.entryId
        } else {
            val from = kept.cursorIndex + 1
            kept.entries.drop(from).forEach { store.removeEntry(it.entryId) }
            if (tracks.isNotEmpty()) store.insertEntries(queueId, from, tracks.map { entryOf(it) })
            kept.cursorEntry?.entryId
        }
        store.update(queue.copy(seed = seed))
        store.saveCursor(queueId, cursor, if (kept != null) queue.positionMs else 0L)
        refreshIfActive(queueId)
    }

    // ---- internals

    private class Pending(var selection: ActiveQueue?, var loadedSuccessfully: Boolean)

    // Keep publication inside the lock. Check the caller before Room commits, then finish
    // publishing even if cancellation arrives while Room is returning to the IO dispatcher.
    private suspend fun <T> mutation(block: suspend Pending.() -> T): T = mutex.withLock {
        withContext(dispatchers.io) {
            val caller = currentCoroutineContext()
            val pending = Pending(_active.value, _loaded.value)
            withContext(NonCancellable) {
                val result = store.atomic {
                    caller.ensureActive()
                    pending.block().also { caller.ensureActive() }
                }
                _active.value = pending.selection
                _loaded.value = pending.loadedSuccessfully
                result
            }
        }
    }

    private suspend fun Pending.activate(queueId: Long?) {
        store.setActiveQueueId(queueId)
        selection = queueId?.let { readActive(it) }
    }

    private suspend fun Pending.refreshActive() {
        selection?.let { selection = readActive(it.queue.id) }
    }

    private suspend fun Pending.refreshIfActive(queueId: Long) {
        if (selection?.queue?.id == queueId) refreshActive()
    }

    private suspend fun readActive(queueId: Long): ActiveQueue? {
        val queue = store.queue(queueId) ?: return null
        val entries = store.entries(queueId)
        val shown = tracks.recall(entries)
        val cursor = queue.cursorEntryId?.let { id -> entries.indexOfFirst { it.entryId == id } } ?: -1
        return ActiveQueue(queue, entries, shown, cursor)
    }

    private fun entryOf(track: Track) = QueueEntry(
        entryId = 0L, queueId = 0L, position = 0, originalPosition = 0,
        // The track's own ref: a Jellyfin entry stays Jellyfin, so it resolves through its account (step 23)
        ref = track.ref,
        title = track.title,
        artist = track.artists.joinToString(", ") { it.name },
        coverUrl = track.cover?.key,
        durationMs = track.durationMs ?: 0L
    )
}

private suspend fun QueueStore.activeQueueIdOnce(): Long? = activeQueueId().first()
