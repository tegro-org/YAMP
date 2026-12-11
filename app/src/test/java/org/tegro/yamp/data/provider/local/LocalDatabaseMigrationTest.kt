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
import org.tegro.yamp.data.provider.local.db.FavouriteAlbumEntity
import org.tegro.yamp.data.provider.local.db.FavouriteArtistEntity
import org.tegro.yamp.data.provider.local.db.FavouriteEntity
import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.data.provider.local.db.PlaylistEntity
import org.tegro.yamp.data.provider.local.db.PlaylistEntryEntity
import java.io.File

/**
 * `local.db` migrations (F1, docs/phase-4d-local-files.md §2). A database built exactly from the exported
 * `schemas/…/N.json` and filled with user rows opens through [LocalDatabase.MIGRATIONS] and keeps them — v1 → v2 adds
 * the playlist tables (docs/playlist-editing.md), v2 → v3 the favourite albums and artists and the heart of a playlist
 * (docs/favourites.md §6). Every later version: export N+1, add `MIGRATION_N_N+1` to the list
 * in [LocalDatabase], and a test that builds vN with rows and opens it. (Robolectric does not see test assets, hence no
 * MigrationTestHelper — as CacheDatabaseMigrationTest.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalDatabaseMigrationTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun aV1DatabaseMigratesKeepingItsUserDataAndGainsEmptyPlaylistTables() {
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
            assertEquals(3, db.openHelper.readableDatabase.version)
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
    fun aV2DatabaseMigratesToV3KeepingEveryUserRowAndGainsFavouriteTablesAndAPlaylistHeartOff() {
        val file = File(context.filesDir, "local-migration-test.db").apply { delete() }
        createFromSchema(file, version = 2) { db ->
            db.execSQL("INSERT INTO sources (id, volumeId, rootRel, treeUri, includeHidden, addedAt) VALUES (1, 'primary', 'Music', NULL, 0, 5)")
            db.execSQL("INSERT INTO favourites (ref, addedAt) VALUES ('local:track:primary/Music/a.mp3', 7)")
            db.execSQL("INSERT INTO moves (oldRef, newRef, at) VALUES ('local:track:primary/a.mp3', 'local:track:primary/Music/a.mp3', 9)")
            db.execSQL("INSERT INTO playlists (id, title, createdAt, updatedAt) VALUES (1, 'Road', 10, 11)")
            db.execSQL("INSERT INTO playlists (id, title, createdAt, updatedAt) VALUES (2, 'Home', 12, 13)")
            db.execSQL("INSERT INTO playlist_entries (entryId, playlistId, position, trackRef) VALUES (1, 1, 0, 'local:track:primary/Music/a.mp3')")
            db.execSQL("INSERT INTO playlist_entries (entryId, playlistId, position, trackRef) VALUES (2, 1, 1, 'local:track:primary/Music/b.mp3')")
        }

        val db = open(file)
        try {
            assertEquals(3, db.openHelper.readableDatabase.version)
            assertEquals(listOf("local:track:primary/Music/a.mp3"), db.library().favourites().map { it.ref })
            assertEquals(listOf("Music"), db.sources().all().map { it.rootRel })
            assertEquals(listOf("local:track:primary/Music/a.mp3"), db.index().moves().map { it.newRef })
            // The playlists and their entries are as they were, and none is a favourite
            assertEquals(listOf("Road" to 11L, "Home" to 13L), db.playlists().playlists().map { it.title to it.updatedAt })
            assertEquals(listOf(false, false), db.playlists().playlists().map { it.favourite })
            assertEquals(listOf(null, null), db.playlists().playlists().map { it.favouritedAt })
            assertEquals(listOf("local:track:primary/Music/a.mp3", "local:track:primary/Music/b.mp3"), db.playlists().entries(1).map { it.trackRef })
            assertEquals(emptyList<Any>(), db.playlists().favouriteIds())
            assertEquals("the new tables start empty", emptyList<Any>(), db.favourites().albums())
            assertEquals(emptyList<Any>(), db.favourites().artists())

            // The new writes work on the migrated database, and the old data stays
            db.favourites().insert(FavouriteEntity("local:track:primary/Music/b.mp3", 20))
            db.favourites().insertAlbum(FavouriteAlbumEntity("tag\u0000primary\u0000copper sky\u0000hollow pines", "Copper Sky", "Hollow Pines", 21))
            db.favourites().insertArtist(FavouriteArtistEntity("hollow pines", "Hollow Pines", 22))
            db.playlists().setFavourite(2, true, 23)
            assertEquals(listOf("local:track:primary/Music/b.mp3", "local:track:primary/Music/a.mp3"), db.favourites().tracks().map { it.ref })
            assertEquals(listOf("Copper Sky"), db.favourites().albums().map { it.title })
            assertEquals(listOf("hollow pines"), db.favourites().artists().map { it.nameKey })
            assertEquals(listOf(2L), db.playlists().favouriteIds())
            assertEquals("the heart is not an edit", 13L, db.playlists().playlist(2)!!.updatedAt)
            db.favourites().delete(listOf("local:track:primary/Music/b.mp3"))
            assertEquals(listOf("local:track:primary/Music/a.mp3"), db.favourites().tracks().map { it.ref })
        } finally {
            db.close()
        }
    }

    @Test
    fun theMigratedDatabaseHasTheSameTablesAndIndicesAsAFreshV3() {
        val fresh = File(context.filesDir, "local-fresh-test.db").apply { delete() }
        createFromSchema(fresh, version = 3)
        // From v2 (the migration of this step) and from v1 (both migrations in a row)
        for (from in listOf(2, 1)) {
            val migrated = File(context.filesDir, "local-migration-test.db").apply { delete() }
            createFromSchema(migrated, version = from)
            open(migrated).close()
            assertEquals("from v$from", schemaOf(fresh), schemaOf(migrated))
        }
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
