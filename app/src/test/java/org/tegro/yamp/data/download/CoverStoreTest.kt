package org.tegro.yamp.data.download

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.data.provider.jellyfin.JellyfinImageAuth
import org.tegro.yamp.provider.jellyfin.JellyfinAuthHeader
import java.io.File
import java.io.IOException

/**
 * The cover store of 5c-2: one file per distinct image named by its SHA-256, fetched at the canonical 1000 px through a client that
 * adds a Jellyfin account's header to its server only, written whole or not at all. The "server" is an OkHttp interceptor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoverStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.cacheDir, "cover-store-test")

    private val requested = mutableListOf<okhttp3.Request>()
    private var respond: (okhttp3.Request) -> Response = { image(it, bytes(1)) }

    private fun bytes(seed: Int, size: Int = 300) = ByteArray(size) { (it + seed).toByte() }

    private fun image(request: okhttp3.Request, body: ByteArray, code: Int = 200, type: String = "image/jpeg") =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(body.toResponseBody(type.toMediaType())).build()

    private fun response(request: okhttp3.Request, body: ResponseBody) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("").body(body).build()

    private val server = Interceptor { chain ->
        requested += chain.request()
        respond(chain.request())
    }

    private lateinit var store: CoverStore

    @Before
    fun setUp() {
        dir.deleteRecursively()
        requested.clear()
        store = CoverStore(dir, OkHttpClient.Builder().addInterceptor(server).build())
    }

    private fun stored(): List<String> = dir.list()?.sorted().orEmpty()

    private val jf = "https://jf.example/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"

    @Test
    fun theSameCoverTwiceIsOneFileNamedByItsHash() = runBlocking {
        val hash = store.store(jf)

        assertEquals(CoverStore.sha256(bytes(1)), hash)
        assertEquals(listOf("$hash.img"), stored())
        assertTrue(store.file(hash!!).readBytes().contentEquals(bytes(1)))
        val again = store.save(jf)
        assertEquals(SavedCover(hash, created = false), again)
        assertEquals(listOf("$hash.img"), stored())
    }

    @Test
    fun otherUrlsWithTheSameBytesAreTheSameFile() = runBlocking {
        // Jellyfin has one URL per song and the same picture behind them
        val a = store.store("https://jf.example/Items/1/Images/Primary?tag=a")
        val b = store.store("https://jf.example/Items/2/Images/Primary?tag=b")

        assertEquals(a, b)
        assertEquals(1, stored().size)
    }

    @Test
    fun twoImagesAreTwoFiles() = runBlocking {
        respond = { image(it, bytes(if (it.url.encodedPath.contains("/1/")) 1 else 2)) }

        val a = store.store("https://jf.example/Items/1/Images/Primary")
        val b = store.store("https://jf.example/Items/2/Images/Primary")

        assertNotNull(a)
        assertNotNull(b)
        assertFalse(a == b)
        assertEquals(listOf("$a.img", "$b.img").sorted(), stored())
    }

    @Test
    fun placeholdersAreFetchedAtThe1000PixelSizeAndFixedUrlsAsTheyAre() = runBlocking {
        store.store(jf)
        store.store("avatars.example/get-music-content/1/abc/%%")
        store.store("https://img.example/fixed/200x200?v=3")

        assertEquals("https://jf.example/Items/1/Images/Primary?fillWidth=1000&fillHeight=1000&tag=a", requested[0].url.toString())
        assertEquals("https://avatars.example/get-music-content/1/abc/1000x1000", requested[1].url.toString())
        assertEquals("https://img.example/fixed/200x200?v=3", requested[2].url.toString())
    }

    @Test
    fun onlyTheNamedUserAuthenticatesAtItsConfiguredImagePath(): Unit = runBlocking {
        val accounts = JellyfinAccountStore { context.getSharedPreferences("cover-auth", Context.MODE_PRIVATE) }
        val a = JellyfinAccount("https://jf.example", "server", "Home", userId = "one", userName = "A", token = "a")
        val b = a.copy(userId = "two", userName = "B", token = "b")
        accounts.add(a)
        accounts.add(b)
        val clients = JellyfinClients(OkHttpClient(), accounts, context)
        val auth = JellyfinImageAuth(accounts, clients)
        store = CoverStore(dir, OkHttpClient.Builder().addInterceptor(auth).addInterceptor(server).build())
        store.store(jf, b.id)
        store.store(jf, a.id)
        store.store(jf)
        store.store("https://avatars.example/cover/%%")
        assertEquals(JellyfinAuthHeader.value(clients.info, b.token), requested[0].header("Authorization"))
        assertEquals(JellyfinAuthHeader.value(clients.info, a.token), requested[1].header("Authorization"))
        assertNull(requested[2].header("Authorization"))
        assertNull(requested[3].header("Authorization"))
        assertNull(store.store(jf.replace("jf.example", "other.example"), b.id))
        assertNull(store.store(jf.replace("/Items", "/another/Items"), b.id))
        accounts.remove(b.id)
        assertNull(store.store(jf, b.id))
        assertEquals(4, requested.size)
        accounts.remove(a.id)
    }

    @Test
    fun aFailureIsNullAndLeavesNothingBehind() = runBlocking {
        respond = { image(it, bytes(1), code = 404) }
        assertNull(store.store(jf))

        respond = { image(it, "<html>sign in</html>".toByteArray(), type = "text/html") }
        assertNull("not an image", store.store(jf))

        respond = { throw IOException("no route") }
        assertNull(store.store(jf))

        assertTrue(stored().isEmpty())
    }

    @Test
    fun aBundledImageIsNotFetched() = runBlocking {
        assertNull(store.store("android.resource://org.tegro.music.yamp/drawable/cover"))
        assertNull(store.store("content://org.tegro.music.yamp.artwork/local/k/400"))
        assertTrue(requested.isEmpty())
    }

    @Test
    fun anImageThatIsCutOffHalfWayIsNeverWritten() = runBlocking {
        respond = {
            val cut = object : Source {
                private var first = true
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!first) throw IOException("connection reset")
                    first = false
                    sink.write(ByteArray(10))
                    return 10
                }
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }
            response(it, object : ResponseBody() {
                override fun contentType() = "image/jpeg".toMediaType()
                override fun contentLength() = -1L
                override fun source(): okio.BufferedSource = cut.buffer()
            })
        }

        assertNull(store.store(jf))
        assertTrue("neither the image nor a temporary file", stored().isEmpty())
    }

    @Test
    fun anImageOverTheSizeCapIsRejectedWhetherItsLengthIsKnownOrNot() = runBlocking {
        respond = { image(it, ByteArray((CoverStore.MAX_BYTES + 1).toInt())) }
        assertNull("announced", store.store(jf))

        respond = {
            response(it, object : ResponseBody() {
                override fun contentType() = "image/png".toMediaType()
                override fun contentLength() = -1L
                override fun source(): okio.BufferedSource = Buffer().write(ByteArray((CoverStore.MAX_BYTES + 1).toInt()))
            })
        }
        assertNull("not announced", store.store(jf))

        respond = { image(it, ByteArray(CoverStore.MAX_BYTES.toInt())) }
        assertNotNull("exactly the cap is fine", store.store(jf))
    }

    @Test
    fun aFolderThatCannotBeMadeIsNullNotACrash() = runBlocking {
        dir.parentFile!!.mkdirs()
        dir.writeText("a file where the folder should be")

        assertNull(store.store(jf))
        assertTrue(dir.isFile)
    }

    @Test
    fun aWholeWriteLeavesOnlyTheImage() = runBlocking {
        val hash = store.store(jf)!!

        assertEquals(listOf("$hash.img"), stored())
        assertFalse(stored().any { it.endsWith(".tmp") })
    }
}
