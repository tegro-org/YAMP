package org.tegro.yamp.data.player

import android.app.Application
import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import java.io.File

/**
 * A file that was a download goes into the Playback cache (docs/downloads.md, GC): as the bytes the network sent, under the
 * account that held it last, with what the track is, and it plays from the cache with no decryption and no link.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StreamCacheImportTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val dir = File(context.cacheDir, "stream_cache_import_${System.nanoTime()}")
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val caches = mutableListOf<StreamCache>()
    private val music = ByteArray(120_000) { (it * 17 + 3).toByte() }
    private val file = File(context.cacheDir, "imported_${System.nanoTime()}.mp3").apply { writeBytes(music) }

    @After
    fun tearDown() {
        caches.forEach { it.cache.release() }
        db.close()
        dir.deleteRecursively()
        file.delete()
    }

    private fun cache(maxBytes: Long = 10L * 1024 * 1024) =
        StreamCache.createWithLimit(context, maxBytes, dir, tracks = db.storedTracks()).also {
            caches += it
            runBlocking { it.start() }
        }

    private val snapshot = TrackSnapshot("yandex:track:7", "Seven", "Band", "Album", "cover/%%", 200_000L)

    @Test
    fun aFileImportedIsWholeInTheCacheUnderTheAccountAndPlaysWithNoLink() {
        val sc = cache()

        assertTrue(sc.importExisting("yandex:301", "7", "mp3-320", file, snapshot))
        sc.awaitIdle()

        val key = StreamCache.key("yandex:301", "7", "mp3-320")
        assertTrue(sc.isComplete(key))
        val entry = sc.bestComplete("yandex:301", "7", null, soundCompatible = false)!!
        assertEquals(key, entry.key)
        assertEquals(music.size.toLong(), entry.bytes)
        assertEquals("Seven", entry.snapshot?.title)
        assertNull("another account has nothing", sc.bestComplete("yandex:302", "7", null, soundCompatible = false))
        assertArrayEquals(music, sc.openComplete(key)!!.use { it.readBytes() })
        // The stream kept beside the entry: no decryption, the quality of the key, so an offline start needs no network
        val stored = sc.storedStream(key)!!
        assertNull(stored.decryption)
        assertEquals(320, stored.quality?.bitrateKbps)
        assertEquals("mp3", stored.quality?.codec)
        assertEquals("a row for the offline mix", "Seven", db.storedTracks().cacheRows().single().title)
        assertTrue("the source file is a copy: the caller deletes it", file.exists())
    }

    @Test
    fun aJellyfinKeyWithNoBitrateImportsToo() {
        val sc = cache()

        assertTrue(sc.importExisting("jellyfin:srv1/u1", "item", "direct", file, null))
        sc.awaitIdle()

        assertNotNull(sc.bestComplete("jellyfin:srv1/u1", "item", null, soundCompatible = false))
        assertNull(sc.storedStream(StreamCache.key("jellyfin:srv1/u1", "item", "direct"))!!.quality)
    }

    @Test
    fun nothingIsImportedWithTheCacheOffOrASmallerOne() {
        val off = cache(maxBytes = 0L)
        assertFalse(off.importExisting("yandex:301", "7", "mp3-320", file, snapshot))
        off.awaitIdle()
        assertEquals(0, db.storedTracks().cacheRows().size)
        caches.remove(off)
        off.cache.release()

        val small = cache(maxBytes = 50_000L)
        assertFalse("larger than the whole cache", small.importExisting("yandex:301", "7", "mp3-320", file, snapshot))
        assertFalse(small.isComplete(StreamCache.key("yandex:301", "7", "mp3-320")))
    }
}
