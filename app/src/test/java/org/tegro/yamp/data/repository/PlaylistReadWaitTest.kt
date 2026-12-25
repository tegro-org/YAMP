package org.tegro.yamp.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** A saved playlist list does not wait for a slow server (R2-5), and a playlist it does not hold yet still does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaylistReadWaitTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    /** The server answers once this is opened. */
    private val answer = CountDownLatch(1)
    private val asked = CountDownLatch(1)

    private val server = Interceptor { chain ->
        asked.countDown()
        check(answer.await(10, TimeUnit.SECONDS))
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(
                """{"result":[{"kind":11,"title":"Renamed","revision":2},{"kind":12,"title":"New","revision":1}]}"""
                    .toResponseBody("application/json".toMediaType())
            ).build()
    }

    private val api = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(OkHttpClient.Builder().addInterceptor(server).build())
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    private val account = UserAccount(uid = "909", login = "slow", token = "token")
    private val id = account.accountId()
    private val auth = FakeAuthRepository(account)
    private val cache = PlaylistCacheManager(ApplicationProvider.getApplicationContext(), json)
    private val repository = UserPlaylistsRepository(FixedYandexClients(api), LibraryRepository(FixedYandexClients(api), auth, cache), cache)

    private val saved = UserPlaylistDto(kind = JsonPrimitive(11), title = "Old", revision = 1)

    @Before
    fun save() = runBlocking {
        cache.clearUserCache(id.value)
        cache.saveUserPlaylists(id.value, listOf(saved))
    }

    @After
    fun release() {
        answer.countDown()
    }

    @Test
    fun aSlowServerGivesTheSavedListAndThePageFollowsLater() = runBlocking {
        val before = repository.changesOf(id).value

        val read = withTimeout(5_000) { repository.playlistsForRead(id) }

        assertEquals(listOf("Old"), read.map { it.title })
        assertEquals("the second read does not wait either", listOf("Old"), repository.playlistsForRead(id).map { it.title })
        answer.countDown()
        withTimeout(5_000) { repository.changesOf(id).first { it > before } }
        assertEquals(listOf("Renamed", "New"), repository.playlistsForRead(id).map { it.title })
    }

    @Test
    fun aPlaylistMissingFromTheSavedListIsWaitedFor() = runBlocking {
        repository.readWaitMs = 10
        Thread { asked.await(5, TimeUnit.SECONDS); Thread.sleep(200); answer.countDown() }.start()

        val found = repository.findForRead(id) { it.kindString == "12" }

        assertEquals("New", found?.title)
    }

    @Test
    fun aRenamedPlaylistIsFoundByItsNewName() = runBlocking {
        repository.readWaitMs = 10
        Thread { asked.await(5, TimeUnit.SECONDS); Thread.sleep(200); answer.countDown() }.start()

        assertEquals("Renamed", repository.findForRead(id) { it.title == "Renamed" }?.title)
    }

    @Test
    fun anAnswerAfterTheSignOutIsNotSaved() = runBlocking {
        repository.readWaitMs = 10
        repository.playlistsForRead(id)
        auth.allAccounts.value = emptyList()
        cache.clearUserCache(id.value)
        answer.countDown()

        assertNull(repository.findForRead(id) { it.kindString == "12" })
        assertEquals(emptyList<UserPlaylistDto>(), cache.loadUserPlaylists(id.value))
    }
}
