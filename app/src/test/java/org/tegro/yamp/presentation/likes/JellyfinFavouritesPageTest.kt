package org.tegro.yamp.presentation.likes

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.folders.FolderPins
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinFavorites
import org.tegro.yamp.data.provider.jellyfin.JellyfinProvider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.provider.jellyfin.JellyfinApiFactory
import org.tegro.yamp.provider.jellyfin.JellyfinClientInfo
import org.tegro.yamp.provider.jellyfin.JellyfinFavourites
import org.tegro.yamp.provider.jellyfin.JellyfinLibrary
import org.tegro.yamp.provider.jellyfin.JellyfinListCache
import org.tegro.yamp.provider.jellyfin.JellyfinMappers
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import java.io.IOException

/**
 * The Jellyfin Favourites page over a real provider with favourites (5b step 3a): once the account has `Favorites` the page takes the
 * likes path of every account (held list, then the server), so what it shows must stay what it showed — the server's favourite
 * tracks — and now follow the hearts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JellyfinFavouritesPageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("jfpage")
    private val account = f.alex.id
    private val refs = JellyfinRefs(f.alex.serverId)

    private val tracks = mutableListOf("t1", "t2")
    private var down = false
    private val requests = mutableListOf<String>()

    private val server = Interceptor { chain ->
        val request = chain.request()
        if (down) throw IOException("no route")
        requests += "${request.method} ${request.url.encodedPath}"
        val body = when {
            request.method != "GET" -> {
                val id = request.url.encodedPath.substringAfterLast('/')
                tracks.remove(id)
                if (request.method == "POST") tracks.add(0, id)
                """{"IsFavorite":true}"""
            }
            request.url.queryParameter("IncludeItemTypes") == "Audio" -> {
                val items = tracks.joinToString(",") { """{"Id":"$it","Name":"Name $it","Type":"Audio"}""" }
                """{"Items":[$items],"TotalRecordCount":${tracks.size},"StartIndex":0}"""
            }
            else -> """{"Items":[],"TotalRecordCount":0}"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("x")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }

    private lateinit var db: CacheDatabase
    private lateinit var provider: JellyfinProvider

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        f.clean()
        f.jellyfin.add(f.alex)
        db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
        val api = JellyfinApiFactory.create(OkHttpClient.Builder().addInterceptor(server).build(), f.alex.serverUrl, info()) { null }
        val noCache = object : JellyfinListCache {
            override suspend fun get(key: String): String? = null
            override suspend fun put(key: String, json: String) {}
        }
        val lib = JellyfinLibrary(api, f.alex.userId, JellyfinMappers(refs, f.alex.serverUrl + "/"), noCache)
        val favorites = JellyfinFavorites(account, JellyfinFavourites(lib) { "12.4.0" }, FavouriteStore(db.favourites()), FavouriteSyncs(), Dispatchers.Unconfined)
        provider = JellyfinProvider(account, lib, favorites = favorites)
        serve()
    }

    /** The registry's provider of the account is the real one built above (the registry builds its own only from a server). */
    @Suppress("UNCHECKED_CAST")
    private fun serve() {
        val field = ProviderRegistry::class.java.getDeclaredField("providers").apply { isAccessible = true }
        (field.get(f.registry) as MutableMap<String, MusicProvider>)[account.value] = provider
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        db.close()
        f.clean()
    }

    private fun info() = JellyfinClientInfo(client = "YAMP", device = "Phone", deviceId = "dev-1", version = "0.5.0")

    private fun catalog() = CatalogViewModel(
        f.catalog, RecordingCatalogPlayer(mutableListOf()), PlayRequests(), f.registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("jfpage_pins", Context.MODE_PRIVATE) },
        FakeCatalogDownloads(), f.accountContext, MutableStateFlow(true), MutableStateFlow(emptySet()), SavedStateHandle()
    )

    private fun CatalogViewModel.shown() = stack.value.last().tracks?.map { it.ref.id }

    private fun track(id: String) = Track(refs.track(id), "Name $id", emptyList(), null, null, null, false)

    @Test
    fun thePageShowsTheServersFavouritesWithHeartsAndFollowsTheHearts() = runBlocking {
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.FAVOURITES, "Favourites", account))

        f.await("the server's favourites") { vm.shown() == listOf("t1", "t2") }
        assertTrue("hearts on the rows of a Jellyfin account", vm.stack.value.last().hearts)
        assertFalse(vm.stack.value.last().isLoading || vm.stack.value.last().failed)

        // The page's own read of the mirror must be over: a tap during it can be overwritten by what it read (docs/favourites.md §3)
        f.await("the mirror was read") {
            runBlocking { provider.favorites!!.isLoaded() && provider.favorites!!.likedIds.first().size == 2 }
        }
        provider.favorites!!.set(track("t9"), true)
        f.await("a new favourite is first") { vm.shown() == listOf("t9", "t1", "t2") }

        provider.favorites!!.set(track("t1"), false)
        f.await("an unfavourite leaves the page") { vm.shown() == listOf("t9", "t2") }
        assertEquals(listOf("t9", "t2"), tracks)
    }

    @Test
    fun anUnreachableServerLeavesNoPageOfNothing() = runBlocking {
        down = true
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.FAVOURITES, "Favourites", account))

        f.await("failed, not empty") { vm.stack.value.last().failed }
        assertEquals(null, vm.shown())
    }
}
