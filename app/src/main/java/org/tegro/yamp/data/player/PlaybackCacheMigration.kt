package org.tegro.yamp.data.player

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.repository.dataStore
import java.io.File

/**
 * The one-time move to the Playback cache (docs/playback-cache.md, "Migration"). Every step is decided by what is on
 * disk or in the DataStore, never by a half-written marker, so a crash anywhere is repaired by the next start and a
 * second run does nothing.
 *
 * The stored size `stream_cache_mb` is not touched: it is mapped on read ([org.tegro.yamp.domain.repository.SettingsRepository.cacheSizeFromStored]).
 */
@UnstableApi
object PlaybackCacheMigration {
    private const val STREAM_CACHE = "stream_cache"
    private const val ROAD_RESERVE = "road_reserve"
    private val MIGRATED = booleanPreferencesKey("playback_cache_migrated")
    private val ROAD_RESERVE_MB = intPreferencesKey("road_reserve_mb")

    /** Where the stream cache lives: the app's files, which the system does not wipe under storage pressure. */
    fun streamCacheDir(context: Context): File = File(context.filesDir, STREAM_CACHE)

    private fun oldStreamCacheDir(context: Context): File = File(context.cacheDir, STREAM_CACHE)

    enum class Move {
        /** No old directory: a fresh install, or already moved. */
        NOTHING,
        /** The old directory was renamed with everything in it. */
        MOVED,
        /** Both exist (a downgrade between): the new one stays, the old one is for [removeOldStreamCache]. */
        KEPT_NEW,
        /** The rename failed: the old one is for [removeOldStreamCache] and the cache refills as the music plays. */
        FAILED
    }

    /**
     * Moves `cacheDir/stream_cache` to `filesDir/stream_cache`. It must run **before** the cache opens, so that no
     * `SimpleCache` ever has the directory open on both paths: it is one `rename` (same volume, no copy, atomic), and
     * the directory keeps its `.uid` file, which is what ties it to its rows in the cache's database, so every entry
     * (and every part written so far) stays. Nothing is deleted here: what is left behind goes on IO.
     */
    fun moveStreamCache(context: Context): Move = move(oldStreamCacheDir(context), streamCacheDir(context), File::renameTo)

    internal fun move(old: File, new: File, rename: (File, File) -> Boolean): Move = when {
        !old.exists() -> Move.NOTHING
        new.exists() -> Move.KEPT_NEW
        rename(old, new) -> Move.MOVED
        else -> Move.FAILED
    }

    /**
     * On IO, after the cache is open at the new path: what [moveStreamCache] left at the old one goes, with its rows in
     * the cache's database. The old directory is not open in this process, so nothing reads it.
     */
    fun removeOldStreamCache(context: Context) {
        val old = oldStreamCacheDir(context)
        if (!old.exists()) return
        runCatching { SimpleCache.delete(old, StandaloneDatabaseProvider(context)) }
        old.deleteRecursively()
    }

    /**
     * On IO: the Yandex road reserve is folded into the Playback cache, so its files and its size setting go once. Its
     * contents are not imported (no account in the key, another format); the cache refills as the music plays. The
     * flag is set last and only when the directory is gone, so a crash or a failed delete is retried at the next start.
     *
     * Run once at startup, from the cache's creation ([org.tegro.yamp.di.PlayerModule]), since step 3 of 5a-1 stopped the
     * reserve: nothing reads its files or its setting any more.
     */
    suspend fun removeRoadReserve(context: Context, store: DataStore<Preferences> = context.dataStore) {
        if (store.data.first()[MIGRATED] == true) return
        val reserve = File(context.cacheDir, ROAD_RESERVE)
        withContext(Dispatchers.IO) { reserve.deleteRecursively() }
        if (reserve.exists()) return
        store.edit { prefs ->
            prefs.remove(ROAD_RESERVE_MB)
            prefs[MIGRATED] = true
        }
    }
}
