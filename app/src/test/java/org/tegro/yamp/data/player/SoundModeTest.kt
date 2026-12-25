package org.tegro.yamp.data.player

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File

/** Compatible sound: only the ordinary request goes out, and a saved FLAC file does not count as a copy to play. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SoundModeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val requested = mutableListOf<String>()

    private val server = Interceptor { chain ->
        val url = chain.request().url
        requested += url.encodedPath
        val body = when {
            url.encodedPath.endsWith("/download-info") -> """{"result":[
                {"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://storage.example/info"}
            ]}"""
            url.host == "storage.example" -> "<download-info><host>h.example</host><path>/p</path><ts>1</ts><s>s</s></download-info>"
            else -> """{"error":{"name":"unexpected","message":""}}"""
        }
        val ok = url.encodedPath.endsWith("/download-info") || url.host == "storage.example"
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(if (ok) 200 else 404)
            .message("")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val client = OkHttpClient.Builder().addInterceptor(server).build()
    private val api = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(client)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    private fun mode(choice: Boolean?, decoder: Boolean = true) = SoundMode(flowOf(choice), {}, { decoder })

    private fun manager(mode: SoundMode, downloads: TrackDownloadManager = TrackDownloadManager(context, HttpOnlyClients(client))) =
        TrackPreloadManager(FixedYandexClients(api, client), downloads, NoAuth, mode)

    /** Wait for the mode to load: [SoundMode.compatible] is the main thread's quick answer. */
    private suspend fun SoundMode.loaded(value: Boolean) = apply { withTimeout(2_000) { compatible.first { it == value } } }

    private fun saved(trackId: String, quality: String?): TrackDownloadManager {
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        File(dir, "$trackId.mp3").writeBytes(ByteArray(16))
        File(dir, "$trackId.quality").apply { if (quality != null) writeText(quality) else delete() }
        val index = org.tegro.yamp.data.download.inMemoryDownloadIndex(context)
        val downloads = TrackDownloadManager(context, HttpOnlyClients(client), index = index)
        // The backfill indexes what is in the folder, as the app does at its start
        runBlocking {
            org.tegro.yamp.data.download.backfillOf(
                index, downloads, org.tegro.yamp.data.download.FakeLikes(), org.tegro.yamp.data.download.FakeDownloadAccounts()
            ).run()
        }
        return downloads
    }

    @Test
    fun aChoiceWinsOverTheDevice() = runBlocking {
        assertTrue(mode(true, decoder = true).isCompatible())
        assertFalse(mode(false, decoder = false).isCompatible())
    }

    @Test
    fun withNoChoiceOnlyADeviceWithoutADecoderIsCompatible() = runBlocking {
        assertFalse(mode(null, decoder = true).isCompatible())
        assertTrue(mode(null, decoder = false).isCompatible())
    }

    @Test
    fun aDeviceChecksItsDecodersOnce() = runBlocking {
        var checks = 0
        val mode = SoundMode(flowOf(null), {}, hasFlacDecoder = { checks++; true })
        repeat(3) { mode.isCompatible() }
        assertEquals(1, checks)
    }

    @Test
    fun choosingWaitsUntilTheQuickAnswerAgrees() = runBlocking {
        val saved = MutableStateFlow<Boolean?>(false)
        val mode = SoundMode(saved, { saved.value = it }, { true })
        mode.loaded(false)

        withTimeout(2_000) { mode.choose(true) }

        assertTrue(mode.compatible.value)
    }

    @Test
    fun compatibleDownloadsTakeOnlyTheOrdinaryStream() = runBlocking {
        val stream = manager(mode(true)).resolveForDownload("1", null)

        assertNotNull(stream)
        assertEquals("mp3", stream!!.quality.codec)
        assertEquals(192, stream.quality.bitrateKbps)
        assertEquals(listOf("/tracks/1/download-info", "/info"), requested)
    }

    @Test
    fun compatiblePlaybackTakesOnlyTheOrdinaryStream() = runBlocking {
        val manager = manager(mode(true))

        assertNotNull(manager.getOrFetchUrl("2", null))

        assertEquals(192, manager.qualityOf("2", null)?.bitrateKbps)
        assertEquals(listOf("/tracks/2/download-info", "/info"), requested)
    }

    @Test
    fun inCompatibleSoundASavedFlacIsNotACopyToPlay() = runBlocking {
        val downloads = saved("10", "flac:1411")
        val manager = manager(mode(true).loaded(true), downloads)

        assertFalse(manager.hasPlayableCopy("10", null))
        assertNull(manager.playableCopy("10", null))
        assertNotNull("so the stream is fetched instead", manager.getOrFetchUrl("10", null))
    }

    @Test
    fun aSavedMp3PlaysInCompatibleSound() = runBlocking {
        val downloads = saved("11", "mp3:192")
        val manager = manager(mode(true).loaded(true), downloads)

        assertTrue(manager.hasPlayableCopy("11", null))
        assertNotNull(manager.playableCopy("11", null))
    }

    @Test
    fun aFileFromBeforeQualitiesWereSavedPlaysInCompatibleSound() = runBlocking {
        val downloads = saved("12", null)
        val manager = manager(mode(true).loaded(true), downloads)

        assertTrue(manager.hasPlayableCopy("12", null))
    }

    @Test
    fun outsideCompatibleSoundASavedFlacStaysACopy() = runBlocking {
        val downloads = saved("13", "flac:1411")
        val manager = manager(mode(false).loaded(false), downloads)

        assertTrue(manager.hasPlayableCopy("13", null))
        assertNotNull(manager.playableCopy("13", null))
    }

    private val driver = org.tegro.yamp.domain.account.AccountId.yandex("1")
    private val passenger = org.tegro.yamp.domain.account.AccountId.yandex("2")

    /** The device's choice is [global]; [compatibleOne] has its own, the other way round. */
    private fun perAccount(global: Boolean, compatibleOne: org.tegro.yamp.domain.account.AccountId) = SoundMode(
        flowOf(global), {}, { true },
        object : AccountQualitySource {
            override fun chosen(account: String, metered: Boolean): Boolean? = if (account == compatibleOne.value) !global else null
            override fun economy(account: String, metered: Boolean) = false
            override fun isMetered() = false
        }
    )

    @Test
    fun anAccountOfCompatibleSoundGetsTheStreamInsteadOfASavedFlac() = runBlocking {
        val manager = manager(perAccount(global = false, compatibleOne = driver).loaded(false), saved("20", "flac:1411"))

        assertFalse(manager.hasPlayableCopy("20", driver))
        assertNull(manager.playableCopy("20", driver))
        assertNotNull(manager.getOrFetchUrl("20", driver))
        assertTrue(manager.hasPlayableCopy("20", passenger))
        assertNotNull(manager.playableCopy("20", passenger))
        assertNull("the file is that account's stream", manager.getOrFetchUrl("20", passenger))
    }

    @Test
    fun anAccountOfBestSoundPlaysASavedFlacOnACompatibleDevice() = runBlocking {
        val manager = manager(perAccount(global = true, compatibleOne = driver).loaded(true), saved("21", "flac:1411"))

        assertTrue(manager.hasPlayableCopy("21", driver))
        assertNotNull(manager.playableCopy("21", driver))
        assertFalse(manager.hasPlayableCopy("21", passenger))
        assertNull(manager.playableCopy("21", passenger))
    }

    @Test
    fun whatIsKnownOfAStreamIsOneAccountsOwn() = runBlocking {
        val manager = manager(mode(true).loaded(true))

        assertNotNull(manager.getOrFetchUrl("22", driver))

        assertEquals(192, manager.qualityOf("22", driver)?.bitrateKbps)
        assertNotNull(manager.offeredOf("22", driver))
        assertNull(manager.qualityOf("22", passenger))
        assertNull(manager.offeredOf("22", passenger))
    }

    private object NoAuth : AuthRepository {
        override val allAccounts = MutableStateFlow(emptyList<UserAccount>())
        override fun getAllAccounts(): List<UserAccount> = emptyList()
        override fun saveToken(token: String) = true
        override fun saveOrUpdateAccount(account: UserAccount) = Unit
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
    }
}
