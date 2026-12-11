package org.tegro.yamp.data.provider.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The local provider's own database `local.db` (docs/phase-4d-local-files.md §2, D94), in app-internal storage, never
 * on a volume. Two kinds of tables:
 * - **index** (rebuildable, a full rescan may rewrite it): [VolumeEntity], [DirEntity], [FileEntity], [TrackEntity];
 * - **user data** (never wiped by a rescan): [SourceEntity], [ExcludeEntity], [FavouriteEntity], [MoveEntity],
 *   [PlaylistEntity], [PlaylistEntryEntity] (v2), [FavouriteAlbumEntity], [FavouriteArtistEntity] and the
 *   favourite flag of a playlist (v3).
 *
 * F1 rules: the schema is exported (`app/schemas/…LocalDatabase/`), every change ships a migration (added in [build])
 * and a test (LocalDatabaseMigrationTest), never a destructive fallback.
 */
@Database(
    entities = [
        VolumeEntity::class, SourceEntity::class, ExcludeEntity::class, DirEntity::class, FileEntity::class,
        TrackEntity::class, FavouriteEntity::class, MoveEntity::class, PlaylistEntity::class, PlaylistEntryEntity::class,
        FavouriteAlbumEntity::class, FavouriteArtistEntity::class
    ],
    version = 3,
    exportSchema = true
)
abstract class LocalDatabase : RoomDatabase() {
    abstract fun sources(): LocalSourceDao
    abstract fun index(): LocalIndexDao
    abstract fun library(): LocalLibraryDao
    abstract fun playlists(): LocalPlaylistDao
    abstract fun favourites(): LocalFavouriteDao

    companion object {
        const val FILE_NAME = "local.db"

        /**
         * v1 -> v2 (playlists on the device): two new tables, nothing existing is touched. The statements are the ones
         * Room exports in `schemas/…/2.json`, so the opened database validates against the entities.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `playlists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playlist_entries` (`entryId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlistId` INTEGER NOT NULL, " +
                        "`position` INTEGER NOT NULL, `trackRef` TEXT NOT NULL, FOREIGN KEY(`playlistId`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_entries_playlistId_position` ON `playlist_entries` (`playlistId`, `position`)")
            }
        }

        /**
         * v2 -> v3 (favourites on the device, docs/favourites.md §6): two new tables and the heart of a playlist as two columns
         * of its row; every existing row (favourite tracks, playlists, sources, moves) is kept as it is. The statements are the
         * ones Room exports in `schemas/…/3.json`.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `favourite_albums` (`albumKey` TEXT NOT NULL, `title` TEXT NOT NULL, `albumArtist` TEXT NOT NULL, " +
                        "`addedAt` INTEGER NOT NULL, PRIMARY KEY(`albumKey`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `favourite_artists` (`nameKey` TEXT NOT NULL, `displayName` TEXT NOT NULL, `addedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`nameKey`))"
                )
                db.execSQL("ALTER TABLE `playlists` ADD COLUMN `favourite` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `playlists` ADD COLUMN `favouritedAt` INTEGER")
            }
        }

        /** Every migration, in order; the app and the migration test open the database with these (never a destructive fallback). */
        val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3)

        fun build(context: Context): LocalDatabase = withMigrations(Room.databaseBuilder(context, LocalDatabase::class.java, FILE_NAME)).build()

        /** [builder] with every migration of [MIGRATIONS] registered. */
        fun withMigrations(builder: RoomDatabase.Builder<LocalDatabase>): RoomDatabase.Builder<LocalDatabase> = builder.apply { MIGRATIONS.forEach { addMigrations(it) } }
    }
}
