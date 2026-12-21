package org.tegro.yamp.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.network.AuthInterceptor
import org.tegro.yamp.data.network.YandexClientsImpl
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository

/**
 * Phase 2a step 4 (docs/phase-2a-accounts.md §4), Phase 11 step 3: likes and playlists are kept per account. Which account
 * is the active one changes nothing of them, and a call made for one account goes out with that account's token.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PerAccountLibraryTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val first = UserAccount(uid = "101", login = "first", displayName = "First", token = "token-first")
    private val second = UserAccount(uid = "202", login = "second", displayName = "Second", token = "token-second")

    /** Each request as the server saw it: "GET /users/101/likes/tracks · token-first". */
    private val requests = mutableListOf<String>()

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

    private val auth = TwoAccounts(first, second)
    private val accountContext = AccountContext(auth)

    /** The real per-account clients over a shared client whose own interceptor sends no token. */
    private val clients = YandexClientsImpl(
        OkHttpClient.Builder().addInterceptor(AuthInterceptor { null }).addInterceptor(server).build(),
        json,
        auth,
        accountContext,
        context
    )
    private val cache = PlaylistCacheManager(context, json)
    private val library = LibraryRepository(clients, auth, cache)
    private val playlists = UserPlaylistsRepository(clients, library, cache)

    @org.junit.Before
    fun startClean() = runBlocking {
        // The cache database outlives a test: what an earlier test saved would make a sync "unchanged"
        listOf(first, second).forEach { cache.clearUserCache(it.accountId().value) }
    }

    /** Which account is the active one decides nothing here: every call below names its own. */
    private fun makeActive(account: UserAccount) {
        auth.switchAccount(account.uid)
    }

    @Test
    fun switchingTheActiveAccountChangesNothingAndAsksNothing() = runBlocking {
        assertTrue(library.syncLikes(first.accountId()))
        assertTrue(library.syncLikes(second.accountId()))
        assertEquals(setOf("1"), library.heldLikedIds(first.accountId()))
        assertEquals(setOf("2"), library.heldLikedIds(second.accountId()))

        val asked = requests.size
        makeActive(second)
        makeActive(first)
        assertEquals(setOf("1"), library.heldLikedIds(first.accountId()))
        assertEquals(setOf("2"), library.heldLikedIds(second.accountId()))
        assertEquals("a switch of the active account asks nothing", asked, requests.size)
    }

    @Test
    fun aSyncForAnAccountUsesItsTokenAndLeavesTheOthersAlone() = runBlocking {
        library.syncLikes(first.accountId())

        assertTrue(library.syncLikes(second.accountId()))

        assertTrue(requests.contains("GET /users/202/likes/tracks · token-second"))
        assertEquals(setOf("1"), library.heldLikedIds(first.accountId()))
        assertEquals(setOf("2"), library.heldLikedIds(second.accountId()))
    }

    @Test
    fun aLikeForAnAccountGoesToThatAccountOnly() = runBlocking {
        library.syncLikes(first.accountId())
        library.syncLikes(second.accountId())

        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        library.setLiked(TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive("9")), true, second.accountId()) { done.complete(it) }
        assertTrue(done.await())

        assertTrue(requests.contains("POST /users/202/likes/tracks/add-multiple · token-second"))
        assertTrue(requests.none { it.startsWith("POST /users/101/") })
        assertEquals(setOf("1"), library.heldLikedIds(first.accountId()))
        assertEquals(setOf("9", "2"), library.heldLikedIds(second.accountId()))
    }

    @Test
    fun undoingADislikeOfALikedTrackTakesItOffTheDislikesAndLikesItAgain() = runBlocking {
        library.syncLikes(first.accountId())
        val track = TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive("1"))

        val wasLiked = library.dislike(track, first.accountId())
        assertTrue(wasLiked)
        assertEquals(emptySet<String>(), library.heldLikedIds(first.accountId()))

        library.undoDislike(track, wasLiked, first.accountId())
        assertEquals("liked again at once", setOf("1"), library.heldLikedIds(first.accountId()))
        // The server calls go out in order: the dislike first, its removal after
        val deadline = System.currentTimeMillis() + 5_000
        while (requests.none { it.startsWith("POST /users/101/dislikes/tracks/remove") } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val dislike = requests.indexOfFirst { it.startsWith("POST /users/101/dislikes/tracks/add-multiple") }
        val removal = requests.indexOfFirst { it.startsWith("POST /users/101/dislikes/tracks/remove") }
        assertTrue("the dislike went out", dislike >= 0)
        assertTrue("and was taken back after it: $requests", removal > dislike)
    }

    @Test
    fun eachAccountKeepsItsOwnPlaylistsWhicheverIsActive() = runBlocking {
        assertTrue(playlists.refresh(first.accountId()))
        assertTrue(playlists.refresh(second.accountId()))
        assertEquals(listOf("22"), playlists.playlistsFor(second.accountId()).map { it.kindString })
        assertEquals(listOf("11"), playlists.playlistsFor(first.accountId()).map { it.kindString })

        val asked = requests.size
        makeActive(second)
        makeActive(first)
        assertEquals(listOf("11"), playlists.playlistsFlow(first.accountId()).first().map { it.kindString })
        assertEquals(listOf("22"), playlists.playlistsFlow(second.accountId()).first().map { it.kindString })
        assertEquals(asked, requests.size)
        assertTrue(requests.contains("GET /users/202/playlists/list · token-second"))
    }

    @Test
    fun theSameRefreshRuleHoldsForEveryAccount() = runBlocking {
        var clock = 1_000_000L
        playlists.now = { clock }
        val ids = listOf(first.accountId(), second.accountId())
        fun listRequests() = requests.count { it.contains("/playlists/list") }

        // Neither account has been read: each read asks once; a second read within the window asks nothing
        ids.forEach { playlists.playlistsForRead(it) }
        ids.forEach { playlists.playlistsForRead(it) }
        assertEquals(2, listRequests())

        // Whichever account is active, an old read asks again
        makeActive(second)
        clock += 60_000L
        ids.forEach { playlists.playlistsForRead(it) }
        assertEquals(4, listRequests())
    }

    /** Two signed-in accounts; [switchAccount] changes which one is the active one, nothing else. */
    private class TwoAccounts(vararg accounts: UserAccount) : AuthRepository {
        override val allAccounts = MutableStateFlow(accounts.toList())
        override val activeAccount = MutableStateFlow<UserAccount?>(accounts.first())
        override fun getActiveAccount() = activeAccount.value
        override fun getAllAccounts() = allAccounts.value
        override fun getToken() = activeAccount.value?.token
        override fun isAuthorized() = flowOf(true)
        override fun saveToken(token: String) = Unit
        override fun clearToken() = Unit
        override fun saveOrUpdateAccount(account: UserAccount) = Unit
        override fun switchAccount(uid: String): Boolean {
            activeAccount.value = allAccounts.value.firstOrNull { it.uid == uid } ?: return false
            return true
        }
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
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
