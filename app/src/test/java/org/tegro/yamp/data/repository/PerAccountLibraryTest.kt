package org.tegro.yamp.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.network.YandexClientsImpl
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository

/**
 * Phase 2a step 4 (docs/phase-2a-accounts.md §4): likes and playlists are kept per account. A change of account
 * shows the other account's without dropping or reloading anything, and a call made for one account goes out
 * with that account's token whatever account the screens show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PerAccountLibraryTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val first = UserAccount(uid = "101", login = "first", displayName = "First", token = "token-first")
    private val second = UserAccount(uid = "202", login = "second", displayName = "Second", token = "token-second")

    /** Each request as the server saw it: "GET /users/101/likes/tracks · token-first". */
    private val requests = java.util.concurrent.CopyOnWriteArrayList<String>()

    private val server = Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val token = request.header("Authorization")?.removePrefix("OAuth ")
        requests += "${request.method} $path · $token"
        val owner = listOf(first, second).firstOrNull { path.startsWith("/users/${it.uid}/") }
        when {
            owner != null && owner.token != token -> respond(chain, 401, """{"error":{"name":"wrong-token"}}""")
            path == "/users/101/likes/tracks" && emptyAnswer ->
                respond(chain, 200, """{"result":{"library":{"uid":0,"revision":1,"tracks":[]}}}""")
            path == "/users/101/likes/tracks" -> respond(chain, 200, likes("1", "First liked"))
            path == "/users/202/likes/tracks" -> respond(chain, 200, likes("2", "Second liked"))
            path.endsWith("/likes/tracks/add-multiple") -> respond(chain, 200, """{"result":{"revision":2}}""")
            path.endsWith("/likes/tracks/remove") -> respond(chain, 200, """{"result":{"revision":3}}""")
            path.endsWith("/dislikes/tracks/add-multiple") -> respond(chain, 200, """{"result":{"revision":4}}""")
            path.endsWith("/dislikes/tracks/remove") -> respond(chain, 200, """{"result":{"revision":5}}""")
            path == "/users/101/playlists/list" -> respond(chain, 200, playlists("11", "First's playlist"))
            path == "/users/202/playlists/list" -> respond(chain, 200, playlists("22", "Second's playlist"))
            path == "/search" -> {
                val id = if (token == first.token) "1" else "2"
                respond(chain, 200, """{"result":{"tracks":{"results":[{"id":"$id","title":"Track $id"}]}}}""")
            }
            else -> respond(chain, 404, """{"error":{"name":"not-found"}}""")
        }
    }

    /** The service answers "no likes" (and the fallback "Liked" playlist is not found): a failure that looks like an empty list. */
    private var emptyAnswer = false

    private fun likes(id: String, title: String) =
        """{"result":{"library":{"uid":0,"revision":1,"tracks":[{"id":"$id","track":{"id":"$id","title":"$title"}}]}}}"""

    private fun playlists(kind: String, title: String) =
        """{"result":[{"kind":$kind,"title":"$title","trackCount":0,"revision":1}]}"""

    private fun respond(chain: Interceptor.Chain, code: Int, body: String): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private val auth = FakeAuthRepository(first).apply { saveOrUpdateAccount(second) }

    /** The real per-account clients over a shared client whose own interceptor sends no token. */
    private val clients = YandexClientsImpl(
        OkHttpClient.Builder().addInterceptor(server).build(),
        json,
        auth,
        context
    )
    private val cache = PlaylistCacheManager(context, json)
    private val library = LibraryRepository(clients, auth, cache)
    private val playlists = UserPlaylistsRepository(clients, auth, library, cache)

    @org.junit.Before
    fun startClean() = runBlocking {
        // The cache database outlives a test: what an earlier test saved would make a sync "unchanged"
        listOf(first, second).forEach { cache.clearUserCache(it.accountId().value) }
    }

    @Test
    fun bothLibrariesAreAvailableWithoutAskingTheServerAgain() = runBlocking {
        assertTrue(library.syncLikes(first.accountId()))
        assertTrue(library.syncLikes(second.accountId()))
        assertEquals(setOf("2"), library.likedIdsOf(second.accountId()))

        val asked = requests.size
        library.loadCached(first.accountId())
        assertEquals(setOf("1"), library.likedIdsOf(first.accountId()))
        assertEquals(asked, requests.size)
    }

    @Test
    fun aSyncForAnotherAccountUsesItsTokenAndLeavesTheShownLikesAlone() = runBlocking {
        library.syncLikes(first.accountId())

        assertTrue(library.syncLikes(second.accountId()))

        assertTrue(requests.contains("GET /users/202/likes/tracks · token-second"))
        assertEquals(setOf("1"), library.likedIdsOf(first.accountId()))
        assertEquals(setOf("2"), library.likedIdsOf(second.accountId()))
    }

    @Test
    fun aLikeForAnotherAccountGoesToThatAccountOnly() = runBlocking {
        library.syncLikes(first.accountId())
        library.syncLikes(second.accountId())

        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        library.setLiked(TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive("9")), true, second.accountId()) { done.complete(it) }
        assertTrue(done.await())

        assertTrue(requests.contains("POST /users/202/likes/tracks/add-multiple · token-second"))
        assertTrue(requests.none { it.startsWith("POST /users/101/") })
        assertEquals(setOf("1"), library.likedIdsOf(first.accountId()))
        assertEquals(setOf("9", "2"), library.likedIdsOf(second.accountId()))
    }

    @Test
    fun undoingADislikeOfALikedTrackTakesItOffTheDislikesAndLikesItAgain() = runBlocking {
        library.syncLikes(first.accountId())
        val track = TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive("1"))

        val wasLiked = library.dislike(track, first.accountId())
        assertTrue(wasLiked)
        assertEquals(emptySet<String>(), library.likedIdsOf(first.accountId()))

        library.undoDislike(track, wasLiked, first.accountId())
        assertEquals("liked again at once", setOf("1"), library.likedIdsOf(first.accountId()))
        // The server calls go out in order: the dislike first, its removal after
        val deadline = System.currentTimeMillis() + 5_000
        while (requests.none { it.startsWith("POST /users/101/dislikes/tracks/remove") } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val dislike = requests.indexOfFirst { it.startsWith("POST /users/101/dislikes/tracks/add-multiple") }
        val removal = requests.indexOfFirst { it.startsWith("POST /users/101/dislikes/tracks/remove") }
        assertTrue("the dislike went out", dislike >= 0)
        assertTrue("and was taken back after it: $requests", removal > dislike)
    }

    @Test
    fun eachAccountKeepsItsOwnPlaylists() = runBlocking {
        assertTrue(playlists.refresh(first.accountId()))
        assertTrue(playlists.refresh(second.accountId()))
        assertEquals(listOf("22"), playlists.playlistsFor(second.accountId()).map { it.kindString })

        val asked = requests.size
        assertEquals(listOf("11"), playlists.playlistsFor(first.accountId()).map { it.kindString })
        assertEquals(asked, requests.size)
        assertTrue(requests.contains("GET /users/202/playlists/list · token-second"))
    }

    @Test
    fun chartsAndTheirCachedListsStayWithTheRequestingLogin() = runBlocking {
        val a = first.accountId()
        val b = second.accountId()
        library.refreshCharts(b)
        assertTrue(requests.isNotEmpty() && requests.all { it.endsWith("token-second") })
        assertTrue(library.weeklyHits(a).value.isEmpty())
        assertEquals(listOf("2"), library.trendTracks(b).value.map { it.idString })
        library.refreshCharts(a)
        assertEquals(listOf("1"), cache.loadWeeklyHits(a).map { it.idString })
        assertEquals(listOf("2"), cache.loadWeeklyHits(b).map { it.idString })
        library.stopSync(a)
        assertEquals(listOf("2"), library.weeklyHits(b).value.map { it.idString })
    }

    /** The downloads' keep rule reads these likes: a failure must never be stored as "no likes" (docs/downloads.md, step 1). */
    @Test
    fun anEmptyLikesAnswerWhoseFallbackFailsIsAFailedSyncAndTheSavedLikesStay() = runBlocking {
        val id = first.accountId()
        assertTrue(library.syncLikes(id))
        assertEquals(setOf("1"), library.likedIdsOrNull(id))

        emptyAnswer = true
        val failure = runCatching { library.refreshLikes(id, 0L) }.exceptionOrNull()

        org.junit.Assert.assertNotNull("the sync failed", failure)
        assertEquals(listOf("1"), library.likedTracksOf(id).map { it.idString })
        assertEquals("nothing was stored over them", listOf("1"), cache.loadLikedIdsOrNull(id.value))
        assertEquals(setOf("1"), library.likedIdsOrNull(id))
    }

    @Test
    fun likesNeverSavedAreAnEmptyListNotAFailure() = runBlocking {
        assertEquals(emptySet<String>(), library.likedIdsOrNull(second.accountId()))
        assertEquals(emptyList<String>(), cache.loadLikedIdsOrNull(second.accountId().value))
    }
}
