package org.tegro.yamp.data.history

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridgeApi
import org.tegro.yamp.di.AppScope
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** A history row with the track object the rows' actions need (the Phase 1 bridge, as the queues do). */
data class HistoryItem(val row: HistoryEntity, val track: org.tegro.yamp.domain.media.Track)

/**
 * The listening history (docs/phase-1b-history.md): every track that sounded, app-wide. The controller reports
 * [started] when the engine's sounding track becomes the current one and [stopped] when it stops sounding; the
 * same track sounding again while nothing else has started since (a pause and resume, a restart) adds to its row
 * instead of a new one, so a track never sits next to itself. Track 1 → track 2 → track 1 is three rows. Each
 * event is one write, in call order, on the IO dispatcher; nothing is recorded while the setting is off.
 */
@Singleton
class ListeningHistory(
    private val dao: HistoryDao,
    private val tracks: QueueTrackBridgeApi,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val dispatchers: DispatcherProvider,
    private val now: () -> Long
) {
    /** The injected form: the clock is a test seam only. */
    @Inject
    constructor(
        dao: HistoryDao,
        tracks: QueueTrackBridgeApi,
        settings: SettingsRepository,
        @AppScope scope: CoroutineScope,
        dispatchers: DispatcherProvider
    ) : this(dao, tracks, settings, scope, dispatchers, System::currentTimeMillis)

    /** The row of the track sounding now and what it had played before this time. */
    private class Open(val rowId: Long, val playedBefore: Long)

    private var open: Open? = null
    private var lastWrite: Job? = null

    /** [track] started sounding out of [queue] (null when it came from nowhere in particular). Stations are not kept. */
    fun started(track: org.tegro.yamp.domain.media.Track, queue: PlayQueue?) {
        if (track.ref.provider == org.tegro.yamp.domain.queue.MediaRef.PROVIDER_RADIO) return
        write {
            open = null
            if (!settings.listeningHistory.first()) return@write
            val time = now()
            // Only the newest row can take the same track: nothing started in between, so it is the same play
            val last = dao.newest()
            open = if (last != null && last.ref == track.ref.value) {
                Open(last.id, last.playedMs)
            } else {
                Open(dao.insertAndPrune(rowOf(track, queue, time), MAX_ROWS), 0L)
            }
        }
    }

    /** The sounding track stopped (next, pause, end) after [playedMs] of sound. */
    fun stopped(playedMs: Long) {
        write {
            val row = open ?: return@write
            open = null
            dao.updatePlayed(row.rowId, row.playedBefore + playedMs)
        }
    }

    /**
     * The newest rows, all queues or [queueId] only, each with its track object. [accounts]: the signed-in ones
     * (`AccountId.value`); here and below, another account's rows are not read.
     */
    fun items(queueId: Long?, accounts: List<String>, limit: Int = PAGE): Flow<List<HistoryItem>> =
        (if (queueId == null) dao.recent(accounts, limit) else dao.recentOf(queueId, accounts, limit)).map { rows ->
            withContext(dispatchers.io) { rows.zip(tracks.recall(rows.map { it.toEntry() }), ::HistoryItem) }
        }

    fun queues(accounts: List<String>): Flow<List<HistoryQueue>> = dao.queuesInHistory(accounts)

    fun countSince(sinceMs: Long, accounts: List<String>): Flow<Int> = dao.countSince(sinceMs, accounts)

    fun clear() = write {
        open = null
        dao.clear()
    }

    /** Waits for the writes asked for so far; the tests need it. */
    suspend fun awaitIdle() {
        lastWrite?.join()
    }

    /** One write after another, in call order, so a stop never lands before its start. */
    private fun write(block: suspend () -> Unit) {
        val previous = lastWrite
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            withContext(dispatchers.io) { block() }
        }
        lastWrite = job
        job.start()
    }

    private fun rowOf(track: org.tegro.yamp.domain.media.Track, queue: PlayQueue?, time: Long) = HistoryEntity(
        // The track's own ref: a Jellyfin row stays a Jellyfin track, played back under its account (step 25)
        ref = track.ref.value,
        trackId = track.ref.id,
        title = track.title,
        artist = track.artists.joinToString(", ") { it.name },
        coverUrl = track.cover?.key,
        durationMs = track.durationMs ?: 0L,
        startedAt = time,
        queueId = queue?.id,
        queueName = queue?.name,
        account = queue?.account
    )

    /** The row as a queue entry, for the track lookup (the stored track, or a stub from the display columns). */
    private fun HistoryEntity.toEntry() = QueueEntry(
        entryId = id, queueId = queueId ?: 0L, position = 0, originalPosition = 0,
        ref = TrackRef(ref), title = title, artist = artist, coverUrl = coverUrl, durationMs = durationMs
    )

    companion object {
        const val MAX_ROWS = 5_000
        /** Rows a page reads at most; older ones stay in the table until pruned. */
        const val PAGE = 1_000
    }
}
