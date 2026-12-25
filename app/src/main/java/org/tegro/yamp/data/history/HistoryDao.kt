package org.tegro.yamp.data.history

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface HistoryDao {
    @Insert
    suspend fun insert(row: HistoryEntity): Long

    /** Phase 2a: a provisional account's rows follow it to its real uid. */
    @Query("UPDATE history SET account = :to WHERE account = :from")
    suspend fun rebindAccount(from: String, to: String)

    /** A new row, and the oldest ones beyond [keep] go — one transaction, so a crash never leaves the cap broken. */
    @Transaction
    suspend fun insertAndPrune(row: HistoryEntity, keep: Int): Long {
        val id = insert(row)
        prune(keep)
        return id
    }

    @Query("UPDATE history SET playedMs = :playedMs WHERE id = :id")
    suspend fun updatePlayed(id: Long, playedMs: Long)

    /** The newest row overall: only it can take the same track again (nothing else has started since). */
    @Query("SELECT * FROM history ORDER BY startedAt DESC, id DESC LIMIT 1")
    suspend fun newest(): HistoryEntity?

    // What is read for the screen leaves out the rows of signed-out accounts (R2-8): [accounts] are the signed-in ones, and
    // a row with no account recorded is always read. Nothing is deleted: the rows come back with the account.

    @Query("SELECT * FROM history WHERE (account IS NULL OR account IN (:accounts)) ORDER BY startedAt DESC, id DESC LIMIT :limit")
    fun recent(accounts: List<String>, limit: Int): Flow<List<HistoryEntity>>

    @Query(
        "SELECT * FROM history WHERE queueId = :queueId AND (account IS NULL OR account IN (:accounts)) " +
            "ORDER BY startedAt DESC, id DESC LIMIT :limit"
    )
    fun recentOf(queueId: Long, accounts: List<String>, limit: Int): Flow<List<HistoryEntity>>

    @Query("SELECT COUNT(*) FROM history WHERE startedAt >= :sinceMs AND (account IS NULL OR account IN (:accounts))")
    fun countSince(sinceMs: Long, accounts: List<String>): Flow<Int>

    /** Every queue in the history, each with the name of its newest row, by the rows that are read. */
    @Query(
        "SELECT queueId, queueName FROM history WHERE id IN " +
            "(SELECT MAX(id) FROM history WHERE queueId IS NOT NULL AND (account IS NULL OR account IN (:accounts)) " +
            "GROUP BY queueId) ORDER BY id DESC"
    )
    fun queuesInHistory(accounts: List<String>): Flow<List<HistoryQueue>>

    @Query("SELECT COUNT(*) FROM history")
    suspend fun count(): Int

    @Query("DELETE FROM history")
    suspend fun clear()

    /** Keeps the newest [keep] rows. */
    @Query("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY startedAt DESC, id DESC LIMIT :keep)")
    suspend fun prune(keep: Int)
}
