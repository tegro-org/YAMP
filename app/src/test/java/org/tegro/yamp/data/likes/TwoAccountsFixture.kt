package org.tegro.yamp.data.likes

import org.tegro.yamp.data.network.StreamOffer
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.network.AccountTokenInterceptor
import org.tegro.yamp.data.network.TrackUrlResolver
import org.tegro.yamp.data.network.YandexClientsImpl
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.data.provider.jellyfin.cache.JellyfinDatabases
import org.tegro.yamp.data.provider.yandex.YandexStreamResolver
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.SearchRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.queue.TrackRef

/**
 * Two signed-in Yandex accounts — [a] the active one, [b] not; each is read by its own account — and two users on one Jellyfin server, over one fake
 * service that keeps each account's likes apart and notes every request with the token that made it (5a-5).
 */
class TwoAccountsFixture(prefix: String) {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    val a = UserAccount(uid = "301", login = "anna", displayName = "Anna", token = "token-a", hasPlus = true, plusCheckedAt = 1L)
    val b = UserAccount(uid = "302", login = "boris", displayName = "Boris", token = "token-b", hasPlus = true, plusCheckedAt = 1L)
    val idA: AccountId = a.accountId()
    val idB: AccountId = b.accountId()

    /** The liked ids on the service, per uid, newest first. */
    val liked = java.util.concurrent.ConcurrentHashMap<String, List<String>>(mapOf(a.uid to listOf("1"), b.uid to listOf("2")))
    private var revision = java.util.concurrent.atomic.AtomicInteger(1)

    /** "POST /users/302/likes/tracks/add-multiple · token-b" for every request. */
    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Tokens the service refuses with 451 (no Plus): every request of theirs. */
    val refused = java.util.concurrent.CopyOnWriteArraySet<String>()

    /** No network. */
    @Volatile
    var offline = false

    /** The network is lost after this many writes (POSTs) went through; null: never. */
    @Volatile
    var offlineAfterWrites: Int? = null
    private val writesSeen = java.util.concurrent.atomic.AtomicInteger()

    private val service = Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        // A Yandex token; a Jellyfin request names its user in the path (its client signs it after this fake)
        val token = request.header("Authorization")?.removePrefix("OAuth ")
        if (offline) throw java.io.IOException("offline")
        if (request.method == "POST") {
            val limit = offlineAfterWrites
            if (limit != null && writesSeen.incrementAndGet() > limit) throw java.io.IOException("offline after $limit writes")
        }
        requests += "${request.method} $path · $token"
        val uid = Regex("^/users/(\\d+)/").find(path)?.groupValues?.get(1)
        val owner = listOf(a, b).firstOrNull { it.uid == uid }
        fun formId() = (request.body as? FormBody)?.let { form ->
            (0 until form.size).firstOrNull { form.name(it).startsWith("track-id") }?.let { form.value(it) }
        }.orEmpty().substringBefore(':')
        val (code, body) = when {
            // As the real service: 451 for a refused account, but "users/me" answers it 403
            token in refused && path.startsWith("/users/me/") -> 403 to """{"error":{"name":"forbidden"}}"""
            token in refused -> 451 to """{"error":{"name":"unavailable-for-legal-reasons"}}"""
            owner != null && owner.token != token -> 401 to """{"error":{"name":"wrong-token"}}"""
            owner != null && path.endsWith("/likes/tracks") -> 200 to likes(owner.uid)
            owner != null && path.endsWith("/likes/tracks/add-multiple") -> {
                val id = formId()
                liked[owner.uid] = listOf(id) + liked[owner.uid].orEmpty().filter { it != id }
                200 to changed()
            }
            owner != null && path.endsWith("/likes/tracks/remove") -> {
                val id = formId()
                liked[owner.uid] = liked[owner.uid].orEmpty().filter { it != id }
                200 to changed()
            }
            owner != null && path.contains("/dislikes/tracks/") -> 200 to changed()
            // An account the server has not named yet (a provisional sign-in) is named 303
            path == "/account/status" -> 200 to """{"result":{"account":{"uid":303,"login":"named"},"plus":{"hasPlus":true}}}"""
            // Each account's own playlists: "Anna's list" is kind 3011, "Boris's list" kind 3021
            owner != null && path.endsWith("/playlists/list") ->
                200 to """{"result":[{"kind":${owner.uid}1,"title":"${owner.displayName}'s list","trackCount":0,"revision":1}]}"""
            // The catalogue as the account that asks sees it: the answer names the token (what the cache must not hand to another)
            path == "/albums/77/with-tracks" -> 200 to """{"result":{"id":77,"title":"Album of $token","volumes":[]}}"""
            path == "/artists/9/brief-info" ->
                200 to """{"result":{"artist":{"id":"9","name":"Artist of $token","counts":{"directAlbums":0,"alsoAlbums":0}}}}"""
            path.startsWith("/albums/") -> 200 to
                """{"result":{"id":5,"title":"Album","volumes":[[{"id":"50","title":"On the album","albums":[{"id":5}]}]]}}"""
            else -> 404 to """{"error":{"name":"not-found"}}"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }

    private fun likes(uid: String): String {
        val tracks = liked[uid].orEmpty().joinToString(",") { """{"id":"$it","track":{"id":"$it","title":"Liked $it"}}""" }
        return """{"result":{"library":{"uid":0,"revision":${revision.get()},"tracks":[$tracks]}}}"""
    }

    private fun changed() = """{"result":{"revision":${revision.incrementAndGet()}}}"""

    val auth = FakeAuthRepository(a).apply { allAccounts.value = listOf(a, b) }
    private val http = OkHttpClient.Builder().addInterceptor(AccountTokenInterceptor { null }).addInterceptor(service).build()
    val jellyfin = JellyfinAccountStore { context.getSharedPreferences("${prefix}_jellyfin", Context.MODE_PRIVATE) }
    val accountContext = AccountContext(auth, jellyfin = jellyfin)
    val clients = YandexClientsImpl(http, json, auth, context)
    val cache = PlaylistCacheManager(context, json)
    val library = newLibrary()
    val playlists = UserPlaylistsRepository(clients, library, cache)
    val catalog = CatalogRepository(clients)
    private val dispatchers = object : DispatcherProvider {
        override val main get() = Dispatchers.Unconfined
        override val io get() = Dispatchers.Unconfined
        override val default get() = Dispatchers.Unconfined
    }
    val jellyfinClients = JellyfinClients(OkHttpClient.Builder().addInterceptor(service).build(), jellyfin, context)
    val registry = ProviderRegistry(
        auth, YandexStreamResolver.Factory(NoLinks, dispatchers) { null }, library, playlists, SearchRepository(clients), catalog,
        jellyfin, jellyfinClients, JellyfinDatabases(context),
        org.tegro.yamp.data.player.SoundMode(kotlinx.coroutines.flow.flowOf(false), {}, { true })
    )

    /** A second repository over the same cache: the app after a restart. */
    fun newLibrary() = LibraryRepository(clients, auth, cache)

    val alex = JellyfinAccount(
        serverUrl = "http://10.0.2.2:8096", serverId = "${prefix}srv", serverName = "Home Media",
        userId = "alex", userName = "alex", token = "jf-alex", serverVersion = "12.4.0", serverVersionAt = System.currentTimeMillis()
    )
    val sam = alex.copy(userId = "sam", userName = "sam", token = "jf-sam")

    /** Signs both Jellyfin users in, alex first. */
    fun twoJellyfinUsers() {
        jellyfin.add(alex)
        jellyfin.add(sam)
    }

    /** The cache database and the preferences outlive a test. */
    suspend fun clean() {
        listOf(idA, idB).forEach { cache.clearUserCache(it.value) }
        jellyfin.accounts.value.forEach { jellyfin.remove(it.id) }
    }

    /** Both accounts' likes read. */
    suspend fun synced() {
        library.loadCachedAll()
        library.syncLikes(idA)
        library.syncLikes(idB)
        requests.clear()
    }

    fun track(id: String) = Track(TrackRef.yandex(id), "Track $id", emptyList(), album = null, durationMs = null, cover = null, explicit = false)

    fun writes() = requests.filter { it.startsWith("POST ") }

    /** The reactions go out on their own threads: waits for [done], a few seconds at most. */
    fun await(what: String = "", done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out $what; requests: $requests" }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    object NoLinks : TrackUrlResolver {
        override fun qualityOf(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = null
        override fun offeredOf(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): StreamOffer? = null
        override fun getResolvedUrl(trackId: String, account: AccountId?): String? = null
        override suspend fun getOrFetchUrl(trackId: String, account: AccountId?): String? = null
        override suspend fun resolveOrdinaryStream(trackId: String, account: AccountId?) = null
        override fun playableCopy(trackId: String, account: org.tegro.yamp.domain.account.AccountId?): java.io.File? = null
        override fun hasPlayableCopy(trackId: String, account: org.tegro.yamp.domain.account.AccountId?) = false
        override fun evictUrl(trackId: String, account: AccountId?) = Unit
        override fun preloadTracks(trackIds: List<String>, account: AccountId?) = Unit
        override fun clearCache() = Unit
    }
}
