package org.tegro.yamp.data.cache

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Dao
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Query
import androidx.room.Upsert

/**
 * The one index of what is kept on the device (cache DB v6, D-J; docs/playback-cache.md, docs/downloads.md): a copy is
 * a download or a Playback-cache entry, never both. Keyed by account + track, like the cache keys: a `CACHE` row is one
 * account's copy, a `DOWNLOAD` row is one file shared by its origins of any account (`account` is then `''`).
 *
 * The table is created whole by the v6 migration so that later steps add rows, not columns: 5a-1 writes the `CACHE`
 * rows, 5a-6 the download tables. [album], [cacheKey] and [lastPlayedAt] are not in `docs/downloads.md`; the Playback
 * cache needs them (the offline mix shows the album, a row points at its one complete key, eviction goes by the last
 * play).
 */
@Entity(
    tableName = "stored_tracks",
    primaryKeys = ["account", "trackId"],
    indices = [Index(value = ["kind", "state"])]
)
data class StoredTrackEntity(
    /** CACHE: the copy's account; DOWNLOAD: `''`. */
    val account: String,
    /** The bare id, as the file name is. */
    val trackId: String,
    /** `<provider>:track:<id>`. */
    val ref: String,
    /** `DOWNLOAD` or `CACHE`. */
    val kind: String,
    /** `INTERNAL`, `CARD` or `STREAM_CACHE`. */
    val location: String,
    /** `PENDING`, `DONE` or `FAILED` (a CACHE row is `DONE`). */
    val state: String,
    /** The size on disk once `DONE`. */
    @ColumnInfo(defaultValue = "0") val bytes: Long = 0L,
    /** DOWNLOAD: the account it is fetched through. */
    val fetchAccount: String? = null,
    val title: String,
    val artist: String,
    val album: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long? = null,
    /** CACHE: the complete `account|track|quality` key in the stream cache. */
    val cacheKey: String? = null,
    /** CACHE: the last start of the track, null while it was never played. */
    val lastPlayedAt: Long? = null,
    val updatedAt: Long
)

/** Why a track is a download: the likes or favourites of an account, or one item the user chose. */
@Entity(
    tableName = "download_origins",
    indices = [Index(value = ["account", "type", "itemRef"], unique = true, name = "index_download_origins_key")]
)
data class DownloadOriginEntity(
    @androidx.room.PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val account: String,
    /** `LIKES`, `FAVOURITES`, `FOLDER`, `ALBUM`, `ARTIST`, `PLAYLIST` or `SONG`. */
    val type: String,
    /** The item's `MediaRef`; `''` for LIKES and FAVOURITES (NULLs are never equal in a UNIQUE index). */
    val itemRef: String,
    /** ARTIST: the dialog's choice, repeated by each sync. */
    val expand: String? = null,
    /** A snapshot, updated by each refresh. */
    val title: String,
    val subtitle: String? = null,
    val coverUrl: String? = null,
    val createdAt: Long
)

/** The tracks an origin holds, in the item's order; `trackId` is the `DOWNLOAD` row's (account `''`). */
@Entity(
    tableName = "download_members",
    primaryKeys = ["originId", "trackId"],
    foreignKeys = [ForeignKey(entity = DownloadOriginEntity::class, parentColumns = ["id"], childColumns = ["originId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["trackId"])]
)
data class DownloadMemberEntity(
    val originId: Long,
    val trackId: String,
    val position: Int
)

/**
 * The `CACHE` rows of [StoredTrackEntity] (docs/playback-cache.md, "Data model"). Blocking calls: the Playback cache
 * writes them on its own IO dispatcher, never on the main thread (Room refuses it).
 */
@Dao
interface StoredTrackDao {
    @Query("SELECT * FROM stored_tracks WHERE kind = 'CACHE'")
    fun cacheRows(): List<StoredTrackEntity>

    @Query("SELECT trackId FROM stored_tracks WHERE kind = 'DOWNLOAD'")
    fun downloadedIds(): List<String>

    @Upsert
    fun upsert(row: StoredTrackEntity)

    @Upsert
    fun upsertAll(rows: List<StoredTrackEntity>)

    /** A row goes only while it still points at [cacheKey]: a newer key written meanwhile stays. */
    @Query("DELETE FROM stored_tracks WHERE kind = 'CACHE' AND account = :account AND trackId = :trackId AND cacheKey = :cacheKey")
    fun deleteIfKey(account: String, trackId: String, cacheKey: String)

    @Query("DELETE FROM stored_tracks WHERE kind = 'CACHE' AND account = :account AND trackId = :trackId")
    fun delete(account: String, trackId: String)

    @Query("DELETE FROM stored_tracks WHERE kind = 'CACHE' AND trackId = :trackId")
    fun deleteTrack(trackId: String)

    @Query("DELETE FROM stored_tracks WHERE kind = 'CACHE' AND account = :account")
    fun deleteAccount(account: String)

    @Query("DELETE FROM stored_tracks WHERE kind = 'CACHE'")
    fun deleteAllCache()

    @Query("UPDATE stored_tracks SET lastPlayedAt = :at WHERE kind = 'CACHE' AND account = :account AND trackId = :trackId")
    fun markPlayed(account: String, trackId: String, at: Long)

    @Query(
        "UPDATE stored_tracks SET ref = :ref, title = :title, artist = :artist, album = :album, coverUrl = :coverUrl, " +
            "durationMs = :durationMs WHERE kind = 'CACHE' AND account = :account AND trackId = :trackId"
    )
    fun setSnapshot(account: String, trackId: String, ref: String, title: String, artist: String, album: String?, coverUrl: String?, durationMs: Long?)
}
