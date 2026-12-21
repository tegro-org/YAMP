package org.tegro.yamp.data.player

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CoverRef
import org.tegro.yamp.data.download.CoverStore
import org.tegro.yamp.data.download.StoredCovers
import org.tegro.yamp.domain.account.AccountId
import java.io.File
import java.io.FileNotFoundException
import java.io.FileInputStream

/** The provider's `stored/<hash>` branch of 5c-3: the cover store's file for a valid hash, nothing for a bad one or one with no file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ArtworkProviderStoredTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.cacheDir, "artwork-stored-test")
    private val store = CoverStore(dir, OkHttpClient())
    private val hash = "d".repeat(64)

    @Before
    fun setUp() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        BrowseArtwork.storedHash = { _, _ -> null }
    }

    @Test
    fun theCarOfAnotherServerAddressGetsTheStoredFile() {
        // The download has the new address (fake hosts), the queue entry the car shows has the old one
        val key = "https://new.example.test/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"
        val owner = AccountId.jellyfin("srv", "anna")
        StoredCovers(MutableStateFlow(listOf(CoverRef(key, hash, owner.value))), store, CoroutineScope(Job() + Dispatchers.Unconfined))
        store.file(hash).writeBytes(byteArrayOf(7, 8))
        val uri = BrowseArtwork.uriFor("https://old.example.invalid/jellyfin/Items/1/Images/Primary?fillWidth=400&fillHeight=400&tag=a", owner)!!
        assertEquals(listOf(BrowseArtwork.STORED_PATH, hash), uri.pathSegments)
        BrowseArtwork.openStored(uri.pathSegments[1], store).use { fd ->
            assertEquals(listOf<Byte>(7, 8), FileInputStream(fd.fileDescriptor).use { it.readBytes() }.toList())
        }
    }

    @Test
    fun remoteKeysKeepTheRequestingUserWithoutExposingTheirId() {
        val url = "https://server.example/Items/42/Images/Primary"
        val a = AccountId.jellyfin("srv", "anna")
        val b = AccountId.jellyfin("srv", "boris")
        val keys = listOf(a, b).map { BrowseArtwork.uriFor(url, it)!!.lastPathSegment!! }
        assertEquals(2, keys.distinct().size)
        assertEquals(listOf(a, b), keys.map { BrowseArtwork.remoteOf(it)?.owner })
    }

    @Test
    fun aStoredHashIsServedFromItsFile() {
        store.file(hash).writeBytes(byteArrayOf(1, 2, 3))
        BrowseArtwork.openStored(hash, store).use { fd ->
            assertEquals(listOf<Byte>(1, 2, 3), FileInputStream(fd.fileDescriptor).use { it.readBytes() }.toList())
        }
    }

    @Test
    fun aBadHashIsRejectedBeforeItNamesAPath() {
        store.file(hash).writeBytes(byteArrayOf(1))
        for (bad in listOf("", "../" + "d".repeat(61), "D".repeat(64), "d".repeat(63), "d".repeat(65), "$hash\n", "..", "stored/$hash")) {
            assertThrows(bad, FileNotFoundException::class.java) { BrowseArtwork.openStored(bad, store) }
        }
    }

    @Test
    fun aHashWithNoFileIsNotFound() {
        assertThrows(FileNotFoundException::class.java) { BrowseArtwork.openStored("e".repeat(64), store) }
    }
}
