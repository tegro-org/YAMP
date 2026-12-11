package org.tegro.yamp.data.provider.jellyfin

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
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
import org.tegro.yamp.data.favourites.ProviderTrackHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.jellyfin.JellyfinApiFactory
import org.tegro.yamp.provider.jellyfin.JellyfinClientInfo
import org.tegro.yamp.provider.jellyfin.JellyfinFavourites
import org.tegro.yamp.provider.jellyfin.JellyfinLibrary
import org.tegro.yamp.provider.jellyfin.JellyfinListCache
import org.tegro.yamp.provider.jellyfin.JellyfinMappers
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import java.io.IOException

/**
 * A Jellyfin account's favourites in the app (docs/favourites.md §2–§4): the real client against a fake server, the real mirror and
 * queue. The heart is instant, a lost link keeps the change (no revert) and a flush sends it, a refusal puts the heart back and is
 * said once, an old or unreadable server version shows no hearts and is never written to, and the capability reaches the rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JellyfinFavoritesTest {
    private val account = AccountId.jellyfin("srv", "alex")
    private val refs = JellyfinRefs("srv")
    private val info = JellyfinClientInfo(client = "YAMP", device = "Phone", deviceId = "dev-1", version = "0.5.0")

    private lateinit var db: CacheDatabase
    private lateinit var store: FavouriteStore
    private val syncs = FavouriteSyncs()
    private val refusals = mutableListOf<ProviderError>()

    /** The user's favourites on the server; [down] loses the connection, [status] answers a write with that HTTP status. */
    private class Server {
        val requests = mutableListOf<String>()
        val tracks = mutableListOf("t1", "t2")
        val albums = mutableListOf("al1")
        var down = false
        var status: Int? = null

        val interceptor = Interceptor { chain ->
            val request = chain.request()
            if (down) throw IOException("no route")
            val path = request.url.encodedPath
            if (request.method != "GET") {
                requests += "${request.method} $path ${request.url.query.orEmpty()}".trim()
                status?.let { return@Interceptor respond(request, it, "") }
                val id = path.substringAfterLast('/')
                val list = if (id.startsWith("al")) albums else tracks
                list.remove(id)
                if (request.method == "POST") list.add(0, id)
                return@Interceptor respond(request, 200, """{"IsFavorite":${request.method == "POST"}}""")
            }
            requests += "GET $path"
            when (request.url.queryParameter("IncludeItemTypes")) {
                "Audio" -> list(request, tracks, "Audio")
                "MusicAlbum" -> list(request, albums, "MusicAlbum")
                else -> list(request, emptyList(), "Playlist")
            }
        }

        private fun list(request: Request, ids: List<String>, type: String): Response {
            val items = ids.joinToString(",") { """{"Id":"$it","Name":"Name $it","Type":"$type","UserData":{"IsFavorite":true}}""" }
            return respond(request, 200, """{"Items":[$items],"TotalRecordCount":${ids.size},"StartIndex":0}""")
        }

        private fun respond(request: Request, code: Int, body: String) = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }

    private val server = Server()
    private var version: String? = "12.4.0"
    private lateinit var lib: JellyfinLibrary
    private lateinit var favorites: JellyfinFavorites

    private val noCache = object : JellyfinListCache {
        override suspend fun get(key: String): String? = null
        override suspend fun put(key: String, json: String) {}
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CacheDatabase::class.java).allowMainThreadQueries().build()
        store = FavouriteStore(db.favourites())
        val api = JellyfinApiFactory.create(OkHttpClient.Builder().addInterceptor(server.interceptor).build(), "http://10.0.2.2:8096", info) { null }
        lib = JellyfinLibrary(api, "user", JellyfinMappers(refs, "http://10.0.2.2:8096/"), noCache)
        favorites = JellyfinFavorites(account, JellyfinFavourites(lib) { version }, store, syncs, Dispatchers.Unconfined)
    }

    @After
    fun close() = db.close()

    private fun track(id: String) = Track(refs.track(id), "Name $id", emptyList(), null, null, null, false)
    private fun ref(kind: String, id: String) = refs.ref(kind, id)
    private fun shown(kind: FavKind = FavKind.TRACK) = runBlocking { favorites.favouriteIds(kind).first() }
    private fun likedIds() = runBlocking { favorites.likedIds.first() }
    /** What the screens' snackbar hears: the shared channel of refusals, collected as it is sent. */
    private fun listening(into: MutableList<ProviderError>) = CoroutineScope(Dispatchers.Unconfined).launch { syncs.refusals.collect { into += it } }

    private fun writes() = server.requests.filter { !it.startsWith("GET") }

    @Test
    fun aHeartIsInstantAndGoesToTheServerWithTheUserInTheQuery() = runBlocking {
        assertEquals(Outcome.Ok(Unit), favorites.set(track("t9"), true))

        assertEquals(setOf(refs.track("t9")), likedIds())
        assertEquals(listOf("POST /UserFavoriteItems/t9 userId=user"), writes())
        assertEquals(listOf("t9"), store.mirrored(account.value, FavKind.TRACK).map { it.id })
        assertTrue(store.pending(account.value).isEmpty())
        assertEquals("the account's changes ticked, so open pages reload", 1, lib.changes.value)

        assertEquals(Outcome.Ok(Unit), favorites.set(track("t9"), false))
        assertEquals(emptySet<TrackRef>(), likedIds())
        assertEquals("DELETE /UserFavoriteItems/t9 userId=user", writes().last())
        assertEquals(2, lib.changes.value)
    }

    @Test
    fun anAlbumArtistOrPlaylistHeartGoesThroughTheSameQueue() = runBlocking {
        assertEquals(Outcome.Ok(Unit), favorites.set(ref("album", "al9"), FavKind.ALBUM, true))
        assertEquals(setOf(ref("album", "al9")), shown(FavKind.ALBUM))
        assertEquals(listOf("POST /UserFavoriteItems/al9 userId=user"), writes())
    }

    @Test
    fun withoutALinkTheHeartStandsAndIsSentLaterInOrderWithNoRevertOrMessage() = runBlocking {
        server.down = true
        assertEquals(Outcome.Ok(Unit), favorites.set(track("t7"), true))
        assertEquals(Outcome.Ok(Unit), favorites.set(track("t8"), true))
        assertEquals(Outcome.Ok(Unit), favorites.set(track("t7"), false))

        assertEquals("both hearts show what was asked", setOf(refs.track("t8")), likedIds())
        assertEquals(listOf("LIKE t8", "UNLIKE t7"), store.pending(account.value).map { "${it.wanted} ${it.item.id}" })
        assertEquals("nothing went through, nothing ticked", 0, lib.changes.value)

        server.down = false
        assertTrue(favorites.sync.flush())
        assertEquals(listOf("POST /UserFavoriteItems/t8 userId=user", "DELETE /UserFavoriteItems/t7 userId=user"), writes())
        assertTrue(store.pending(account.value).isEmpty())
        assertEquals(setOf(refs.track("t8")), likedIds())
        assertEquals(1, lib.changes.value)
    }

    @Test
    fun aRefusalPutsTheHeartBackAndIsSaidOnceThroughTheSharedChannel() = runBlocking {
        val said = mutableListOf<ProviderError>()
        val job = listening(said)
        server.status = 403
        val answer = favorites.set(track("t9"), true)

        assertEquals(Outcome.Err(ProviderError.Forbidden), answer)
        assertEquals("the heart is back", emptySet<TrackRef>(), likedIds())
        assertTrue(store.pending(account.value).isEmpty())
        assertTrue(store.mirrored(account.value, FavKind.TRACK).isEmpty())
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden), said)
        assertEquals(0, lib.changes.value)

        server.status = 404
        assertEquals(Outcome.Err(ProviderError.Unsupported(FavKind.TRACK)), favorites.set(track("t9"), true))
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden, ProviderError.Unsupported(FavKind.TRACK)), said)
        job.cancel()
    }

    @Test
    fun aQueuedChangeTheServerRefusesOnFlushIsDroppedRevertedAndSaid() = runBlocking {
        val said = mutableListOf<ProviderError>()
        val job = listening(said)
        server.down = true
        favorites.set(track("t9"), true)
        server.down = false
        server.status = 403

        favorites.sync.flush()

        assertEquals(emptySet<TrackRef>(), likedIds())
        assertTrue(store.pending(account.value).isEmpty())
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden), said)
        job.cancel()
    }

    // --- the version gate ---

    @Test
    fun anOldOrUnreadableServerShowsNoHeartsAndIsNeverWrittenTo() = runBlocking {
        val said = mutableListOf<ProviderError>()
        val job = listening(said)
        for (old in listOf("10.7.7", null, "")) {
            version = old
            assertEquals(emptySet<FavKind>(), favorites.supports)
            assertEquals(FavUnavailableReason.SERVER_VERSION, favorites.unavailableReason)
            assertFalse(hearts(favorites).canHeart(track("t1"), account))

            assertEquals(Outcome.Err(ProviderError.Unsupported(FavKind.TRACK)), favorites.set(track("t1"), true))
            assertEquals("the heart came back", emptySet<TrackRef>(), likedIds())
        }
        assertTrue("not one write request", writes().isEmpty())
        assertEquals(3, said.size)
        job.cancel()
    }

    @Test
    fun aSupportedServerShowsTheHeartsByCapability() {
        for (v in listOf("10.8.13", "10.9.0", "12.4.0")) {
            version = v
            assertEquals(v, FavKind.entries.toSet(), favorites.supports)
            assertTrue(v, hearts(favorites).canHeart(track("t1")))
            assertTrue(v, hearts(favorites).canHeart(track("t1"), account))
            assertTrue(v, hearts(favorites).canHeartIn(account))
        }
    }

    @Test
    fun a10_8ServerIsWrittenToByItsOneRoute() = runBlocking {
        version = "10.8.13"
        favorites.set(track("t9"), true)
        assertEquals(listOf("POST /Users/user/FavoriteItems/t9"), writes())
    }

    /** A provider whose only capability is this account's favourites, in the registry the rows ask. */
    private fun hearts(fav: Favorites) = ProviderTrackHearts(
        favoritesOf = { if (it == account) fav else null },
        contextAccount = { null },
        accountOfRef = { if (it.providerType == "jellyfin") account else null }
    )

    // --- the mirror and the page's tracks ---

    @Test
    fun theMirrorIsReadFromTheServerAndTheFavouritesPageFollowsTheHearts() = runBlocking {
        assertFalse(favorites.isLoaded())

        assertEquals(Outcome.Ok(true), favorites.refresh(0L))
        assertTrue(favorites.isLoaded())
        assertEquals(setOf(refs.track("t1"), refs.track("t2")), likedIds())
        assertEquals(listOf("t1", "t2"), favorites.likedTracks.first().map { it.ref.id })

        favorites.set(track("t9"), true)
        assertEquals("a new favourite is first", listOf("t9", "t1", "t2"), favorites.likedTracks.first().map { it.ref.id })
        favorites.set(track("t1"), false)
        assertEquals(listOf("t9", "t2"), favorites.likedTracks.first().map { it.ref.id })

        // Within the age nothing is asked again
        server.requests.clear()
        assertEquals(Outcome.Ok(false), favorites.refresh(60_000L))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun aReadThatFailsLeavesTheMirrorUnreadNotEmpty() = runBlocking {
        server.down = true
        val read = favorites.refresh(0L)

        assertEquals(ProviderError.Network, (read as Outcome.Err).error)
        assertFalse("never read from the server: the keep rule must not take it for 'no favourites'", favorites.isLoaded())
    }

    @Test
    fun everyKindIsReadIntoTheMirrorByTheTriggers() = runBlocking {
        syncs.refreshAll()

        assertEquals(setOf(ref("album", "al1")), shown(FavKind.ALBUM))
        assertEquals(2, shown(FavKind.TRACK).size)
        assertTrue(store.isLoaded(account.value, FavKind.ALBUM))
        assertTrue(store.isLoaded(account.value, FavKind.PLAYLIST))

        // Only what an offline start missed is read when the link comes back
        server.requests.clear()
        syncs.refreshAll(onlyUnloaded = true)
        assertTrue(server.requests.none { it.startsWith("GET") })
    }

    @Test
    fun aQueuedChangeSurvivesARefreshThatReadsTheServerBeforeItWent() = runBlocking {
        server.down = true
        favorites.set(track("t9"), true)
        server.down = false
        // refresh flushes first, then reads: the like is on the server and in the mirror
        favorites.refresh(0L)
        assertEquals(listOf("POST /UserFavoriteItems/t9 userId=user"), writes())
        assertTrue(refs.track("t9") in likedIds())
    }
}
