package org.tegro.yamp.data.provider.yandex

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.SearchRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import java.io.IOException

/**
 * Opening a playlist of another user that a Yandex account liked (Phase 5b step 6b, docs/favourites.md §5): its tracks are read by
 * `owner:kind`, cached under `owner:kind` so that an own playlist of the same number never meets them, and it is not the account's
 * to edit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class YandexLikedPlaylistTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val context: android.content.Context = ApplicationProvider.getApplicationContext()
    private val me = UserAccount(uid = "301", login = "anna", token = "token-a", hasPlus = true, plusCheckedAt = 1L)
    private val account = me.accountId()

    /** The service: the account's own playlist 1003 holds tracks 1-2, Boris's (999) playlist 1003, the same number, holds 7-9. */
    private inner class Server {
        val requests = mutableListOf<String>()
        var down = false
        var gone = false

        /** The revision of Boris's playlist; the account's own is 4. */
        var foreignRevision = 2

        val interceptor = Interceptor { chain ->
            val path = chain.request().url.encodedPath
            if (down) throw IOException("no route")
            requests += path
            val answer = when {
                path == "/users/301/playlists/list" -> 200 to """{"result":[{"uid":301,"kind":1003,"title":"Mine","trackCount":2,"revision":4}]}"""
                path == "/users/301/playlists/1003" -> 200 to playlist(301, 4, listOf("1", "2"))
                path == "/users/999/playlists/1003" -> if (gone) 404 to """{"error":{"name":"not-found"}}""" else 200 to playlist(999, foreignRevision, listOf("7", "8", "9"))
                else -> 404 to """{"error":{"name":"not-found"}}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(answer.first).message("x")
                .body(answer.second.toResponseBody("application/json".toMediaType())).build()
        }

        private fun playlist(owner: Int, revision: Int, ids: List<String>) =
            """{"result":{"uid":$owner,"kind":1003,"title":"List","trackCount":${ids.size},"revision":$revision,"tracks":[${
                ids.joinToString(",") { """{"id":"$it","track":{"id":"$it","title":"Song $it"}}""" }
            }]}}"""
    }

    private val server = Server()
    private val api: YandexMusicApi = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(OkHttpClient.Builder().addInterceptor(server.interceptor).build())
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    private val auth = FakeAuthRepository(me)
    private val clients = FixedYandexClients(api)
    private val cache = PlaylistCacheManager(context, json)
    private val library = LibraryRepository(clients, auth, cache)
    private val playlists = UserPlaylistsRepository(clients, auth, library, cache)

    private val provider = YandexProvider(account, NoStreams, library, playlists, SearchRepository(clients), CatalogRepository(clients))
    private val libraryOf get() = provider.library!!

    private val own = MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "301:1003")
    private val liked = MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "999:1003")

    @Before
    fun setUp() {
        clean()
        // The session keeps the account's own list loaded; the requests of this test start after that
        runBlocking { playlists.refresh(account) }
        server.requests.clear()
    }

    @After
    fun tearDown() = clean()

    private fun clean() {
        runBlocking { cache.clearUserCache(account.value) }
    }

    private fun ids(outcome: Outcome<List<Track>>) = (outcome as Outcome.Ok).value.map { it.ref.id }

    @Test
    fun aLikedPlaylistIsReadByItsOwnerAndKindAndNotLookedForInTheOwnList() = runBlocking {
        assertEquals(listOf("7", "8", "9"), ids(libraryOf.playlistTracks(liked)))
        assertEquals(listOf("/users/999/playlists/1003"), server.requests)
    }

    @Test
    fun anOwnPlaylistAndALikedOneWithTheSameNumberDoNotCollideInTheCache() = runBlocking {
        // Each read once online, then the link goes: both open from the cache, each its own tracks
        assertEquals(listOf("7", "8", "9"), ids(libraryOf.playlistTracks(liked)))
        assertEquals(listOf("1", "2"), ids(libraryOf.playlistTracks(own)))
        server.down = true
        assertEquals("the own playlist, by its list's revision", listOf("1", "2"), ids(libraryOf.playlistTracks(own)))
        assertEquals("the liked one, the copy saved last", listOf("7", "8", "9"), ids(libraryOf.playlistTracks(liked)))

        // The other way round: the liked list saved after the own one must not have replaced it
        server.down = false
        server.foreignRevision = 3
        assertEquals(listOf("7", "8", "9"), ids(libraryOf.playlistTracks(liked)))
        server.down = true
        assertEquals(listOf("1", "2"), ids(libraryOf.playlistTracks(own)))
    }

    @Test
    fun theCacheKeysAreTheBareKindForTheOwnAndOwnerColonKindForALikedOne() = runBlocking {
        libraryOf.playlistTracks(liked)
        libraryOf.playlistTracks(own)
        assertEquals(listOf("7", "8", "9"), cache.loadLastPlaylistTracks(account.value, "999:1003").map { it.idString })
        assertEquals(listOf("1", "2"), cache.loadLastPlaylistTracks(account.value, "1003").map { it.idString })
    }

    @Test
    fun aLikedPlaylistTheOwnerChangedIsReadAgainAndTheNewRevisionIsKept() = runBlocking {
        libraryOf.playlistTracks(liked)
        server.foreignRevision = 5
        libraryOf.playlistTracks(liked)
        assertEquals("999:1003 at revision 5", listOf("7", "8", "9"), cache.loadPlaylistTracks(account.value, "999:1003", 5).map { it.idString })
        assertTrue("nothing is held for the old revision", cache.loadPlaylistTracks(account.value, "999:1003", 2).isEmpty())
    }

    @Test
    fun aLikedPlaylistNeverSavedFailsOfflineAndIsNotFoundWhenItsOwnerRemovedIt() = runBlocking {
        server.down = true
        assertEquals(Outcome.Err(ProviderError.Network), libraryOf.playlistTracks(liked))
        server.down = false
        server.gone = true
        assertEquals(Outcome.Err(ProviderError.NotFound), libraryOf.playlistTracks(liked))
    }

    @Test
    fun aLikedPlaylistIsRefreshedForADownloadByOwnerAndKindToo() = runBlocking {
        assertEquals(listOf("7", "8", "9"), ids(libraryOf.playlistTracksFresh(liked)))
        assertEquals("the account's list is not asked", listOf("/users/999/playlists/1003"), server.requests)

        server.requests.clear()
        assertEquals("an own playlist is still found in the account's list", listOf("1", "2"), ids(libraryOf.playlistTracksFresh(own)))
        assertEquals(listOf("/users/301/playlists/list", "/users/301/playlists/1003"), server.requests)

        server.gone = true
        assertEquals(Outcome.Err(ProviderError.NotFound), libraryOf.playlistTracksFresh(liked))
    }

    @Test
    fun aLikedPlaylistIsNotTheAccountsToEditButItsOwnAre() {
        val edit = provider.playlistEdit
        assertFalse(edit.canEdit(liked))
        assertTrue(edit.canEdit(own))
        assertTrue("a ref cached before the owner was stored is an own one", edit.canEdit(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "1003")))
        assertTrue("the capability itself is unchanged", edit.supports.isNotEmpty())
    }

    @Test
    fun anEditOfALikedPlaylistChangesNothingOnTheService() = runBlocking {
        val outcome = provider.playlistEdit.rename(liked, "Mine now")
        assertEquals(Outcome.Err(ProviderError.NotFound), outcome)
        assertTrue("no write was sent", server.requests.none { it.contains("rename") })
    }

    private object NoStreams : StreamResolver {
        override fun cached(track: TrackRef): ResolvedStream? = null
        override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
        override fun invalidate(track: TrackRef) = Unit
    }
}
