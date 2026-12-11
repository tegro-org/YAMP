package org.tegro.yamp.data.cache

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

/**
 * The mirror of an account's favourites (docs/favourites.md §2): one row per favourite item of a kind. [account] is the account
 * key (`yandex:<uid>`, `jellyfin:<serverId>/<userId>`), [kind] a `FavKind` name, [itemRef] a `MediaRef` value. [addedAt] orders
 * "newest first": rows of one read from the service count down from the time of the read, so the service's order is kept.
 */
@Entity(tableName = "favourite_items", primaryKeys = ["account", "kind", "itemRef"])
data class FavouriteItemEntity(
    val account: String,
    val kind: String,
    val itemRef: String,
    val addedAt: Long
)

/**
 * A favourite change that has not reached the service (docs/favourites.md §3): the one offline queue of every provider. One row per
 * item, so the last change wins; [wanted] is `LIKE`, `UNLIKE` or `DISLIKE` (a Yandex track only). [queuedAt] is strictly increasing
 * over the table: it is the order the changes were made in, oldest first.
 */
@Entity(tableName = "pending_favourites", primaryKeys = ["account", "kind", "itemRef"])
data class PendingFavouriteEntity(
    val account: String,
    val kind: String,
    val itemRef: String,
    val wanted: String,
    val queuedAt: Long
)

@Dao
interface FavouriteDao {
    // The queue

    @Query("SELECT * FROM pending_favourites WHERE account = :account ORDER BY queuedAt")
    suspend fun pending(account: String): List<PendingFavouriteEntity>

    @Query("SELECT DISTINCT account FROM pending_favourites")
    suspend fun pendingAccounts(): List<String>

    @Query("SELECT MAX(queuedAt) FROM pending_favourites")
    suspend fun lastQueuedAt(): Long?

    @Upsert
    suspend fun putPending(pending: PendingFavouriteEntity)

    /** The item's word is replaced and goes to the end: only the last change about an item is kept. */
    @Transaction
    suspend fun queue(account: String, kind: String, itemRef: String, wanted: String, now: Long) {
        val last = lastQueuedAt()
        val at = if (last == null) now else maxOf(now, last + 1)
        putPending(PendingFavouriteEntity(account, kind, itemRef, wanted, at))
    }

    /** Removes the row only when it is still the one that was read ([queuedAt]): a newer change to the item stays. */
    @Query("DELETE FROM pending_favourites WHERE account = :account AND kind = :kind AND itemRef = :itemRef AND queuedAt = :queuedAt")
    suspend fun deletePendingIf(account: String, kind: String, itemRef: String, queuedAt: Long)

    @Query("DELETE FROM pending_favourites WHERE account = :account AND kind = :kind AND itemRef = :itemRef")
    suspend fun deletePending(account: String, kind: String, itemRef: String)

    // The mirror

    @Query("SELECT * FROM favourite_items WHERE account = :account AND kind = :kind ORDER BY addedAt DESC, itemRef")
    suspend fun items(account: String, kind: String): List<FavouriteItemEntity>

    @Upsert
    suspend fun putItem(item: FavouriteItemEntity)

    @Query("DELETE FROM favourite_items WHERE account = :account AND kind = :kind AND itemRef = :itemRef")
    suspend fun deleteItem(account: String, kind: String, itemRef: String)

    @Query("DELETE FROM favourite_items WHERE account = :account AND kind = :kind")
    suspend fun deleteItems(account: String, kind: String)

    @Upsert
    suspend fun putItems(items: List<FavouriteItemEntity>)

    /** The mark that the mirror of a kind was read from the service once (an empty mirror alone does not say it), in `cache_values`. */
    @Query("SELECT value FROM cache_values WHERE owner = :account AND `key` = :key")
    suspend fun marker(account: String, key: String): String?

    @Upsert
    suspend fun putMarker(marker: ValueEntity)

    @Query("DELETE FROM pending_favourites WHERE account = :account")
    suspend fun deleteAllPending(account: String)

    @Query("DELETE FROM favourite_items WHERE account = :account")
    suspend fun deleteAllItems(account: String)

    @Query("DELETE FROM cache_values WHERE owner = :account AND `key` LIKE 'favourites_loaded:%'")
    suspend fun deleteMarkers(account: String)

    /** Everything kept for [account]: its queue, its mirror and the marks that the mirror was read (sign-out). */
    @Transaction
    suspend fun forget(account: String) {
        deleteAllPending(account)
        deleteAllItems(account)
        deleteMarkers(account)
    }

    /** Replaces the mirror of [kind] in one transaction: a crash never leaves it half written. */
    @Transaction
    suspend fun replaceItems(account: String, kind: String, items: List<FavouriteItemEntity>) {
        deleteItems(account, kind)
        putItems(items)
    }
}
