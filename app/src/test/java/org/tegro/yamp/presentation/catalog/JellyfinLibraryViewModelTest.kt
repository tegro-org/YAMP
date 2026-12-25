package org.tegro.yamp.presentation.catalog

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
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
import org.tegro.yamp.data.network.AccountTokenInterceptor
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.presentation.FakeFolders
import org.tegro.yamp.presentation.FavouritesProvider
import org.tegro.yamp.presentation.favTrack
import kotlinx.coroutines.launch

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
    private val clients = YandexClientsImpl(OkHttpClient.Builder().addInterceptor(AccountTokenInterceptor { null }).build(), json, auth, context)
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
        UserPlaylistsRepository(clients, library, cache),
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
        collecting?.cancel()
        jellyfinStore.accounts.value.forEach { jellyfinStore.remove(it.id) }
    }

    private fun viewModel(): JellyfinLibraryViewModel = JellyfinLibraryViewModel(
        jellyfinStore, registry::provider, auth,
        TrackDownloadManager(context, HttpOnlyClients(OkHttpClient())),
        PlayRequests(),
        SignedInAccounts(auth, jellyfinStore, AccountOrderStore { context.getSharedPreferences("jlvm_order", Context.MODE_PRIVATE) }),
        MutableStateFlow(LocalOverview()),
        { kotlinx.coroutines.flow.flowOf(true) },
        { _, _, _ -> }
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

    // region Play / Shuffle of a section (Phase 11 B7)

    private class Played(val account: org.tegro.yamp.domain.account.AccountId, val ids: List<String>)

    private val played = mutableListOf<Played>()
    private val playRequests = PlayRequests()
    private val messages = mutableListOf<Int>()
    private var collecting: kotlinx.coroutines.Job? = null
    private val localId = org.tegro.yamp.domain.account.AccountId.local()
    private val jfA = org.tegro.yamp.domain.account.AccountId.jellyfin("srv1", "a")
    private val jfB = org.tegro.yamp.domain.account.AccountId.jellyfin("srv1", "b")

    /** The view model over [providers] (by account), as the Library builds it; what it plays and says is in [played] and [messages]. */
    private fun playing(vararg providers: org.tegro.yamp.domain.provider.MusicProvider): JellyfinLibraryViewModel {
        val byAccount = providers.associateBy { it.account }
        val vm = JellyfinLibraryViewModel(
            jellyfinStore, { byAccount[it] }, auth,
            TrackDownloadManager(context, HttpOnlyClients(OkHttpClient())),
            playRequests,
            SignedInAccounts(auth, jellyfinStore, AccountOrderStore { context.getSharedPreferences("jlvm_order", Context.MODE_PRIVATE) }),
            MutableStateFlow(LocalOverview()),
            { kotlinx.coroutines.flow.flowOf(true) },
            { account, tracks, _ -> played += Played(account, tracks.map { it.ref.id }) }
        )
        collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { vm.messages.collect { messages += it } }
        return vm
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun ids(vararg id: String) = id.toList()

    @Test
    fun aSlowReadOfAnEarlierTapDoesNotReplaceANewerTap() {
        val slow = kotlinx.coroutines.CompletableDeferred<Outcome<List<org.tegro.yamp.domain.media.Track>>>()
        val vm = playing(
            FavouritesProvider(jfA, { slow.await() }),
            FavouritesProvider(jfB, { Outcome.Ok(listOf(favTrack("b1"))) })
        )

        vm.playFavourites(jfA, shuffle = false)
        vm.playFavourites(jfB, shuffle = false)
        slow.complete(Outcome.Ok(listOf(favTrack("a1"))))
        idle()

        assertEquals(listOf(jfB), played.map { it.account })
        assertEquals(ids("b1"), played.single().ids)
    }

    @Test
    fun anOlderReadThatIgnoresItsCancellationDoesNotPlayEither() {
        val slow = kotlinx.coroutines.CompletableDeferred<Outcome<List<org.tegro.yamp.domain.media.Track>>>()
        val vm = playing(
            FavouritesProvider(jfA, { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { slow.await() } }),
            FavouritesProvider(jfB, { Outcome.Ok(listOf(favTrack("b1"))) })
        )

        vm.playFavourites(jfA, shuffle = false)
        vm.playFavourites(jfB, shuffle = true)
        slow.complete(Outcome.Ok(listOf(favTrack("a1"))))
        idle()

        assertEquals(listOf(jfB), played.map { it.account })
        assertTrue("the older read's failure is not announced either", messages.isEmpty())
    }

    @Test
    fun aFailedReadPlaysNothingAndSaysSoOnce() {
        val vm = playing(FavouritesProvider(jfA, { Outcome.Err(ProviderError.Network) }))

        vm.playFavourites(jfA, shuffle = false)
        idle()
        assertTrue(played.isEmpty())
        assertEquals(listOf(org.tegro.yamp.R.string.library_play_failed), messages)
        assertEquals("a failed read is not a start", null, playRequests.starts.value)

        vm.playFavourites(jfA, shuffle = true)
        idle()
        assertTrue(played.isEmpty())
        assertEquals("a tap again asks again and says it again", 2, messages.size)
    }

    @Test
    fun aSuccessfullyEmptyListOfAnotherProviderDoesNothingQuietly() {
        val vm = playing(FavouritesProvider(jfA, { Outcome.Ok(emptyList()) }))

        vm.playFavourites(jfA, shuffle = false)
        idle()

        assertTrue(played.isEmpty())
        assertTrue(messages.isEmpty())
        assertEquals(null, playRequests.starts.value)
    }

    @Test
    fun aListPlaysWithoutItsUnavailableTracksAndCountsAsAStart() {
        val vm = playing(FavouritesProvider(jfA, { Outcome.Ok(listOf(favTrack("a1"), favTrack("gone", available = false), favTrack("a2"))) }))

        vm.playFavourites(jfA, shuffle = false)
        idle()

        assertEquals(ids("a1", "a2"), played.single().ids)
        assertTrue(playRequests.starts.value != null)
    }

    @Test
    fun thisDeviceWithoutFavouritesPlaysAllItsFilesInFolderOrder() {
        val folders = FakeFolders(mapOf("f1" to listOf(favTrack("a"), favTrack("b")), "f2" to listOf(favTrack("c"))), rootTracks = listOf(favTrack("d")))
        val vm = playing(FavouritesProvider(localId, { Outcome.Ok(emptyList()) }, folders))

        vm.playFavourites(localId, shuffle = false)
        idle()

        assertEquals(ids("a", "b", "c", "d"), played.single().ids)
        assertTrue(messages.isEmpty())
    }

    @Test
    fun thisDeviceWithFavouritesPlaysThemNotAllFiles() {
        val folders = FakeFolders(mapOf("f1" to listOf(favTrack("a"), favTrack("b"))))
        val vm = playing(FavouritesProvider(localId, { Outcome.Ok(listOf(favTrack("b"))) }, folders))

        vm.playFavourites(localId, shuffle = false)
        idle()

        assertEquals(ids("b"), played.single().ids)
    }

    @Test
    fun aFailedReadOfThisDevicesFavouritesPlaysNothingNotAllFiles() {
        val folders = FakeFolders(mapOf("f1" to listOf(favTrack("a"))))
        val vm = playing(FavouritesProvider(localId, { Outcome.Err(ProviderError.Network) }, folders))

        vm.playFavourites(localId, shuffle = false)
        idle()

        assertTrue(played.isEmpty())
        assertEquals(listOf(org.tegro.yamp.R.string.library_play_failed), messages)
    }

    @Test
    fun aFailingFolderOfThisDevicePlaysNoPartialList() {
        val folders = FakeFolders(mapOf("f1" to listOf(favTrack("a")), "broken" to null), rootTracks = listOf(favTrack("d")))
        val vm = playing(FavouritesProvider(localId, { Outcome.Ok(emptyList()) }, folders))

        vm.playFavourites(localId, shuffle = false)
        idle()

        assertTrue(played.isEmpty())
        assertEquals(listOf(org.tegro.yamp.R.string.library_play_failed), messages)
        assertEquals(null, playRequests.starts.value)
    }

    @Test
    fun anUnreadableRootOfThisDevicePlaysNothing() {
        val vm = playing(FavouritesProvider(localId, { Outcome.Ok(emptyList()) }, FakeFolders(emptyMap(), rootFails = true)))

        vm.playFavourites(localId, shuffle = false)
        idle()

        assertTrue(played.isEmpty())
        assertEquals(1, messages.size)
    }

    @Test
    fun shuffleFollowsTheSameRules() {
        val ok = FakeFolders(mapOf("f1" to listOf(favTrack("a"), favTrack("b"), favTrack("c"))))
        val vm = playing(
            FavouritesProvider(localId, { Outcome.Ok(emptyList()) }, ok),
            FavouritesProvider(jfA, { Outcome.Err(ProviderError.Network) }),
            FavouritesProvider(jfB, { Outcome.Ok(listOf(favTrack("b1"), favTrack("b2"))) })
        )

        vm.playFavourites(jfA, shuffle = true)
        idle()
        assertTrue("a failed read plays nothing", played.isEmpty())
        assertEquals(1, messages.size)

        vm.playFavourites(localId, shuffle = true)
        idle()
        assertEquals("all the files, in some order", ids("a", "b", "c"), played.last().ids.sorted())

        vm.playFavourites(jfB, shuffle = true)
        idle()
        assertEquals(ids("b1", "b2"), played.last().ids.sorted())
        assertEquals(2, played.size)
        assertEquals(1, messages.size)
    }

    // endregion

    /** The controller's link store is not used by these calls. */
    private object NoLinks : org.tegro.yamp.data.network.TrackUrlResolver {
        override fun qualityOf(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = null
        override fun offeredOf(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): String? = null
        override fun getResolvedUrl(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): String? = null
        override suspend fun getOrFetchUrl(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): String? = null
        override suspend fun resolveOrdinaryStream(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = null
        override fun playableCopy(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): java.io.File? = null
        override fun hasPlayableCopy(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = false
        override fun evictUrl(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = Unit
        override fun preloadTracks(trackIds: List<String>, account: org.tegro.yamp.domain.account.AccountId?) = Unit
        override fun clearCache() = Unit
    }

    private companion object {
        const val SETTLE_MS = 3_000L
        const val POLL_MS = 20L
    }
}
