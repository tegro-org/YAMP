package org.tegro.yamp.data.cache

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Every schema change ships a migration and a test (ARCHITECTURE F1). v1 → v2: the queues of Phase 1; v2 → v3:
 * the listening history (Phase 1b); v3 → v4: a radio's Keep flag (Phase 2); v4 → v5: accounts (Phase 2a); v5 → v6: the shared track index (Phase 5a-1); v6 → v7: the favourites mirror and the shared offline queue, with the Yandex queue imported (Phase 5b); v7 → v8: the local cover hash of downloads (Phase 5c-2). An old database is built from the exported `schemas/…/N.json` exactly as
 * Room created it; Room then opens it with the migrations and validates the result against the entities — a
 * wrong CREATE in a migration fails here, not on a user's device. (Robolectric does not see test assets,
 * hence no MigrationTestHelper.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CacheDatabaseMigrationTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun aV1DatabaseKeepsItsTracksAndGainsTheQueueAndHistoryTables() = runBlocking {
        val file = File(context.filesDir, "migration-test.db").apply { delete() }
        createFromSchema(file, version = 1)

        val db = open(file)
        try {
            // Opening runs the migrations and validates the schema; the queries prove the old data survived
            assertEquals(listOf("42"), db.dao().tracksById(listOf("42")).map { it.id })
            assertEquals(listOf("42"), db.dao().loadIds("u", "liked"))
            assertEquals(0, db.queueDao().count())
            assertEquals(0, db.historyDao().count())
            assertEquals(8, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }

    @Test
    fun aV2DatabaseKeepsItsQueuesAndGainsTheHistoryTable() = runBlocking {
        val file = File(context.filesDir, "migration-test-2.db").apply { delete() }
        createFromSchema(file, version = 2) { db ->
            db.execSQL(
                "INSERT INTO queues (id, name, kind, positionMs, shuffle, `repeat`, sortOrder, updatedAt) " +
                    "VALUES (1, 'With family', 'STATIC', 0, 0, 'ALL', 0, 0)"
            )
            db.execSQL(
                "INSERT INTO queue_entries (queueId, position, originalPosition, ref, trackId, title, artist, durationMs) " +
                    "VALUES (1, 0, 0, 'yandex:track:42', '42', 'Track', 'Band', 0)"
            )
        }

        val db = open(file)
        try {
            assertEquals(listOf("42"), db.dao().tracksById(listOf("42")).map { it.id })
            assertEquals(listOf("With family"), db.queueDao().queues().map { it.name })
            assertEquals(listOf("42"), db.queueDao().entries(1L).map { it.trackId })
            assertEquals(0, db.historyDao().count())
            // The orphan rule now reads the history table too
            db.dao().deleteOrphanTracks()
            assertEquals(listOf("42"), db.dao().tracksById(listOf("42")).map { it.id })
            assertEquals(8, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }

    @Test
    fun aV3DatabaseKeepsItsQueuesAndHistoryAndGainsTheKeepFlag() = runBlocking {
        val file = File(context.filesDir, "migration-test-3.db").apply { delete() }
        createFromSchema(file, version = 3) { db ->
            db.execSQL(
                "INSERT INTO queues (id, name, kind, seed, positionMs, shuffle, `repeat`, sortOrder, updatedAt) " +
                    "VALUES (1, 'My Wave', 'WAVE', 'track:42', 0, 0, 'ALL', -1, 0)"
            )
            db.execSQL(
                "INSERT INTO history (ref, trackId, title, artist, durationMs, startedAt, playedMs, queueId, queueName) " +
                    "VALUES ('yandex:track:42', '42', 'Track', 'Band', 0, 1, 1, 1, 'My Wave')"
            )
        }

        val db = open(file)
        try {
            val wave = db.queueDao().queues().single()
            assertEquals("My Wave", wave.name)
            assertEquals("track:42", wave.seed)
            assertEquals("an old queue has Keep off", false, wave.keepHistory)
            assertEquals(1, db.historyDao().count())
            assertEquals(8, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }

    @Test
    fun aV4DatabaseKeepsItsQueuesAndHistoryAndGainsTheAccountColumns() = runBlocking {
        val file = File(context.filesDir, "migration-test-4.db").apply { delete() }
        createFromSchema(file, version = 4) { db ->
            db.execSQL(
                "INSERT INTO queues (id, name, kind, account, positionMs, shuffle, `repeat`, sortOrder, updatedAt, keepHistory) " +
                    "VALUES (1, 'My Wave', 'WAVE', 'anna', 0, 0, 'ALL', -1, 0, 0)"
            )
            db.execSQL(
                "INSERT INTO history (ref, trackId, title, artist, durationMs, startedAt, playedMs, queueId, queueName) " +
                    "VALUES ('yandex:track:42', '42', 'Track', 'Band', 0, 1, 1, 1, 'My Wave')"
            )
        }

        val db = open(file)
        try {
            assertEquals("the value is re-keyed in code, not by Room", "anna", db.queueDao().queues().single().account)
            assertEquals(1, db.historyDao().count())
            val indices = db.openHelper.readableDatabase.query("PRAGMA index_list(`queues`)").use { c ->
                generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("name")) else null }.toList()
            }
            assertEquals(listOf("index_queues_account"), indices)
            assertEquals(8, db.openHelper.readableDatabase.version)
        } finally {
            db.close()
        }
    }

    @Test
    fun aV5DatabaseKeepsItsDataAndGainsTheTrackIndexTables() = runBlocking {
        val file = File(context.filesDir, "migration-test-5.db").apply { delete() }
        createFromSchema(file, version = 5) { db ->
            db.execSQL(
                "INSERT INTO queues (id, name, kind, account, positionMs, shuffle, `repeat`, sortOrder, updatedAt, keepHistory) " +
                    "VALUES (1, 'My Wave', 'WAVE', 'yandex:1', 0, 0, 'ALL', -1, 0, 0)"
            )
            db.execSQL(
                "INSERT INTO history (ref, trackId, title, artist, durationMs, startedAt, playedMs, queueId, queueName, account) " +
                    "VALUES ('yandex:track:42', '42', 'Track', 'Band', 0, 1, 1, 1, 'My Wave', 'yandex:1')"
            )
        }

        val db = open(file)
        try {
            assertEquals(listOf("42"), db.dao().tracksById(listOf("42")).map { it.id })
            assertEquals("yandex:1", db.queueDao().queues().single().account)
            assertEquals(1, db.historyDao().count())
            assertEquals(8, db.openHelper.readableDatabase.version)

            // The three tables exist, empty, with the keys and the cascade of docs/downloads.md
            val sql = db.openHelper.writableDatabase
            fun count(table: String) = sql.query("SELECT COUNT(*) FROM `$table`").use { it.moveToFirst(); it.getInt(0) }
            assertEquals(listOf(0, 0, 0), listOf("stored_tracks", "download_origins", "download_members").map(::count))

            sql.execSQL(
                "INSERT INTO stored_tracks (account, trackId, ref, kind, location, state, title, artist, updatedAt) " +
                    "VALUES ('yandex:1', '42', 'yandex:track:42', 'CACHE', 'STREAM_CACHE', 'DONE', 'Track', 'Band', 1)"
            )
            // A copy per account + track: another account may cache the same track, the same account may not twice
            sql.execSQL(
                "INSERT INTO stored_tracks (account, trackId, ref, kind, location, state, title, artist, updatedAt) " +
                    "VALUES ('jellyfin:a', '42', 'jellyfin:track:42', 'CACHE', 'STREAM_CACHE', 'DONE', 'Track', 'Band', 1)"
            )
            val duplicate = runCatching {
                sql.execSQL(
                    "INSERT INTO stored_tracks (account, trackId, ref, kind, location, state, title, artist, updatedAt) " +
                        "VALUES ('yandex:1', '42', 'yandex:track:42', 'CACHE', 'STREAM_CACHE', 'DONE', 'Track', 'Band', 2)"
                )
            }
            assertTrue("one row per account + track", duplicate.isFailure)
            assertEquals(2, count("stored_tracks"))
            sql.query("SELECT bytes FROM stored_tracks WHERE account = 'yandex:1'").use {
                it.moveToFirst()
                assertEquals("bytes defaults to 0", 0L, it.getLong(0))
            }

            sql.execSQL("INSERT INTO download_origins (id, account, type, itemRef, title, createdAt) VALUES (1, 'yandex:1', 'LIKES', '', 'Likes', 1)")
            sql.execSQL("INSERT INTO download_members (originId, trackId, position) VALUES (1, '42', 0)")
            val sameOrigin = runCatching {
                sql.execSQL("INSERT INTO download_origins (account, type, itemRef, title, createdAt) VALUES ('yandex:1', 'LIKES', '', 'Likes', 2)")
            }
            assertTrue("an origin is unique by account, type and item", sameOrigin.isFailure)
            sql.execSQL("DELETE FROM download_origins WHERE id = 1")
            assertEquals("members go with their origin", 0, count("download_members"))
        } finally {
            db.close()
        }
    }

    @Test
    fun aV6DatabaseGainsTheFavouritesTablesAndItsYandexQueueMovesIntoThem() = runBlocking {
        val file = File(context.filesDir, "migration-test-6.db").apply { delete() }
        createFromSchema(file, version = 6) { db ->
            fun pending(owner: String, position: Int, saved: String) =
                db.execSQL("INSERT INTO list_items (owner, list, position, trackId) VALUES ('$owner', 'pending_reactions', $position, '$saved')")
            // Account A: a like later taken back (the last word wins), a dislike, an id with a colon in it, two entries that mean nothing
            pending("yandex:301", 0, "LIKE:9")
            pending("yandex:301", 1, "DISLIKE:3")
            pending("yandex:301", 2, "UNLIKE:9")
            pending("yandex:301", 3, "LIKE:5:77")
            pending("yandex:301", 4, "nonsense")
            pending("yandex:301", 5, "LIKE:")
            pending("yandex:301", 6, "SKIP:8")
            // Account B has its own word about the same track
            pending("yandex:302", 0, "LIKE:9")
            // Lists that are not the queue stay
            db.execSQL("INSERT INTO list_items (owner, list, position, trackId) VALUES ('yandex:301', 'liked', 0, '42')")
        }

        val db = open(file)
        try {
            assertEquals(8, db.openHelper.readableDatabase.version)
            val a = db.favourites().pending("yandex:301")
            assertEquals(
                listOf("DISLIKE yandex:track:3", "UNLIKE yandex:track:9", "LIKE yandex:track:5:77"),
                a.map { "${it.wanted} ${it.itemRef}" }
            )
            assertEquals(setOf("TRACK"), a.map { it.kind }.toSet())
            assertEquals("the order of the old queue is kept", listOf(1L, 2L, 3L), a.map { it.queuedAt })
            assertEquals(listOf("LIKE yandex:track:9"), db.favourites().pending("yandex:302").map { "${it.wanted} ${it.itemRef}" })

            // The old rows are gone, the other lists are not, and the queue is not where the cache looks for track lists any more
            assertEquals(emptyList<String>(), db.dao().loadIds("yandex:301", "pending_reactions"))
            assertEquals(emptyList<String>(), db.dao().loadIds("yandex:302", "pending_reactions"))
            assertEquals(listOf("42"), db.dao().loadIds("yandex:301", "liked"))

            // Idempotent: a second run finds nothing to move and changes nothing
            CacheDatabase.importPendingReactions(db.openHelper.writableDatabase)
            assertEquals(a, db.favourites().pending("yandex:301"))
            assertEquals(1, db.favourites().pending("yandex:302").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun aV6DatabaseWithNothingQueuedGainsTwoEmptyTablesAndKeepsItsData() = runBlocking {
        val file = File(context.filesDir, "migration-test-6-empty.db").apply { delete() }
        createFromSchema(file, version = 6)

        val db = open(file)
        try {
            assertEquals(8, db.openHelper.readableDatabase.version)
            assertEquals(listOf("42"), db.dao().loadIds("u", "liked"))
            val sql = db.openHelper.writableDatabase
            fun count(table: String) = sql.query("SELECT COUNT(*) FROM `$table`").use { it.moveToFirst(); it.getInt(0) }
            assertEquals(listOf(0, 0), listOf("favourite_items", "pending_favourites").map(::count))

            // One row per account + kind + item; another account or kind may have the same item
            sql.execSQL("INSERT INTO pending_favourites (account, kind, itemRef, wanted, queuedAt) VALUES ('jellyfin:s/u', 'ALBUM', 'jellyfin@s:album:1', 'LIKE', 1)")
            sql.execSQL("INSERT INTO pending_favourites (account, kind, itemRef, wanted, queuedAt) VALUES ('jellyfin:s/v', 'ALBUM', 'jellyfin@s:album:1', 'LIKE', 2)")
            val twice = runCatching {
                sql.execSQL("INSERT INTO pending_favourites (account, kind, itemRef, wanted, queuedAt) VALUES ('jellyfin:s/u', 'ALBUM', 'jellyfin@s:album:1', 'UNLIKE', 3)")
            }
            assertTrue("the queue holds one change per item", twice.isFailure)
            sql.execSQL("INSERT INTO favourite_items (account, kind, itemRef, addedAt) VALUES ('jellyfin:s/u', 'ALBUM', 'jellyfin@s:album:1', 1)")
            val mirrored = runCatching {
                sql.execSQL("INSERT INTO favourite_items (account, kind, itemRef, addedAt) VALUES ('jellyfin:s/u', 'ALBUM', 'jellyfin@s:album:1', 2)")
            }
            assertTrue("the mirror holds an item once", mirrored.isFailure)
        } finally {
            db.close()
        }
    }

    @Test
    fun aV7DatabaseKeepsItsDownloadsAndGainsTheNullableCoverHashes() = runBlocking {
        val file = File(context.filesDir, "migration-test-7.db").apply { delete() }
        createFromSchema(file, version = 7) { db ->
            db.execSQL(
                "INSERT INTO stored_tracks (account, trackId, ref, kind, location, state, bytes, title, artist, coverUrl, updatedAt) " +
                    "VALUES ('', '42', 'yandex:track:42', 'DOWNLOAD', 'INTERNAL', 'DONE', 4096, 'Track', 'Band', 'https://img/1', 7)"
            )
            db.execSQL(
                "INSERT INTO stored_tracks (account, trackId, ref, kind, location, state, title, artist, updatedAt) " +
                    "VALUES ('yandex:1', '43', 'yandex:track:43', 'CACHE', 'STREAM_CACHE', 'DONE', 'Cached', 'Band', 8)"
            )
            db.execSQL("INSERT INTO download_origins (id, account, type, itemRef, title, coverUrl, createdAt) VALUES (1, 'yandex:1', 'ALBUM', 'yandex:album:5', 'Album', 'https://img/2', 1)")
            db.execSQL("INSERT INTO download_members (originId, trackId, position) VALUES (1, '42', 0)")
            db.execSQL("INSERT INTO pending_favourites (account, kind, itemRef, wanted, queuedAt) VALUES ('yandex:1', 'ALBUM', 'yandex:album:5', 'LIKE', 3)")
        }

        val db = open(file)
        try {
            assertEquals(8, db.openHelper.readableDatabase.version)
            // Nothing was lost and every existing row has no hash yet
            val row = db.downloads().row("42")!!
            assertEquals(listOf("Track", 4096L, "https://img/1", null), listOf(row.title, row.bytes, row.coverUrl, row.coverHash))
            assertEquals(listOf("42"), db.downloads().memberIds(1L))
            val origin = db.downloads().originById(1L)!!
            assertEquals(listOf("Album", "https://img/2", null), listOf(origin.title, origin.coverUrl, origin.coverHash))
            assertEquals(listOf("Cached"), db.storedTracks().cacheRows().map { it.title })
            assertEquals(null, db.storedTracks().cacheRows().single().coverHash)
            assertEquals("5b's tables are untouched", listOf("yandex:album:5"), db.favourites().pending("yandex:1").map { it.itemRef })

            // The columns take a hash and the indexes are there
            val hash = "c".repeat(64)
            assertEquals(2, db.downloads().writeCovers(listOf(TrackCoverWrite("42", "https://img/1", hash)), listOf(OriginCoverWrite(1L, "https://img/2", hash))))
            assertEquals(hash, db.downloads().row("42")!!.coverHash)
            assertEquals(hash, db.downloads().originById(1L)!!.coverHash)
            fun indices(table: String) = db.openHelper.readableDatabase.query("PRAGMA index_list(`$table`)").use { c ->
                generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("name")) else null }.toSet()
            }
            assertTrue("index_stored_tracks_coverHash" in indices("stored_tracks"))
            assertTrue("index_download_origins_coverHash" in indices("download_origins"))
        } finally {
            db.close()
        }
    }

    @Test
    fun aV6DatabaseGoesToV8WithTheFavouritesImportAndTheCoverColumnsTogether() = runBlocking {
        val file = File(context.filesDir, "migration-test-6-to-8.db").apply { delete() }
        createFromSchema(file, version = 6) { db ->
            db.execSQL("INSERT INTO list_items (owner, list, position, trackId) VALUES ('yandex:301', 'pending_reactions', 0, 'LIKE:9')")
            db.execSQL(
                "INSERT INTO stored_tracks (account, trackId, ref, kind, location, state, title, artist, coverUrl, updatedAt) " +
                    "VALUES ('', '42', 'yandex:track:42', 'DOWNLOAD', 'INTERNAL', 'DONE', 'Track', 'Band', 'https://img/1', 7)"
            )
            db.execSQL("INSERT INTO download_origins (id, account, type, itemRef, title, createdAt) VALUES (1, 'yandex:301', 'LIKES', '', 'Likes', 1)")
        }

        val db = open(file)
        try {
            assertEquals(8, db.openHelper.readableDatabase.version)
            assertEquals(listOf("LIKE yandex:track:9"), db.favourites().pending("yandex:301").map { "${it.wanted} ${it.itemRef}" })
            val row = db.downloads().row("42")!!
            assertEquals(listOf("Track", "https://img/1", null), listOf(row.title, row.coverUrl, row.coverHash))
            assertEquals(null, db.downloads().originById(1L)!!.coverHash)
            assertEquals(listOf("42"), db.downloads().tracksWithoutCover().map { it.trackId })
        } finally {
            db.close()
        }
    }

    private fun open(file: File): CacheDatabase = Room.databaseBuilder(context, CacheDatabase::class.java, file.absolutePath)
        .addMigrations(CacheDatabase.MIGRATION_1_2, CacheDatabase.MIGRATION_2_3, CacheDatabase.MIGRATION_3_4, CacheDatabase.MIGRATION_4_5, CacheDatabase.MIGRATION_5_6, CacheDatabase.MIGRATION_6_7, CacheDatabase.MIGRATION_7_8)
        .allowMainThreadQueries()
        .build()

    /** The tables of schema [version], from the SQL Room exported for it, with one liked track in them. */
    private fun createFromSchema(file: File, version: Int, more: (SQLiteDatabase) -> Unit = {}) {
        val schema = JSONObject(File("schemas/org.tegro.yamp.data.cache.CacheDatabase/$version.json").readText()).getJSONObject("database")
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            val indices = entity.optJSONArray("indices")
            if (indices != null) for (j in 0 until indices.length()) {
                val index = indices.getJSONObject(j)
                db.execSQL(index.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
        }
        // room_master_table with the version's identity hash, as Room wrote it
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
        db.execSQL("INSERT INTO tracks (id, json) VALUES ('42', '{\"id\":42}')")
        db.execSQL("INSERT INTO list_items (owner, list, position, trackId) VALUES ('u', 'liked', 0, '42')")
        more(db)
        db.version = version
        db.close()
    }
}
