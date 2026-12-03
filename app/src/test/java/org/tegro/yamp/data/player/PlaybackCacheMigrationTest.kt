package org.tegro.yamp.data.player

import android.app.Application
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.test.utils.FakeDataSet
import androidx.media3.test.utils.FakeDataSource
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.player.PlaybackCacheMigration.Move
import org.tegro.yamp.data.repository.SettingsRepositoryImpl
import org.tegro.yamp.data.repository.dataStore
import org.tegro.yamp.domain.provider.ResolvedStream
import java.io.File

/**
 * The one-time move to the Playback cache (docs/playback-cache.md, "Migration"): the stream cache goes from `cacheDir` to
 * `filesDir` by one rename with every entry in it, a crash at any point is repaired by the next start, and a second run
 * changes nothing.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaybackCacheMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val oldDir = File(context.cacheDir, "stream_cache")
    private val newDir = File(context.filesDir, "stream_cache")
    private val caches = mutableListOf<StreamCache>()

    private val uri = "https://cdn.example/a.flac?sign=abc"
    private val key = "acc|1|flac"
    private val data = ByteArray(200_000) { (it * 31 + 7).toByte() }

    @Before
    fun clean() {
        oldDir.deleteRecursively()
        newDir.deleteRecursively()
        File(context.cacheDir, "road_reserve").deleteRecursively()
    }

    @After
    fun tearDown() {
        caches.forEach { it.cache.release() }
        oldDir.deleteRecursively()
        newDir.deleteRecursively()
        File(context.cacheDir, "road_reserve").deleteRecursively()
    }

    /** What an older build left: one complete track in `cacheDir/stream_cache`, its cache closed. */
    private fun oldInstall() {
        val streamCache = StreamCache.createWithLimit(context, 10L * 1024 * 1024, oldDir)
        write(streamCache)
        streamCache.cache.release()
    }

    private fun write(streamCache: StreamCache) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val set = FakeDataSet().apply { setData(uri, data) }
        val cacher = NextTrackCacher(streamCache, scope, Dispatchers.IO, FakeDataSource.Factory().setFakeDataSet(set))
        val result = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { cacher.results.first() }
        cacher.prefetch("1", ResolvedStream(uri, cacheKey = key))
        withTimeout(10_000) { result.await() }
        scope.cancel()
    }

    private fun noNetwork() = DataSource.Factory {
        object : DataSource {
            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long = throw java.io.IOException("no network")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw java.io.IOException("not open")
            override fun getUri(): Uri? = null
            override fun close() = Unit
        }
    }

    private fun readFromDisk(streamCache: StreamCache): ByteArray {
        val source = streamCache.wrap(noNetwork()).createDataSource()
        return try {
            source.open(DataSpec.Builder().setUri(Uri.parse(uri)).setKey(key).build())
            DataSourceUtil.readToEnd(source)
        } finally {
            source.close()
        }
    }

    private fun openNew() = StreamCache.create(context).also { caches += it }

    @Test
    fun aFreshInstallHasNothingToMove() {
        assertEquals(Move.NOTHING, PlaybackCacheMigration.moveStreamCache(context))
        assertFalse(oldDir.exists())
        assertFalse(newDir.exists())
        PlaybackCacheMigration.removeOldStreamCache(context)
        assertFalse(oldDir.exists())
    }

    @Test
    fun theStreamCacheMovesToAppFilesWithEveryEntry() {
        oldInstall()

        assertEquals(Move.MOVED, PlaybackCacheMigration.moveStreamCache(context))

        assertFalse(oldDir.exists())
        assertTrue(newDir.isDirectory)
        // Nothing was open on either path while it moved; the entry, its key and its bytes are all there
        val moved = openNew()
        assertTrue(moved.isComplete(key))
        assertArrayEquals(data, readFromDisk(moved))
    }

    @Test
    fun aRunningTwiceChangesNothing() {
        oldInstall()
        assertEquals(Move.MOVED, PlaybackCacheMigration.moveStreamCache(context))
        PlaybackCacheMigration.removeOldStreamCache(context)

        assertEquals(Move.NOTHING, PlaybackCacheMigration.moveStreamCache(context))
        PlaybackCacheMigration.removeOldStreamCache(context)

        val moved = openNew()
        assertTrue(moved.isComplete(key))
        assertArrayEquals(data, readFromDisk(moved))
    }

    @Test
    fun theStoredSizeOfEveryOldBuildIsKeptAndTheEntriesStay() = runBlocking {
        val key = intPreferencesKey("stream_cache_mb")
        val repository = SettingsRepositoryImpl(context)
        for ((stored, shown) in listOf(250 to 1024, 500 to 1024, 1024 to 1024, 2048 to 5120)) {
            clean()
            oldInstall()
            context.dataStore.edit { it[key] = stored }

            assertEquals(Move.MOVED, PlaybackCacheMigration.moveStreamCache(context))
            PlaybackCacheMigration.removeOldStreamCache(context)

            assertEquals("the number is not rewritten ($stored)", stored, context.dataStore.data.first()[key])
            assertEquals("and reads as the new option ($stored)", shown, repository.streamCacheMb.first())
            val moved = StreamCache.create(context)
            assertTrue("the entry stays ($stored)", moved.isComplete("acc|1|flac"))
            moved.cache.release()
        }
        context.dataStore.edit { it.clear() }
        Unit
    }

    /** A downgrade in between left both: the cache the new build used wins, the old directory goes. */
    @Test
    fun withBothDirectoriesTheNewOneStaysAndTheOldOneGoes() {
        oldInstall()
        newDir.mkdirs()
        File(newDir, "keep.txt").writeText("x")

        assertEquals(Move.KEPT_NEW, PlaybackCacheMigration.moveStreamCache(context))
        assertTrue(oldDir.exists())
        assertTrue(File(newDir, "keep.txt").exists())

        PlaybackCacheMigration.removeOldStreamCache(context)
        assertFalse(oldDir.exists())
        assertTrue(File(newDir, "keep.txt").exists())
    }

    /** The rename fails (say, another volume): the old cache goes and the new one starts empty; the music is not affected. */
    @Test
    fun aMoveThatFailsDeletesTheOldCacheAndTheNewOneStartsEmpty() {
        oldInstall()

        assertEquals(Move.FAILED, PlaybackCacheMigration.move(oldDir, newDir) { _, _ -> false })
        assertTrue(oldDir.exists())
        assertFalse(newDir.exists())

        PlaybackCacheMigration.removeOldStreamCache(context)
        assertFalse(oldDir.exists())
        val fresh = openNew()
        assertFalse(fresh.isComplete(key))
        assertEquals(0L, fresh.cache.cacheSpace)
    }

    /** The process died while the old directory was being deleted: the next start finishes it. */
    @Test
    fun aCrashWhileDeletingTheOldCacheIsFinishedAtTheNextStart() {
        oldInstall()
        assertEquals(Move.FAILED, PlaybackCacheMigration.move(oldDir, newDir) { _, _ -> false })
        // Half deleted: some files gone, the directory still there; the new cache was created meanwhile
        oldDir.listFiles()!!.first().deleteRecursively()
        openNew().cache.release()

        assertEquals(Move.KEPT_NEW, PlaybackCacheMigration.moveStreamCache(context))
        PlaybackCacheMigration.removeOldStreamCache(context)

        assertFalse(oldDir.exists())
        assertTrue(newDir.isDirectory)
    }

    /** The process died right after the rename, before anything else: the next start sees a finished move. */
    @Test
    fun aCrashRightAfterTheRenameLeavesNothingToRepair() {
        oldInstall()
        assertEquals(Move.MOVED, PlaybackCacheMigration.moveStreamCache(context))

        assertEquals(Move.NOTHING, PlaybackCacheMigration.moveStreamCache(context))
        val moved = openNew()
        assertTrue(moved.isComplete(key))
    }

    @Test
    fun theCacheOpensWithNoLimitSoThatStartingDoesNotTrimIt() {
        assertEquals(Long.MAX_VALUE, openNew().maxBytes)
        assertEquals(newDir, PlaybackCacheMigration.streamCacheDir(context))
    }

    private fun store() = PreferenceDataStoreFactory.create(scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
        File(context.filesDir, "migration_test_${System.nanoTime()}.preferences_pb")
    }

    private fun reserveFiles() = File(context.cacheDir, "road_reserve").apply {
        mkdirs()
        File(this, "42.audio").writeBytes(ByteArray(10))
        File(this, "index.json").writeText("[]")
    }

    @Test
    fun theRoadReserveAndItsSizeGoOnceAndTheFlagIsSetLast() = runBlocking {
        val store = store()
        val reserve = reserveFiles()
        val size = intPreferencesKey("road_reserve_mb")
        val flag = booleanPreferencesKey("playback_cache_migrated")
        val stream = intPreferencesKey("stream_cache_mb")
        store.edit { it[size] = 300; it[stream] = 2048 }

        PlaybackCacheMigration.removeRoadReserve(context, store)

        assertFalse(reserve.exists())
        val prefs = store.data.first()
        assertNull(prefs[size])
        assertEquals(true, prefs[flag])
        assertEquals("the stream cache size is not rewritten", 2048, prefs[stream])

        // Once: a directory that appears later is not this migration's business
        reserveFiles()
        PlaybackCacheMigration.removeRoadReserve(context, store)
        assertTrue(File(context.cacheDir, "road_reserve").exists())
    }

    @Test
    fun aRoadReserveMigrationThatDiedHalfWayIsFinished() = runBlocking {
        val store = store()
        val size = intPreferencesKey("road_reserve_mb")
        val flag = booleanPreferencesKey("playback_cache_migrated")
        // Died after some files were deleted and before the flag: the size is still there, the flag is not
        val reserve = reserveFiles()
        File(reserve, "42.audio").delete()
        store.edit { it[size] = 1024 }

        PlaybackCacheMigration.removeRoadReserve(context, store)

        assertFalse(reserve.exists())
        val prefs = store.data.first()
        assertNull(prefs[size])
        assertEquals(true, prefs[flag])
    }

    @Test
    fun aFreshInstallJustGetsTheFlag() = runBlocking {
        val store = store()
        PlaybackCacheMigration.removeRoadReserve(context, store)
        assertEquals(true, store.data.first()[booleanPreferencesKey("playback_cache_migrated")])
    }
}
