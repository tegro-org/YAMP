package org.tegro.yamp.data.updater

import android.app.Application
import android.content.Context
import org.tegro.yamp.data.network.AccountTokenInterceptor
import org.tegro.yamp.di.NetworkModule
import org.tegro.yamp.di.UpdateClient
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The token is for Yandex: the updater talks to GitHub and must not send it there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateRequestsTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val shared = NetworkModule.provideOkHttpClient(context)
    private val update = NetworkModule.provideUpdateClient(shared)

    /** A per-account Yandex client as `YandexClients` builds it: the shared base plus the account's token interceptor, first. */
    private val accountClient = shared.newBuilder().apply { interceptors().add(0, AccountTokenInterceptor { TOKEN }) }.build()

    private val sent = mutableListOf<Request>()

    /** Answers instead of the network, after every interceptor of the client has run. */
    private fun OkHttpClient.answering(body: String) = newBuilder()
        .addInterceptor(Interceptor { chain ->
            sent += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/octet-stream".toMediaType()))
                .build()
        })
        .build()

    @Test
    fun theTokenGoesToYandexHostsOnly() {
        for (url in listOf("https://example.com/file.mp3", "https://yandex.net.example.com/x", "https://notyandex.ru/x")) {
            accountClient.answering("x").newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertEquals(listOf(null, null, null), sent.map { it.header("Authorization") })
        sent.clear()
        for (url in listOf("https://storage.mds.yandex.net/get-mp3/1", "https://login.yandex.ru/info")) {
            accountClient.answering("x").newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertEquals(listOf("OAuth $TOKEN", "OAuth $TOKEN"), sent.map { it.header("Authorization") })
    }

    @Test
    fun yandexRequestsOfAnAccountClientCarryItsToken() {
        val request = Request.Builder().url("https://api.music.yandex.net/account/status").build()

        accountClient.answering("{}").newCall(request).execute().close()

        assertEquals("OAuth $TOKEN", sent.single().header("Authorization"))
    }

    @Test
    fun theSharedClientCarriesNoCredentialsToAnyHost() {
        for (url in listOf("https://api.music.yandex.net/account/status", "https://storage.mds.yandex.net/get-mp3/1", "https://example.com/x")) {
            shared.answering("x").newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertEquals(listOf(null, null, null), sent.map { it.header("Authorization") })
        assertEquals(listOf(null, null, null), sent.map { it.header("X-Yandex-Music-Client") })
    }

    @Test
    fun checkingForUpdatesSendsNoToken() = runBlocking {
        // v0.0.0 is never newer than any build (builds before the first tag are 0.0.0-dev…), so the result is UpToDate.
        val manager = GitHubUpdateManager(context, update.answering("""{"tag_name":"v0.0.0"}"""))

        val result = manager.checkForUpdates()

        assertTrue("the answer is still read: $result", result is UpdateCheckResult.UpToDate)
        val request = sent.single()
        assertEquals("api.github.com", request.url.host)
        assertNull(request.header("Authorization"))
        assertNull(request.header("X-Yandex-Music-Client"))
        assertEquals("YAMP-Android", request.header("User-Agent"))
        assertEquals("application/vnd.github.v3+json", request.header("Accept"))
    }

    @Test
    fun downloadingTheApkSendsNoToken() = runBlocking {
        val manager = GitHubUpdateManager(context, update.answering("apk"))

        val result = manager.downloadApk("https://github.com/tegro-org/YAMP/releases/download/v1/a.apk", APK_SHA256) {}

        assertEquals("the file still arrives and passes the checksum", "apk", result.getOrThrow().readText())
        val request = sent.single()
        assertEquals("github.com", request.url.host)
        assertNull(request.header("Authorization"))
        assertNull(request.header("X-Yandex-Music-Client"))
    }

    @Test
    fun theUpdateClientSharesTheCachePoolAndTimeoutsOfTheBase() {
        assertSame(shared.cache, update.cache)
        assertSame(shared.connectionPool, update.connectionPool)
        assertEquals(shared.connectTimeoutMillis, update.connectTimeoutMillis)
        assertEquals(shared.readTimeoutMillis, update.readTimeoutMillis)
        assertEquals(shared.interceptors.size, update.interceptors.size)
    }

    @Test
    fun theManagerAsksForTheUpdateClient() {
        val parameters = GitHubUpdateManager::class.java.constructors.single().parameters
        val client = parameters.single { it.type == OkHttpClient::class.java }

        assertTrue(client.isAnnotationPresent(UpdateClient::class.java))
    }

    private companion object {
        const val TOKEN = "secret-token"
        const val APK_SHA256 = "dd37c2d7274f7ea982cb83390c36918fee9ce8889073c44b68cdc00bdb8c3e04"
    }
}
