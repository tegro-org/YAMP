package org.tegro.yamp.utils

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.data.provider.jellyfin.JellyfinImageAuth
import org.tegro.yamp.data.provider.yandex.YandexCover
import org.tegro.yamp.provider.jellyfin.JellyfinAuthHeader
import org.tegro.yamp.provider.jellyfin.JellyfinCover
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Exercise Coil's actual fetcher, including the hand-off of the queue owner to OkHttp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class JellyfinQueueCoverTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun restoredQueueCoverResolvesTheMediaSessionSize() {
        val original = JellyfinCover("https://retired.invalid/", "123", "tag")
        assertEquals(original.url(400), YandexCover(original.key).url(400))
    }

    @Test
    fun savedAndFreshCoversReachTheQueueOwnersCurrentServer() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<Pair<String, Headers>>()
        val png = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        server.createContext("/") { exchange ->
            requests += exchange.requestURI.toString() to exchange.requestHeaders
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, png.size.toLong())
            exchange.responseBody.use { it.write(png) }
        }
        val host = "http://127.0.0.1:${server.address.port}"
        val accounts = JellyfinAccountStore { context.getSharedPreferences("queue-covers", Context.MODE_PRIVATE) }
        val first = JellyfinAccount("$host/current", "srv", "Home", userId = "one", userName = "A", token = "a")
        val owner = first.copy(userId = "two", userName = "B", token = "b")
        accounts.add(first)
        accounts.add(owner)
        val clients = JellyfinClients(OkHttpClient(), accounts, context)
        val auth = JellyfinImageAuth(accounts, clients)
        val client = auth.configure(OkHttpClient.Builder()).build()
        val loader = ImageLoader.Builder(context)
            .coroutineContext(Dispatchers.IO)
            .diskCache(null)
            .memoryCache(null)
            .allowHardware(false)
            .components {
                add(StoredCoverInterceptor { null })
                add(OkHttpNetworkFetcherFactory(callFactory = { StoredCoverInterceptor.calls(client) }))
            }.build()
        server.start()
        try {
            for (base in listOf("$host/current/", "$host/old/", "https://retired.invalid:8443/proxy/jf/")) {
                for (size in CoverSize.entries) {
                    val cover = JellyfinCover(base, "123", "tag")
                    // SessionQueue asks the DTO-backed cover for a sized URL. The switcher and player use the key.
                    val uri = if (size == CoverSize.Medium) YandexCover(cover.key).url(size.px) else cover.key
                    val request = ImageRequest.Builder(context).cover(uri, size, owner.id).build()
                    val result = runBlocking { loader.execute(request) }
                    if (result is ErrorResult) throw result.throwable
                    val (path, headers) = requests.removeAt(0)
                    assertEquals(cover.copy(baseUrl = "/current/").url(size.px), path)
                    assertEquals(JellyfinAuthHeader.value(clients.info, owner.token), headers.getFirst("Authorization"))
                    assertNull(headers.getFirst("X-Yamp-Image-Owner"))
                }
            }
        } finally {
            loader.shutdown()
            server.stop(0)
        }
    }
}
