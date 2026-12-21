package org.tegro.yamp.data.cache

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Dao
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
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
    indices = [Index(value = ["kind", "state"]), Index(value = ["coverHash"])]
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
    /**
     * CACHE: the complete `account|track|quality` key in the stream cache. DOWNLOAD: the stream key the file was fetched
     * from, written only for a file that may later move into the cache (Yandex MP3 / AAC, Jellyfin); null = not importable.
     */
    val cacheKey: String? = null,
    /** CACHE: the last start of the track, null while it was never played. */
    val lastPlayedAt: Long? = null,
    val updatedAt: Long,
    /**
     * DOWNLOAD: the SHA-256 of the track's local cover image (`download-covers/<hash>.img`, [org.tegro.yamp.data.download.CoverStore]),
     * null until [org.tegro.yamp.data.download.CoverSync] has stored it. Never set on a CACHE row (5c-2).
     */
    val coverHash: String? = null
)

/** Why a track is a download: the likes or favourites of an account, or one item the user chose. */
@Entity(
    tableName = "download_origins",
    indices = [Index(value = ["account", "type", "itemRef"], unique = true, name = "index_download_origins_key"), Index(value = ["coverHash"])]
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
    val createdAt: Long,
    /** The SHA-256 of the item's own local cover; reset to null when [coverUrl] changes, so the next cover run stores the new image (5c-2). */
    val coverHash: String? = null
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

    /** The tracks whose download is `DONE` (whether the file is present is for the caller: a card row while the card is out). */
    @Query("SELECT trackId FROM stored_tracks WHERE kind = 'DOWNLOAD' AND state = 'DONE'")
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

/** The words of the `kind`, `location`, `state` and origin `type` columns of the download rows (docs/downloads.md). */
object Downloads {
    const val KIND = "DOWNLOAD"
    const val INTERNAL = "INTERNAL"
    const val CARD = "CARD"
    const val PENDING = "PENDING"
    const val DONE = "DONE"
    const val FAILED = "FAILED"

    const val LIKES = "LIKES"
    const val FAVOURITES = "FAVOURITES"
    const val FOLDER = "FOLDER"
    const val ALBUM = "ALBUM"
    const val ARTIST = "ARTIST"
    const val PLAYLIST = "PLAYLIST"
    const val SONG = "SONG"

    /** An artist origin's `expand` for the "Popular" choice: it changes by itself and absorbs nothing. */
    const val EXPAND_POPULAR = "POPULAR"

    /** An artist origin's `expand`: every release in release order (`ALBUMS`), and with singles, compilations and appearances. */
    const val EXPAND_ALBUMS = "ALBUMS"
    const val EXPAND_EXTRAS = "ALBUMS_EXTRAS"

    /** The origins that absorb earlier single-song downloads once every one of their songs is down. */
    fun absorbs(type: String, expand: String?): Boolean =
        type == ALBUM || type == PLAYLIST || type == FOLDER || type == ARTIST && expand != EXPAND_POPULAR

    /** The likes origin of an account of this provider (`jellyfin:…` keeps favourites). */
    fun likesType(account: String): String = if (account.startsWith("jellyfin:")) FAVOURITES else LIKES
}

/** What a download row says about its track, as the item's expansion or the likes list gives it. */
data class DownloadTrack(
    val trackId: String,
    val ref: String,
    val title: String,
    val artist: String = "",
    val album: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long? = null
)

/** One reason for a file: [type] / [itemRef] of [account]; LIKES and FAVOURITES have no item. */
data class DownloadHold(
    val account: String,
    val type: String,
    val itemRef: String = "",
    val title: String = "",
    val expand: String? = null
)

/** What a write to an origin's members changed beyond itself. */
data class MembersChange(
    /** Tracks that lost their last member of any account: now held only by a like, or by nothing. */
    val released: List<String>,
    /** `SONG` origins of the same account that the item absorbed. */
    val absorbed: List<Long>
)

/** How many members of one origin are in each state (a member with no row counts as pending-less, not done). */
data class OriginCount(val originId: Long, val total: Int, val done: Int, val pending: Int, val failed: Int, val bytes: Long)

/** The local image [hash] of the cover at [url] for one download row: written only while the row still has that URL and no hash. */
data class TrackCoverWrite(val trackId: String, val url: String, val hash: String, val owner: String? = null)

/** The same for an origin ([DownloadOriginEntity.id]). */
data class OriginCoverWrite(val originId: Long, val url: String, val hash: String)

/** A cover key a download row or origin holds, and the local image ([coverHash]) it is stored as (5c-3: what the resolution index is built from). */
data class CoverRef(val coverUrl: String, val coverHash: String, val owner: String? = null, val ref: String? = null)

private const val STOP_CHUNK = 500

/** A file now at [location] with [bytes] on disk. */
data class MovedFile(val trackId: String, val location: String, val bytes: Long)

/** One account holding one file in an origin (a join row). */
data class MemberOwner(val trackId: String, val account: String)

/** One member of an item of [account], with the item's [type] (`LIKES` and `FAVOURITES` are the likes items). */
data class AccountMember(val account: String, val trackId: String, val type: String)

/**
 * The `DOWNLOAD` rows of [StoredTrackEntity] and the origins and members behind them (docs/downloads.md, "Data model"):
 * the rules, each in one transaction. Blocking calls, on IO. A row is a download while it has a member of any account or
 * a like holds its file (the like is not in these tables: the caller asks the saved lists before it lets a row go).
 * A row whose last member went stays, with [StoredTrackEntity.fetchAccount] set to the account that held it last, until
 * its file is handled (moved into the Playback cache or deleted): a crash in between leaves it to be found at startup.
 */
@Dao
interface DownloadDao {
    // --- rows ---

    @Query("SELECT * FROM stored_tracks WHERE kind = 'DOWNLOAD'")
    fun downloadRows(): List<StoredTrackEntity>

    @Query("SELECT * FROM stored_tracks WHERE kind = 'DOWNLOAD' AND state = 'DONE'")
    fun doneRows(): List<StoredTrackEntity>

    @Query("SELECT * FROM stored_tracks WHERE kind = 'DOWNLOAD' AND trackId = :trackId")
    fun row(trackId: String): StoredTrackEntity?

    @Query("SELECT * FROM stored_tracks WHERE kind = 'DOWNLOAD' AND trackId IN (:trackIds)")
    fun rowsIn(trackIds: List<String>): List<StoredTrackEntity>

    @Query("SELECT trackId FROM stored_tracks WHERE kind = 'DOWNLOAD'")
    fun rowIds(): List<String>

    @Upsert
    fun upsertRow(row: StoredTrackEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertRowIfAbsent(row: StoredTrackEntity): Long

    @Query("DELETE FROM stored_tracks WHERE kind = 'DOWNLOAD' AND trackId = :trackId")
    fun deleteRow(trackId: String)

    @Query("UPDATE stored_tracks SET fetchAccount = :account WHERE kind = 'DOWNLOAD' AND trackId = :trackId")
    fun setFetchAccount(trackId: String, account: String?)

    /** Rows no member holds: held by a like alone, or leftovers whose file is yet to be handled. */
    @Query(
        "SELECT * FROM stored_tracks WHERE kind = 'DOWNLOAD' AND trackId NOT IN (SELECT trackId FROM download_members)"
    )
    fun rowsWithoutMembers(): List<StoredTrackEntity>

    /** The queued rows in the order they will be fetched: when they were queued, then origin, then position. */
    @Query(
        "SELECT s.* FROM stored_tracks s LEFT JOIN download_members m ON m.trackId = s.trackId " +
            "WHERE s.kind = 'DOWNLOAD' AND s.state = 'PENDING' GROUP BY s.trackId " +
            "ORDER BY s.updatedAt, MIN(m.originId), MIN(m.position) LIMIT :limit"
    )
    fun pending(limit: Int): List<StoredTrackEntity>

    // --- origins and members ---

    @Query("SELECT * FROM download_origins")
    fun origins(): List<DownloadOriginEntity>

    @Query("SELECT * FROM download_origins WHERE account = :account")
    fun originsOf(account: String): List<DownloadOriginEntity>

    @Query("SELECT * FROM download_origins WHERE id = :id")
    fun originById(id: Long): DownloadOriginEntity?

    @Query("SELECT * FROM download_origins WHERE account = :account AND type = :type AND itemRef = :itemRef")
    fun origin(account: String, type: String, itemRef: String): DownloadOriginEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertOrigin(origin: DownloadOriginEntity): Long

    /** A new [coverUrl] resets the origin's [DownloadOriginEntity.coverHash] (the old image no longer is its cover); the same URL keeps it. */
    @Query(
        "UPDATE download_origins SET expand = :expand, title = :title, subtitle = :subtitle, " +
            "coverHash = CASE WHEN coverUrl IS :coverUrl THEN coverHash ELSE NULL END, coverUrl = :coverUrl WHERE id = :id"
    )
    fun updateOrigin(id: Long, expand: String?, title: String, subtitle: String?, coverUrl: String?)

    @Query("DELETE FROM download_origins WHERE id = :id")
    fun deleteOrigin(id: Long)

    @Query("SELECT trackId FROM download_members WHERE originId = :originId ORDER BY position")
    fun memberIds(originId: Long): List<String>

    @Query("SELECT COALESCE(MAX(position), -1) FROM download_members WHERE originId = :originId")
    fun lastPosition(originId: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putMembers(members: List<DownloadMemberEntity>)

    @Query("DELETE FROM download_members WHERE originId = :originId")
    fun clearMembers(originId: Long)

    @Query("DELETE FROM download_members WHERE originId = :originId AND trackId = :trackId")
    fun deleteMember(originId: Long, trackId: String)

    @Query("SELECT COUNT(*) FROM download_members WHERE trackId = :trackId")
    fun memberCount(trackId: String): Int

    /** [account]'s origins that hold [trackId]: what its menu and its Settings rows look at. */
    @Query("SELECT o.* FROM download_origins o JOIN download_members m ON m.originId = o.id WHERE o.account = :account AND m.trackId = :trackId ORDER BY o.id")
    fun holdersOf(account: String, trackId: String): List<DownloadOriginEntity>

    @Query("SELECT o.account FROM download_origins o JOIN download_members m ON m.originId = o.id WHERE m.trackId = :trackId GROUP BY o.account ORDER BY MIN(o.id)")
    fun accountsHolding(trackId: String): List<String>

    /** The accounts of every Jellyfin download's members: who a Jellyfin file is saved for. */
    @Query(
        "SELECT DISTINCT m.trackId AS trackId, o.account AS account FROM download_members m " +
            "JOIN download_origins o ON o.id = m.originId " +
            "JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' WHERE s.ref LIKE 'jellyfin%'"
    )
    fun jellyfinOwners(): List<MemberOwner>

    /** Every account's members with the type of the item that holds them: the sets of an account's downloads. */
    @Query(
        "SELECT DISTINCT o.account AS account, m.trackId AS trackId, o.type AS type FROM download_members m " +
            "JOIN download_origins o ON o.id = m.originId"
    )
    fun accountMembers(): List<AccountMember>

    /** Members of [originId] whose download is not `DONE` (no row counts as not done). */
    @Query(
        "SELECT COUNT(*) FROM download_members m LEFT JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' " +
            "WHERE m.originId = :originId AND (s.state IS NULL OR s.state != 'DONE')"
    )
    fun notDone(originId: Long): Int

    @Query("SELECT COUNT(*) FROM download_members WHERE originId = :originId")
    fun memberTotal(originId: Long): Int

    /** `DONE` members of [originId]: the "`DONE` of N" of its row. */
    @Query(
        "SELECT COUNT(*) FROM download_members m JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' " +
            "WHERE m.originId = :originId AND s.state = 'DONE'"
    )
    fun doneCount(originId: Long): Int

    /** Σ bytes of the members of [originId] (the row's own size, a shared track counted in every row). */
    @Query(
        "SELECT COALESCE(SUM(s.bytes), 0) FROM download_members m JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' " +
            "WHERE m.originId = :originId AND s.state = 'DONE'"
    )
    fun originBytes(originId: Long): Long

    /** Members of [originId] that no other origin has: what removing it may free (likes of other accounts are for the caller). */
    @Query(
        "SELECT m.trackId FROM download_members m WHERE m.originId = :originId " +
            "AND NOT EXISTS (SELECT 1 FROM download_members o WHERE o.trackId = m.trackId AND o.originId != :originId)"
    )
    fun exclusiveMembers(originId: Long): List<String>

    /** The `SONG` origins of [account] holding any track [originId] holds. */
    @Query(
        "SELECT DISTINCT o.id FROM download_origins o JOIN download_members m ON m.originId = o.id " +
            "WHERE o.account = :account AND o.type = 'SONG' AND m.trackId IN (SELECT trackId FROM download_members WHERE originId = :originId)"
    )
    fun songOriginsOver(account: String, originId: Long): List<Long>

    @Query("SELECT DISTINCT originId FROM download_members WHERE trackId = :trackId")
    fun originsHolding(trackId: String): List<Long>

    /** One origin's counts, by member state: what progress, the item's menu and its Cancel read. */
    @Query(
        "SELECT m.originId AS originId, COUNT(*) AS total, " +
            "SUM(CASE WHEN s.state = 'DONE' THEN 1 ELSE 0 END) AS done, " +
            "SUM(CASE WHEN s.state = 'PENDING' THEN 1 ELSE 0 END) AS pending, " +
            "SUM(CASE WHEN s.state = 'FAILED' THEN 1 ELSE 0 END) AS failed, " +
            "COALESCE(SUM(CASE WHEN s.state = 'DONE' THEN s.bytes ELSE 0 END), 0) AS bytes " +
            "FROM download_members m LEFT JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' GROUP BY m.originId"
    )
    fun originCounts(): List<OriginCount>

    /** The rows of [originId]'s members in the item's order (a member with no row is left out): the Settings details and the Downloaded page. */
    @Query(
        "SELECT s.* FROM download_members m JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' " +
            "WHERE m.originId = :originId ORDER BY m.position"
    )
    fun memberRows(originId: Long): List<StoredTrackEntity>

    /**
     * The single-song origins whose song the same account's likes (favourites) download also holds: their Settings row is
     * hidden, the heart is the way to drop the song (docs/downloads.md, "Holding and removing").
     */
    @Query(
        "SELECT DISTINCT o.id FROM download_origins o JOIN download_members m ON m.originId = o.id WHERE o.type = 'SONG' AND EXISTS (" +
            "SELECT 1 FROM download_origins l JOIN download_members lm ON lm.originId = l.id " +
            "WHERE l.account = o.account AND l.type IN ('LIKES', 'FAVOURITES') AND lm.trackId = m.trackId)"
    )
    fun songOriginsHeldByLikes(): List<Long>

    /** One failed row goes to the end of the queue: its «Retry». */
    @Query(
        "UPDATE stored_tracks SET state = 'PENDING', updatedAt = :now, fetchAccount = :account " +
            "WHERE kind = 'DOWNLOAD' AND state = 'FAILED' AND trackId = :trackId AND EXISTS (" +
            "SELECT 1 FROM download_members m JOIN download_origins o ON o.id = m.originId " +
            "WHERE m.originId = :originId AND m.trackId = :trackId AND o.account = :account)"
    )
    fun requeueOne(originId: Long, account: String, trackId: String, now: Long): Int

    /** Every failed row that some origin holds goes to the end of the queue (app start, pull-to-refresh). */
    @Query(
        "UPDATE stored_tracks SET state = 'PENDING', updatedAt = :now WHERE kind = 'DOWNLOAD' AND state = 'FAILED' " +
            "AND trackId IN (SELECT trackId FROM download_members)"
    )
    fun requeueFailed(now: Long): Int

    /** Of [trackIds] the queued rows are marked failed: what a stop leaves behind (read as failed songs with «Retry»). */
    @Query("UPDATE stored_tracks SET state = 'FAILED' WHERE kind = 'DOWNLOAD' AND state = 'PENDING' AND trackId IN (:trackIds)")
    fun failPending(trackIds: List<String>): Int

    /** The queued rows with the accounts of their members, oldest first: the worker's list. */
    @Query(
        "SELECT s.* FROM stored_tracks s WHERE s.kind = 'DOWNLOAD' AND s.state = 'PENDING' " +
            "AND EXISTS (SELECT 1 FROM download_members m WHERE m.trackId = s.trackId) " +
            "ORDER BY s.updatedAt, (SELECT MIN(m.originId) FROM download_members m WHERE m.trackId = s.trackId), " +
            "(SELECT MIN(m.position) FROM download_members m WHERE m.trackId = s.trackId)"
    )
    fun pendingHeld(): List<StoredTrackEntity>

    // --- covers (5c-2): what `CoverSync` reads and writes; DOWNLOAD rows and origins only, a CACHE row never has a hash ---

    /** Download rows that have a cover URL and no local image yet. */
    @Query("SELECT * FROM stored_tracks WHERE kind = 'DOWNLOAD' AND coverHash IS NULL AND coverUrl IS NOT NULL AND coverUrl != ''")
    fun tracksWithoutCover(): List<StoredTrackEntity>

    @Query(
        "SELECT m.trackId, o.account FROM download_members m JOIN download_origins o ON o.id = m.originId " +
            "JOIN stored_tracks s ON s.trackId = m.trackId AND s.kind = 'DOWNLOAD' " +
            "WHERE s.coverHash IS NULL AND s.coverUrl IS NOT NULL AND s.coverUrl != '' " +
            "GROUP BY m.trackId, o.account ORDER BY MIN(o.id)"
    )
    fun coverHolders(): List<MemberOwner>

    /** Origins that have a cover URL and no local image yet. */
    @Query("SELECT * FROM download_origins WHERE coverHash IS NULL AND coverUrl IS NOT NULL AND coverUrl != ''")
    fun originsWithoutCover(): List<DownloadOriginEntity>

    /** How many download rows and origins have no local image yet, whether or not they have a cover URL: what the journal's run line says. */
    @Query(
        "SELECT (SELECT COUNT(*) FROM stored_tracks WHERE kind = 'DOWNLOAD' AND coverHash IS NULL) + " +
            "(SELECT COUNT(*) FROM download_origins WHERE coverHash IS NULL)"
    )
    fun rowsWithoutCoverHash(): Int

    /** Every cover key that has a local image, of download rows and origins: what resolution maps to files (5c-3). */
    @Query(
        "SELECT coverUrl, coverHash, fetchAccount AS owner, ref FROM stored_tracks " +
            "WHERE kind = 'DOWNLOAD' AND coverHash IS NOT NULL AND coverUrl IS NOT NULL " +
            "UNION SELECT coverUrl, coverHash, account AS owner, itemRef AS ref FROM download_origins " +
            "WHERE coverHash IS NOT NULL AND coverUrl IS NOT NULL"
    )
    fun coverRefs(): List<CoverRef>

    /** Every hash a row or an origin holds, of any kind of row: what the release path compares between two reads of the rows (5c-4). */
    @Query("SELECT coverHash FROM stored_tracks WHERE coverHash IS NOT NULL UNION SELECT coverHash FROM download_origins WHERE coverHash IS NOT NULL")
    fun coverHashes(): List<String>

    /** Of [hashes], those some row or origin still references (docs/phase-5c-download-covers-and-badges.md §6): their file stays. */
    @Query("SELECT coverHash FROM stored_tracks WHERE coverHash IN (:hashes) UNION SELECT coverHash FROM download_origins WHERE coverHash IN (:hashes)")
    fun referencedCovers(hashes: List<String>): List<String>

    @Query("UPDATE stored_tracks SET coverHash = NULL WHERE coverHash IN (:hashes)")
    fun clearTrackCovers(hashes: List<String>): Int

    @Query("UPDATE download_origins SET coverHash = NULL WHERE coverHash IN (:hashes)")
    fun clearOriginCovers(hashes: List<String>): Int

    /** Rows and origins holding any of [hashes] go back to no local image (their file is gone), in one transaction: `CoverSync` stores them again. How many rows. */
    @Transaction
    fun clearCovers(hashes: List<String>): Int =
        hashes.chunked(STOP_CHUNK).sumOf { clearOriginCovers(it) + clearTrackCovers(it) }

    @Query("UPDATE stored_tracks SET coverHash = :hash WHERE kind = 'DOWNLOAD' AND trackId = :trackId AND coverHash IS NULL AND coverUrl = :url")
    fun setTrackCoverHash(trackId: String, url: String, hash: String): Int

    @Query("UPDATE download_origins SET coverHash = :hash WHERE id = :originId AND coverHash IS NULL AND coverUrl = :url")
    fun setOriginCoverHash(originId: Long, url: String, hash: String): Int

    /** One batch of hashes in one transaction; a row whose URL changed or that went meanwhile is left as it is. How many rows were written. */
    @Transaction
    fun writeCovers(tracks: List<TrackCoverWrite>, origins: List<OriginCoverWrite>): Int =
        origins.sumOf { setOriginCoverHash(it.originId, it.url, it.hash) } + tracks.sumOf {
            if (it.owner != null && holdersOf(it.owner, it.trackId).isEmpty()) 0
            else setTrackCoverHash(it.trackId, it.url, it.hash)
        }

    /**
     * A download row with no cover of its own takes the hash of the first origin (by id) that holds it and has one: the item's
     * image is its image. A row-to-row copy, nothing is fetched. How many rows took one.
     */
    @Query(
        "UPDATE stored_tracks SET coverHash = (SELECT o.coverHash FROM download_origins o JOIN download_members m ON m.originId = o.id " +
            "WHERE m.trackId = stored_tracks.trackId AND o.coverHash IS NOT NULL ORDER BY o.id LIMIT 1) " +
            "WHERE kind = 'DOWNLOAD' AND coverHash IS NULL AND (coverUrl IS NULL OR coverUrl = '') AND EXISTS (" +
            "SELECT 1 FROM download_origins o JOIN download_members m ON m.originId = o.id " +
            "WHERE m.trackId = stored_tracks.trackId AND o.coverHash IS NOT NULL)"
    )
    fun inheritOriginCovers(): Int

    // --- rules ---

    /**
     * Stop (user, 2026-12-09): the origin's queued rows that no other origin holds, except [current] (the file being fetched,
     * which finishes), are marked failed so the worker leaves them. Nothing is removed. How many were stopped.
     */
    @Transaction
    fun stop(originId: Long, current: String?): Int =
        exclusiveMembers(originId).filter { it != current }.chunked(STOP_CHUNK).sumOf { failPending(it) }

    /** The origin of [hold], made or updated (title, expansion). */
    @Transaction
    fun ensureOrigin(hold: DownloadHold, subtitle: String?, coverUrl: String?, now: Long): Long {
        val existing = origin(hold.account, hold.type, hold.itemRef)
        if (existing != null) {
            updateOrigin(existing.id, hold.expand ?: existing.expand, hold.title.ifEmpty { existing.title }, subtitle ?: existing.subtitle, coverUrl ?: existing.coverUrl)
            return existing.id
        }
        return insertOrigin(
            DownloadOriginEntity(
                account = hold.account, type = hold.type, itemRef = hold.itemRef, expand = hold.expand, title = hold.title,
                subtitle = subtitle, coverUrl = coverUrl, createdAt = now
            )
        )
    }

    /**
     * Replaces the members of [originId] with [tracks], de-duplicated by track id (the first occurrence keeps its place).
     * With [queue] a track with no row gets a `PENDING` one (fetched through the origin's account), a `FAILED` one goes
     * back to `PENDING` at the end of the queue, a queued one keeps its place; without it only tracks that have a row can
     * be members. Null when the origin no longer exists: a refresh never brings a removed item back. Absorbs when the item
     * is finished.
     */
    @Transaction
    fun setMembers(originId: Long, tracks: List<DownloadTrack>, now: Long, queue: Boolean): MembersChange? =
        setMembers(originId, tracks, now, queue, requeue = queue)

    /** As above; with [requeue] off a `FAILED` row stays failed (a stopped item is not queued again by a sync, only at app start or a pull). */
    @Transaction
    fun setMembers(originId: Long, tracks: List<DownloadTrack>, now: Long, queue: Boolean, requeue: Boolean): MembersChange? {
        val origin = originById(originId) ?: return null
        val unique = tracks.distinctBy { it.trackId }
        val kept = unique.filter { track -> touchRow(track, origin.account, now, queue, requeue) }
        val previous = memberIds(originId)
        clearMembers(originId)
        putMembers(kept.mapIndexed { at, track -> DownloadMemberEntity(originId, track.trackId, at) })
        val released = releasedAfter(previous - kept.map { it.trackId }.toSet(), origin.account)
        return MembersChange(released, absorb(originId))
    }

    /** Adds [tracks] to the members of [originId], after the ones it has; nothing is removed. Null when it no longer exists. */
    @Transaction
    fun addMembers(originId: Long, tracks: List<DownloadTrack>, now: Long, queue: Boolean): MembersChange? =
        addMembers(originId, tracks, now, queue, requeue = queue)

    @Transaction
    fun addMembers(originId: Long, tracks: List<DownloadTrack>, now: Long, queue: Boolean, requeue: Boolean): MembersChange? {
        val origin = originById(originId) ?: return null
        val have = memberIds(originId).toSet()
        val fresh = tracks.distinctBy { it.trackId }.filter { it.trackId !in have }.filter { touchRow(it, origin.account, now, queue, requeue) }
        // A member already there that failed or was stopped: queued again only when asked (app start, a pull, «Retry»)
        if (requeue) tracks.filter { it.trackId in have }.forEach { touchRow(it, origin.account, now, queue, requeue) }
        val first = lastPosition(originId) + 1
        putMembers(fresh.mapIndexed { at, track -> DownloadMemberEntity(originId, track.trackId, first + at) })
        return MembersChange(emptyList(), absorb(originId))
    }

    /** One origin goes, its members with it; the tracks nothing holds now. */
    @Transaction
    fun removeOrigin(originId: Long): List<String> {
        val origin = originById(originId) ?: return emptyList()
        val members = memberIds(originId)
        deleteOrigin(originId)
        return releasedAfter(members, origin.account)
    }

    /** [trackId] leaves one origin (an unlike). True when no member of any account holds it now. */
    @Transaction
    fun removeMember(originId: Long, trackId: String): Boolean {
        val origin = originById(originId) ?: return false
        deleteMember(originId, trackId)
        return releasedAfter(listOf(trackId), origin.account).isNotEmpty()
    }

    /** Every origin of [account] goes (sign-out); the tracks nothing holds now. */
    @Transaction
    fun removeAccount(account: String): List<String> =
        originsOf(account).flatMap { removeOrigin(it.id) }.distinct()

    /** Every origin of every account goes («Remove all»); every track is released. */
    @Transaction
    fun removeAllOrigins(): List<String> = origins().flatMap { removeOrigin(it.id) }.distinct()

    /**
     * Absorption (user, 2026-12-07): once every member of an album, playlist, folder or all-albums artist origin is `DONE`,
     * the same account's `SONG` origins over its tracks go. The `DOWNLOAD` rows are untouched. The ids of the origins removed.
     */
    @Transaction
    fun absorb(originId: Long): List<Long> {
        val origin = originById(originId) ?: return emptyList()
        if (!Downloads.absorbs(origin.type, origin.expand)) return emptyList()
        if (memberTotal(originId) == 0 || notDone(originId) > 0) return emptyList()
        return songOriginsOver(origin.account, originId).filter { it != originId }.onEach { deleteOrigin(it) }
    }

    /**
     * A file is complete: its row is [row] (`DONE`, with its location, bytes and key; an earlier row keeps its owner
     * account and a snapshot that tells more), [holds] are its reasons now (LIKES, FAVOURITES, one per account), and the
     * items it completes absorb.
     */
    @Transaction
    fun recordDone(row: StoredTrackEntity, holds: List<DownloadHold>, now: Long) {
        val existing = row(row.trackId)
        val merged = if (existing == null) row else {
            val keepSnapshot = existing.title.isNotEmpty() && existing.title != existing.trackId && (row.title.isEmpty() || row.title == row.trackId)
            val coverUrl = if (keepSnapshot) existing.coverUrl else row.coverUrl
            row.copy(
                fetchAccount = row.fetchAccount ?: existing.fetchAccount,
                ref = if (keepSnapshot || row.ref.isEmpty()) existing.ref else row.ref,
                title = if (keepSnapshot) existing.title else row.title,
                artist = if (keepSnapshot) existing.artist else row.artist,
                album = if (keepSnapshot) existing.album else row.album,
                coverUrl = coverUrl,
                durationMs = if (keepSnapshot) existing.durationMs else row.durationMs,
                // The local cover stays with the snapshot it was fetched from (5c-2)
                coverHash = if (coverUrl == existing.coverUrl) existing.coverHash else null
            )
        }
        upsertRow(merged.copy(account = "", kind = Downloads.KIND, state = Downloads.DONE, updatedAt = now))
        for (hold in holds) {
            val originId = ensureOrigin(hold, null, null, now)
            if (row.trackId !in memberIds(originId)) putMembers(listOf(DownloadMemberEntity(originId, row.trackId, lastPosition(originId) + 1)))
        }
        originsHolding(row.trackId).forEach { absorb(it) }
    }

    /**
     * The reasons [holds] of a file that is already there and `DONE` (nothing was fetched, so its bytes and key stay): they join
     * it, a snapshot that tells more replaces a poor one, the items it completes absorb. False when the track has no `DONE` row.
     */
    @Transaction
    fun holdDone(trackId: String, snapshot: DownloadTrack?, holds: List<DownloadHold>, now: Long): Boolean {
        val existing = row(trackId)?.takeIf { it.state == Downloads.DONE } ?: return false
        if (snapshot != null) refreshed(existing, snapshot).let { if (it != existing) upsertRow(it) }
        for (hold in holds) {
            val originId = ensureOrigin(hold, null, null, now)
            if (trackId !in memberIds(originId)) putMembers(listOf(DownloadMemberEntity(originId, trackId, lastPosition(originId) + 1)))
        }
        originsHolding(trackId).forEach { absorb(it) }
        return true
    }

    /** Files moved between the internal storage and the card: their rows follow. */
    @Transaction
    fun moved(items: List<MovedFile>) {
        for (item in items) setLocation(item.trackId, item.location, item.bytes)
    }

    @Query("UPDATE stored_tracks SET location = :location, bytes = :bytes WHERE kind = 'DOWNLOAD' AND trackId = :trackId")
    fun setLocation(trackId: String, location: String, bytes: Long)

    /** A queued or failed row finished at last; the items it completes absorb. */
    @Transaction
    fun setState(trackId: String, state: String, now: Long) {
        val row = row(trackId) ?: return
        upsertRow(row.copy(state = state, updatedAt = now))
        if (state == Downloads.DONE) originsHolding(trackId).forEach { absorb(it) }
    }

    /**
     * The backfill's write (docs/downloads.md, "Migration 5 → 6 is done; the backfill is not"): every row that is not there
     * yet, and every hold of it. Rows and members already there are left as they are, so a run killed half way, or run again,
     * adds only what is missing and never duplicates or overwrites.
     */
    @Transaction
    fun adopt(rows: List<StoredTrackEntity>, holds: Map<String, List<DownloadHold>>, now: Long): Int {
        var added = 0
        for (row in rows) {
            if (insertRowIfAbsent(row) > 0L) added++
            for (hold in holds[row.trackId].orEmpty()) {
                val originId = ensureOrigin(hold, null, null, now)
                if (row.trackId !in memberIds(originId)) putMembers(listOf(DownloadMemberEntity(originId, row.trackId, lastPosition(originId) + 1)))
            }
        }
        return added
    }
}

private fun newRow(track: DownloadTrack, state: String, fetchAccount: String?, now: Long) = StoredTrackEntity(
    account = "", trackId = track.trackId, ref = track.ref, kind = Downloads.KIND, location = Downloads.INTERNAL, state = state,
    fetchAccount = fetchAccount, title = track.title, artist = track.artist, album = track.album, coverUrl = track.coverUrl,
    durationMs = track.durationMs, updatedAt = now
)


/** A snapshot that tells more than the one a row has (a placeholder title is the id). */
private fun refreshed(row: StoredTrackEntity, track: DownloadTrack): StoredTrackEntity {
    val known = row.title.isNotEmpty() && row.title != row.trackId
    val offered = track.title.isNotEmpty() && track.title != track.trackId
    return if (known || !offered) row
    else (track.coverUrl ?: row.coverUrl).let { coverUrl ->
        row.copy(ref = track.ref.ifEmpty { row.ref }, title = track.title, artist = track.artist, album = track.album ?: row.album,
            coverUrl = coverUrl, durationMs = track.durationMs ?: row.durationMs,
            // The hash describes the URL it was fetched from: another URL starts again (a track's snapshot is first-wins once its title is known)
            coverHash = row.coverHash.takeIf { coverUrl == row.coverUrl })
    }
}


/** Makes the row [track] needs; false when it cannot be a member (no row and no [queue]). */
private fun DownloadDao.touchRow(track: DownloadTrack, account: String, now: Long, queue: Boolean, requeue: Boolean): Boolean {
    val row = row(track.trackId)
    when {
        row == null -> {
            if (!queue) return false
            upsertRow(newRow(track, Downloads.PENDING, account, now))
        }
        row.state == Downloads.FAILED && requeue -> upsertRow(refreshed(row, track).copy(state = Downloads.PENDING, fetchAccount = account, updatedAt = now))
        else -> refreshed(row, track).let { if (it != row) upsertRow(it) }
    }
    return true
}


/** Of [candidates], the tracks that now have no member of any account: their row is left to the caller, marked with [account]. */
private fun DownloadDao.releasedAfter(candidates: Collection<String>, account: String): List<String> =
    candidates.filter { memberCount(it) == 0 }.onEach { setFetchAccount(it, account) }


