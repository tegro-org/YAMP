package org.tegro.yamp.data.provider.local

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.data.provider.local.db.PlaylistEntity
import org.tegro.yamp.data.provider.local.db.PlaylistEntryEntity
import java.io.File

/**
 * `local.db` migrations (F1, docs/phase-4d-local-files.md §2). A database built exactly from the exported
 * `schemas/…/N.json` and filled with user rows opens through [LocalDatabase.MIGRATIONS] and keeps them — v1 → v2 adds
 * the playlist tables (docs/playlist-editing.md). Every later version: export N+1, add `MIGRATION_N_N+1` to the list
 * in [LocalDatabase], and a test that builds vN with rows and opens it. (Robolectric does not see test assets, hence no
 * MigrationTestHelper — as CacheDatabaseMigrationTest.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalDatabaseMigrationTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun aV1DatabaseMigratesToV2KeepingItsUserDataAndGainsEmptyPlaylistTables() {
        val file = File(context.filesDir, "local-migration-test.db").apply { delete() }
        createFromSchema(file, version = 1) { db ->
            db.execSQL("INSERT INTO volumes (volumeId, label, lastSeenAt) VALUES ('6917-1912', 'SD card', 3)")
            db.execSQL("INSERT INTO sources (id, volumeId, rootRel, treeUri, includeHidden, addedAt) VALUES (1, '6917-1912', 'Music', NULL, 0, 5)")
            db.execSQL("INSERT INTO sources (id, volumeId, rootRel, treeUri, includeHidden, addedAt) VALUES (2, 'primary', 'Music', NULL, 1, 6)")
            db.execSQL("INSERT INTO excludes (sourceId, relPath) VALUES (1, 'Music/Skip')")
            db.execSQL("INSERT INTO favourites (ref, addedAt) VALUES ('local:track:6917-1912/Music/a.mp3', 7)")
            db.execSQL("INSERT INTO favourites (ref, addedAt) VALUES ('local:track:primary/Music/b.mp3', 8)")
            db.execSQL("INSERT INTO moves (oldRef, newRef, at) VALUES ('local:track:6917-1912/a.mp3', 'local:track:6917-1912/b.mp3', 9)")
        }

        val db = open(file)
        try {
            // Opening validates the schema against the entities; the queries prove the user data survived
            assertEquals(listOf("Music", "Music"), db.sources().all().map { it.rootRel })
            assertEquals(listOf(false, true), db.sources().all().map { it.includeHidden })
            assertEquals(listOf("Music/Skip"), db.sources().excludes(1))
            assertEquals(listOf("local:track:primary/Music/b.mp3", "local:track:6917-1912/Music/a.mp3"), db.library().favourites().map { it.ref })
            assertEquals(listOf("local:track:6917-1912/b.mp3"), db.index().moves().map { it.newRef })
            assertEquals("SD card", db.sources().volume("6917-1912")?.label)
            assertEquals(2, db.openHelper.readableDatabase.version)
            assertEquals("the new tables start empty", emptyList<Any>(), db.playlists().playlists())
            assertEquals(emptyList<Any>(), db.playlists().allEntries())
            // The foreign key is on: a playlist's entries go with it, other playlists' stay
            val one = db.playlists().insertPlaylist(PlaylistEntity(title = "One", createdAt = 1, updatedAt = 1))
            val two = db.playlists().insertPlaylist(PlaylistEntity(title = "Two", createdAt = 2, updatedAt = 2))
            db.playlists().insertEntries(
                listOf(
                    PlaylistEntryEntity(playlistId = one, position = 0, trackRef = "local:track:primary/Music/b.mp3"),
                    PlaylistEntryEntity(playlistId = one, position = 1, trackRef = "local:track:primary/Music/b.mp3"),
                    PlaylistEntryEntity(playlistId = two, position = 0, trackRef = "local:track:primary/Music/b.mp3")
                )
            )
            db.playlists().delete(one)
            assertEquals(listOf(two), db.playlists().allEntries().map { it.playlistId })
            assertEquals("the user data is untouched by playlist writes", 2, db.library().favourites().size)
            assertThrows(SQLiteConstraintException::class.java) {
                db.playlists().insertEntries(listOf(PlaylistEntryEntity(playlistId = 999, position = 0, trackRef = "x")))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun theMigratedDatabaseHasTheSameTablesAndIndicesAsAFreshV2() {
        val migrated = File(context.filesDir, "local-migration-test.db").apply { delete() }
        createFromSchema(migrated, version = 1)
        open(migrated).close()
        val fresh = File(context.filesDir, "local-fresh-test.db").apply { delete() }
        createFromSchema(fresh, version = 2)
        assertEquals(schemaOf(fresh), schemaOf(migrated))
    }

    /** Table and index definitions (without Room's bookkeeping table), as SQLite stores them. */
    private fun schemaOf(file: File): Map<String, String?> {
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery("SELECT name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name NOT LIKE 'room_%' ORDER BY name", null).use { c ->
                return buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)?.replace(Regex("\\s+"), " ")) }
            }
        } finally {
            db.close()
        }
    }

    /** The database as the app opens it: with every migration, never a destructive fallback. */
    private fun open(file: File): LocalDatabase =
        LocalDatabase.withMigrations(Room.databaseBuilder(context, LocalDatabase::class.java, file.absolutePath))
            .allowMainThreadQueries()
            .build().also { it.openHelper.writableDatabase }

    private fun createFromSchema(file: File, version: Int, more: (SQLiteDatabase) -> Unit = {}) {
        val schema = JSONObject(File("schemas/org.tegro.yamp.data.provider.local.db.LocalDatabase/$version.json").readText())
            .getJSONObject("database")
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
            val indices = entity.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
        }
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
        more(db)
        db.version = version
        db.close()
    }
}
