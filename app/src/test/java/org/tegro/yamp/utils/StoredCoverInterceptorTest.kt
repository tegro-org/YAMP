package org.tegro.yamp.utils

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor as CoilInterceptor
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.crossfade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.cache.CoverRef
import org.tegro.yamp.data.download.CoverStore
import org.tegro.yamp.data.download.StoredCovers
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * The image loader's interceptor of 5c-3, in the seam the screenshot tests use: a cover a download stored loads from its file with no
 * network call, and a cover with no image, no file or a data that is not a cover URL loads as it always did. The "network" is an
 * OkHttp interceptor that counts.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class StoredCoverInterceptorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.cacheDir, "stored-cover-interceptor-test")
    private val store = CoverStore(dir, OkHttpClient())
    private val key = "https://srv.example/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"
    private val hash = "c".repeat(64)

    /** What the engine (fetch and decode, after every interceptor) would have been asked to load, in order. */
    private val loaded = mutableListOf<Any?>()
    private val owner = AccountId.jellyfin("srv", "anna")
    private val refs = MutableStateFlow(listOf(CoverRef(key, hash, owner.value)))
    private lateinit var loader: ImageLoader

    @Before
    fun setUp() {
        dir.deleteRecursively()
        loaded.clear()
        val covers = StoredCovers(refs, store, CoroutineScope(Job() + Dispatchers.Unconfined))
        // Stands where the engine stands: the data it sees is what would go to the fetcher (a String: the network, a File: the disk).
        // The decoder of the host (ImageDecoder) is not available on the JVM, so the picture itself is not loaded here
        val engine = CoilInterceptor { chain ->
            loaded += chain.request.data
            SuccessResult(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).asImage(), chain.request, DataSource.MEMORY)
        }
        loader = ImageLoader.Builder(context)
            .coroutineContext(Dispatchers.Unconfined)
            .diskCache(null)
            .memoryCache(null)
            .allowHardware(false)
            .crossfade(false)
            .components {
                add(StoredCoverInterceptor { covers })
                add(engine)
            }
            .build()
    }

    private fun load(data: Any?) {
        val builder = ImageRequest.Builder(context)
        if (data is String) builder.cover(data, CoverSize.Small, owner) else builder.data(data)
        val result = runBlocking { loader.execute(builder.size(100).build()) }
        assertTrue(result is SuccessResult)
    }

    private fun storeFile() {
        dir.mkdirs()
        store.file(hash).writeBytes(ByteArray(10))
    }

    private fun sized(px: Int) = key.replace("{px}", px.toString())

    @Test
    fun aDownloadedCoverLoadsFromItsFileAtEverySize() {
        storeFile()
        for (px in listOf(200, 400, 1000)) load(sized(px))
        assertEquals("the stored file each time, never the URL: no request can go out", List(3) { store.file(hash) }, loaded)
    }

    @Test
    fun aCoverOfAnotherServerAddressIsServedFromTheSameFile() {
        // A queue entry made before the server's address changed: its URL has the old host (fake hosts), the download the new one
        storeFile()
        val moved = listOf("https://old.example.invalid", "http://192.0.2.9:8096", "https://proxy.example.test/jellyfin")
        for (host in moved) for (px in listOf(200, 400, 1000)) {
            load("$host/Items/1/Images/Primary?fillWidth=$px&fillHeight=$px&tag=a")
        }
        assertEquals(List(moved.size * 3) { store.file(hash) }, loaded)
        // another item of that server is not it
        loaded.clear()
        val other = "https://old.example.invalid/Items/2/Images/Primary?fillWidth=400&fillHeight=400&tag=a"
        load(other)
        assertEquals(listOf<Any?>(other), loaded)
    }

    @Test
    fun aMissingFileLoadsTheRemoteUrl() {
        // The row says it has an image; the disk does not
        load(sized(400))
        assertEquals(listOf<Any?>(sized(400)), loaded)
    }

    @Test
    fun aCoverNoDownloadHasLoadsTheRemoteUrl() {
        storeFile()
        val other = "https://srv.example/Items/2/Images/Primary?fillWidth=400&fillHeight=400&tag=a"
        load(other)
        assertEquals(listOf<Any?>(other), loaded)
    }

    @Test
    fun theIndexChangingIsSeenByTheNextRequest() {
        storeFile()
        refs.value = emptyList()
        load(sized(400))
        refs.value = listOf(CoverRef(key, hash, owner.value))
        load(sized(400))
        assertEquals(listOf(sized(400), store.file(hash)), loaded)
    }

    @Test
    fun dataThatIsNotAStringIsLeftAlone() {
        storeFile()
        load(store.file(hash))
        load(123)
        assertEquals(listOf(store.file(hash), 123), loaded)
    }

    @Test
    fun aFileTheLoaderIsGivenIsReadFromTheDisk() {
        // The file data the interceptor hands on must be one the real engine maps and fetches: it gets as far as the decoder
        storeFile()
        val real = ImageLoader.Builder(context).coroutineContext(Dispatchers.Unconfined).diskCache(null).memoryCache(null).build()
        val result = runBlocking { real.execute(ImageRequest.Builder(context).data(store.file(hash)).size(100).build()) }
        // 10 zero bytes are no image (and the JVM has no ImageDecoder): an error from the decoder, not "no fetcher for java.io.File"
        val error = (result as coil3.request.ErrorResult).throwable
        assertTrue(error.toString(), error.message?.contains("Unable to create a fetcher") != true && error.message?.contains("Unable to create a decoder") != true)
    }
}
