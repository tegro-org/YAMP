package org.tegro.yamp.presentation.catalog

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.data.account.AccountOrderStore
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.YandexClientsImpl
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.data.provider.jellyfin.cache.JellyfinDatabases
import org.tegro.yamp.data.provider.local.LocalOverview
import org.tegro.yamp.data.provider.yandex.YandexStreamResolver
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.SearchRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.account.Provider

/**
 * The Library tab's view model, built the way the app builds it, with a signed-in Jellyfin account. It once crashed
 * on the first open of the Music tab because a property it needs was declared after `init {}`: construction alone
 * runs the first collect and `watchChanges`, so this test fails on any initialisation-order bug.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JellyfinLibraryViewModelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    /** The Jellyfin server is not there: every call is refused at once, so nothing waits for a network. */
    private val offline = Interceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("")
            .body("{}".toResponseBody("application/json".toMediaType())).build()
    }
    private val http = OkHttpClient.Builder().addInterceptor(offline).build()

    private val auth = FakeAuthRepository(null)
    private val jellyfinStore = JellyfinAccountStore { context.getSharedPreferences("jlvm_jellyfin", Context.MODE_PRIVATE) }
    private val clients = YandexClientsImpl(http, json, auth, context)
    private val cache = PlaylistCacheManager(context, json)
    private val library = LibraryRepository(clients, auth, cache)
    private val dispatchers = object : DispatcherProvider {
        override val main get() = kotlinx.coroutines.Dispatchers.Unconfined
        override val io get() = kotlinx.coroutines.Dispatchers.Unconfined
        override val default get() = kotlinx.coroutines.Dispatchers.Unconfined
    }
    private val registry = ProviderRegistry(
        auth,
        YandexStreamResolver.Factory(NoLinks, dispatchers) { null },
        library,
        UserPlaylistsRepository(clients, auth, library, cache),
        SearchRepository(clients),
        CatalogRepository(clients),
        jellyfinStore, JellyfinClients(http, jellyfinStore, context), JellyfinDatabases(context),
        org.tegro.yamp.data.player.SoundMode(kotlinx.coroutines.flow.flowOf(false), {}, { true })
    )

    private val home = JellyfinAccount(
        serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
        userId = "u1", userName = "alex", token = "tok", serverVersion = "12.4.0", serverVersionAt = System.currentTimeMillis()
    )

    @After
    fun tearDown() {
        jellyfinStore.accounts.value.forEach { jellyfinStore.remove(it.id) }
    }

    private val played = mutableListOf<Pair<AccountId, List<String>>>()

    private fun viewModel(): JellyfinLibraryViewModel = JellyfinLibraryViewModel(
        registry,
        TrackDownloadManager(context, OkHttpClient()),
        PlayRequests(),
        SignedInAccounts(auth, jellyfinStore, AccountOrderStore { context.getSharedPreferences("jlvm_order", Context.MODE_PRIVATE) }),
        MutableStateFlow(LocalOverview()),
        { owner, tracks -> played += owner to tracks.map { it.ref.id } }
    )

    /** Lets what the view model posted to the main looper run, for a moment at most. */
    private fun settle(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + SETTLE_MS
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MS)
        }
    }

    @Test
    fun `a second Yandex account has its own count and plays only its cached favourites`() {
        val anna = AccountId.yandex("101")
        val rock = AccountId.yandex("202")
        auth.allAccounts.value = listOf(
            UserAccount(uid = "101", login = "anna", token = "first"),
            UserAccount(uid = "202", login = "rock", token = "second")
        )
        runBlocking {
            cache.saveLikedTracks(anna.value, listOf(TrackDetailsDto(JsonPrimitive("1"))))
            cache.saveLikedTracks(rock.value, listOf(TrackDetailsDto(JsonPrimitive("2")), TrackDetailsDto(JsonPrimitive("3"))))
        }
        val vm = viewModel()
        settle { vm.sections.value.size == 2 && !vm.refreshing.value }
        assertEquals(mapOf(anna to 1, rock to 2), vm.sections.value.associate { it.account to it.counts[LibraryRow.LIKED] })
        vm.playFavourites(rock, shuffle = false)
        settle { played.isNotEmpty() }
        assertEquals(listOf(rock to listOf("2", "3")), played)
        auth.removeAccount("202")
        vm.playFavourites(rock, shuffle = false)
        settle { vm.sections.value.size == 1 }
        assertEquals(listOf(rock to listOf("2", "3")), played)
    }

    @Test
    fun `it builds with a signed-in Jellyfin account and lists it with its playlist capability`() {
        jellyfinStore.add(home)

        val vm = viewModel()
        settle { vm.sections.value.any { it.account == home.id && it.canCreatePlaylist } }

        val section = vm.sections.value.single { it.account.provider == Provider.JELLYFIN }
        assertEquals(home.id, section.account)
        assertTrue("12.4 can create: the Playlists row stays at 0", section.canCreatePlaylist)
        assertTrue(org.tegro.yamp.presentation.catalog.LibraryRow.PLAYLISTS in section.rows)
    }

    @Test
    fun `a refresh and a later sign-in go through the same watchers without a crash`() {
        val vm = viewModel()
        assertTrue("nobody yet", vm.sections.value.isEmpty())

        jellyfinStore.add(home)
        settle { vm.sections.value.isNotEmpty() }
        vm.refresh()
        settle { !vm.refreshing.value }

        assertEquals(listOf(home.id), vm.sections.value.map { it.account })
        assertFalse(vm.refreshing.value)
    }

    @Test
    fun `an old server has no playlist capability`() {
        jellyfinStore.add(home.copy(serverVersion = "10.7.0"))

        val vm = viewModel()
        settle { vm.sections.value.isNotEmpty() }
        vm.refresh()
        settle { !vm.refreshing.value }

        assertFalse(vm.sections.value.single().canCreatePlaylist)
    }

    /** The controller's link store is not used by these calls. */
    private object NoLinks : org.tegro.yamp.data.network.TrackUrlResolver {
        override fun qualityOf(trackId: String, account: AccountId?) = null
        override fun offeredOf(trackId: String, account: AccountId?): String? = null
        override fun getResolvedUrl(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): String? = null
        override suspend fun getOrFetchUrl(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): String? = null
        override suspend fun resolveOrdinaryStream(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = null
        override fun playableCopy(trackId: String): java.io.File? = null
        override fun hasPlayableCopy(trackId: String) = false
        override fun evictUrl(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = Unit
        override fun preloadTracks(trackIds: List<String>, account: org.tegro.yamp.domain.account.AccountId?) = Unit
        override fun clearCache() = Unit
    }

    private companion object {
        const val SETTLE_MS = 3_000L
        const val POLL_MS = 20L
    }
}
