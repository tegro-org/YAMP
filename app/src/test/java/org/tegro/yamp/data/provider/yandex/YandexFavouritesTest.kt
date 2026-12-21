package org.tegro.yamp.data.provider.yandex

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.favourites.ProviderItemHearts
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.SearchRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.data.provider.yandex.repository.YandexFavouriteItems
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import java.io.IOException
import java.net.URLDecoder

/**
 * A Yandex account's albums, artists and playlists as favourites (docs/favourites.md §5, Phase 5b step 5): the calls and their
 * payloads, the heart that is instant and revert on a refusal, the offline queue and its flush, the mirror read, the liked lists as
 * pages, the rule for one's own playlists, a Plus-less account, and the Yandex tracks that must not change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class YandexFavouritesTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val context: android.content.Context = ApplicationProvider.getApplicationContext()

    private val first = UserAccount(uid = "301", login = "anna", token = "token-a", hasPlus = true, plusCheckedAt = 1L)
    private val second = UserAccount(uid = "302", login = "boris", token = "token-b", hasPlus = true, plusCheckedAt = 1L)
    private val one = first.accountId()
    private val two = second.accountId()

    /** The service: each user's liked albums, artists, playlists and tracks, every request noted, a lost link and a refusing status. */
    private class Server {
        val requests = mutableListOf<String>()
        val albums = mutableMapOf("301" to mutableListOf("5", "6"), "302" to mutableListOf())
        val artists = mutableMapOf("301" to mutableListOf("11"), "302" to mutableListOf())
        val playlists = mutableMapOf("301" to mutableListOf("999:1003"), "302" to mutableListOf())
        val tracks = mutableMapOf("301" to mutableListOf("1"), "302" to mutableListOf())
        var down = false

        /** HTTP status the writes of albums, artists and playlists answer with, instead of the list change. */
        var writeStatus: Int? = null

        /** HTTP status the writes of tracks answer with. */
        var trackStatus: Int? = null

        /** The short album list names no album (an id missing from every entry), so the whole one is read. */
        var shortWithoutIds = false

        val interceptor = Interceptor { chain ->
            val request = chain.request()
            if (down) throw IOException("no route")
            val path = request.url.encodedPath
            val uid = Regex("^/users/(\\d+)/").find(path)?.groupValues?.get(1).orEmpty()
            val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }?.let { URLDecoder.decode(it, "UTF-8") }
            requests += listOfNotNull(request.method, path + request.url.query?.let { "?$it" }.orEmpty(), body).joinToString(" ")
            val answer = when {
                request.method == "GET" -> read(request, path, uid)
                path.contains("/likes/tracks/") -> change(tracks, path, uid, body, """{"result":{"revision":2}}""", trackStatus)
                path.contains("/dislikes/tracks/") -> 200 to """{"result":{"revision":3}}"""
                path.contains("/likes/") -> change(listOf(albums, artists, playlists).first { path.contains("/likes/${name(it)}/") }, path, uid, body, """{"result":"ok"}""", writeStatus)
                else -> 404 to """{"error":{"name":"not-found"}}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(answer.first).message("x")
                .body(answer.second.toResponseBody("application/json".toMediaType())).build()
        }

        private fun name(list: Map<String, MutableList<String>>) = when {
            list === albums -> "albums"
            list === artists -> "artists"
            else -> "playlists"
        }

        private fun change(list: MutableMap<String, MutableList<String>>, path: String, uid: String, body: String?, ok: String, status: Int?): Pair<Int, String> {
            status?.let { return it to """{"error":{"name":"refused"}}""" }
            val id = body.orEmpty().substringAfter('=')
            val mine = list.getOrPut(uid) { mutableListOf() }
            mine.remove(id)
            if (path.endsWith("add-multiple")) mine.add(0, id)
            return 200 to ok
        }

        private fun read(request: Request, path: String, uid: String): Pair<Int, String> = when {
            path.endsWith("/likes/albums") -> {
                val rich = request.url.queryParameter("rich") != "false"
                val entries = albums[uid].orEmpty().joinToString(",") { id ->
                    when {
                        rich -> """{"id":$id,"timestamp":"2026-11-01","album":{"id":$id,"title":"Album $id","year":2020,"artists":[{"id":1,"name":"Band"}]}}"""
                        shortWithoutIds -> """{"timestamp":"2026-11-01"}"""
                        else -> """{"id":$id,"timestamp":"2026-11-01"}"""
                    }
                }
                200 to """{"result":[$entries]}"""
            }
            path.endsWith("/likes/artists") ->
                200 to """{"result":[${artists[uid].orEmpty().joinToString(",") { """{"id":$it,"name":"Artist $it"}""" }}]}"""
            path.endsWith("/likes/playlists") -> {
                val entries = playlists[uid].orEmpty().map { ref ->
                    val (owner, kind) = ref.split(':')
                    """{"timestamp":"2026-11-01","playlist":{"uid":$owner,"kind":$kind,"title":"List $ref","trackCount":3,"revision":2}}"""
                }
                // An entry that names no playlist (the service's shape is not guaranteed) must not break the list
                val bare = if (uid == "301") listOf("""{"timestamp":"2026-11-02"}""") else emptyList()
                200 to """{"result":[${(entries + bare).joinToString(",")}]}"""
            }
            path.endsWith("/likes/tracks") ->
                200 to """{"result":{"library":{"uid":0,"revision":1,"tracks":[${tracks[uid].orEmpty().joinToString(",") { """{"id":"$it","track":{"id":"$it","title":"Liked $it"}}""" }}]}}}"""
            path.endsWith("/playlists/list") ->
                200 to """{"result":[{"uid":$uid,"kind":1003,"title":"Mine","trackCount":1,"revision":4},{"uid":$uid,"kind":3,"title":"Liked","trackCount":1,"revision":4}]}"""
            else -> 404 to """{"error":{"name":"not-found"}}"""
        }

        fun writes() = requests.filter { it.startsWith("POST") }
    }

    private val server = Server()
    private val api: YandexMusicApi = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(OkHttpClient.Builder().addInterceptor(server.interceptor).build())
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    private val auth = FakeAuthRepository(first).apply { allAccounts.value = listOf(first, second) }
    private val clients = FixedYandexClients(api)
    private val cache = PlaylistCacheManager(context, json)
    private val library = LibraryRepository(clients, auth, cache)
    private val playlists = UserPlaylistsRepository(clients, auth, library, cache)
    private val items = YandexFavouriteItems(clients, library)
    private lateinit var store: FavouriteStore
    private val syncs = FavouriteSyncs()
    private var plusMissing = false
    private val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()

    private fun provider(account: AccountId) = YandexProvider(
        account, NoStreams, library, playlists, SearchRepository(clients), CatalogRepository(clients),
        blockedByPlus = { plusMissing }, favouriteItems = items, favouriteStore = store, favouriteSyncs = syncs
    )

    private val providerOne by lazy { provider(one) }
    private val providerTwo by lazy { provider(two) }
    private val favorites get() = providerOne.favorites!!

    private fun album(id: String) = MediaRef(MediaRef.PROVIDER_YANDEX, "album", id)
    private fun artist(id: String) = MediaRef(MediaRef.PROVIDER_YANDEX, "artist", id)
    private fun playlist(owner: String, kind: String) = MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "$owner:$kind")

    private fun shown(kind: FavKind, of: org.tegro.yamp.domain.provider.Favorites = favorites) = runBlocking { of.favouriteIds(kind).first() }
    private fun mirrored(account: AccountId, kind: FavKind) = runBlocking { store.mirrored(account.value, kind) }
    private fun queued(account: AccountId) = runBlocking { store.pending(account.value).map { "${it.kind} ${it.item.id} ${it.wanted}" } }

    @Before
    fun setUp() {
        store = FavouriteStore(CacheDatabase.get(context).favourites())
        clean()
        CoroutineScope(Dispatchers.Unconfined).launch { syncs.refusals.collect { said += it } }
    }

    @After
    fun tearDown() = clean()

    private fun clean() = runBlocking {
        listOf(one, two).forEach { cache.clearUserCache(it.value) }
    }

    // region The calls and their payloads (kb/changes/favourites-5b.md, Step 5: verified API)

    @Test
    fun likesAndUnlikesAnAlbumWithTheDocumentedCall() = runBlocking {
        assertEquals(Outcome.Ok(Unit), favorites.set(album("9"), FavKind.ALBUM, true))
        assertEquals(setOf(album("9")), shown(FavKind.ALBUM))
        assertEquals(listOf("POST /users/301/likes/albums/add-multiple album-ids=9"), server.writes())
        assertEquals(listOf(album("9")), mirrored(one, FavKind.ALBUM))

        assertEquals(Outcome.Ok(Unit), favorites.set(album("9"), FavKind.ALBUM, false))
        assertEquals(emptySet<MediaRef>(), shown(FavKind.ALBUM))
        assertEquals("POST /users/301/likes/albums/remove album-ids=9", server.writes().last())
        assertTrue(queued(one).isEmpty())
        assertTrue(said.isEmpty())
    }

    @Test
    fun likesAndUnlikesAnArtistAndAPlaylistWithTheirFormFields() = runBlocking {
        assertEquals(Outcome.Ok(Unit), favorites.set(artist("77"), FavKind.ARTIST, true))
        assertEquals(Outcome.Ok(Unit), favorites.set(playlist("999", "1010"), FavKind.PLAYLIST, true))
        assertEquals(Outcome.Ok(Unit), favorites.set(artist("77"), FavKind.ARTIST, false))
        assertEquals(Outcome.Ok(Unit), favorites.set(playlist("999", "1010"), FavKind.PLAYLIST, false))
        assertEquals(
            listOf(
                "POST /users/301/likes/artists/add-multiple artist-ids=77",
                "POST /users/301/likes/playlists/add-multiple playlist-ids=999:1010",
                "POST /users/301/likes/artists/remove artist-ids=77",
                "POST /users/301/likes/playlists/remove playlist-ids=999:1010"
            ),
            server.writes()
        )
    }

    @Test
    fun aWriteForAnotherAccountGoesToItsOwnUserAndLeavesTheFirstAlone() = runBlocking {
        assertEquals(Outcome.Ok(Unit), providerTwo.favorites!!.set(album("9"), FavKind.ALBUM, true))
        assertEquals(listOf("POST /users/302/likes/albums/add-multiple album-ids=9"), server.writes())
        assertEquals(setOf(album("9")), shown(FavKind.ALBUM, providerTwo.favorites!!))
        assertEquals(emptySet<MediaRef>(), shown(FavKind.ALBUM))
        assertEquals(listOf(album("9")), mirrored(two, FavKind.ALBUM))
        assertEquals(emptyList<MediaRef>(), mirrored(one, FavKind.ALBUM))
    }

    // endregion

    // region The heart, the queue, the refusals

    @Test
    fun aRefusalOfTheServicePutsTheHeartBackAndSaysWhy() = runBlocking {
        server.writeStatus = 403
        assertEquals(Outcome.Err(ProviderError.Forbidden), favorites.set(album("9"), FavKind.ALBUM, true))
        assertEquals(emptySet<MediaRef>(), shown(FavKind.ALBUM))
        assertEquals(emptyList<MediaRef>(), mirrored(one, FavKind.ALBUM))
        assertTrue(queued(one).isEmpty())

        server.writeStatus = 500
        assertEquals(Outcome.Err(ProviderError.Server(500)), favorites.set(artist("1"), FavKind.ARTIST, true))
        assertEquals(emptySet<MediaRef>(), shown(FavKind.ARTIST))
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden, ProviderError.Server(500)), said)
    }

    @Test
    fun aRefusedUnlikeComesBackAsAFavouriteAgain() = runBlocking {
        favorites.set(album("9"), FavKind.ALBUM, true)
        server.writeStatus = 403
        assertTrue(favorites.set(album("9"), FavKind.ALBUM, false) is Outcome.Err)
        assertEquals(setOf(album("9")), shown(FavKind.ALBUM))
        assertEquals(listOf(album("9")), mirrored(one, FavKind.ALBUM))
    }

    @Test
    fun anAccountTheServiceRefusesWith451IsSaidAsUnavailable() = runBlocking {
        server.writeStatus = 451
        assertEquals(Outcome.Err(ProviderError.Unavailable(REASON_REFUSED)), favorites.set(playlist("999", "1010"), FavKind.PLAYLIST, true))
        assertEquals(emptySet<MediaRef>(), shown(FavKind.PLAYLIST))
        assertEquals(listOf<ProviderError>(ProviderError.Unavailable(REASON_REFUSED)), said)
    }

    @Test
    fun withoutALinkTheHeartStaysQueuedAndTheFlushSendsItWhenTheLinkIsBack() = runBlocking {
        server.down = true
        assertEquals(Outcome.Ok(Unit), favorites.set(album("9"), FavKind.ALBUM, true))
        assertEquals(Outcome.Ok(Unit), favorites.set(artist("77"), FavKind.ARTIST, true))
        assertEquals(Outcome.Ok(Unit), favorites.set(album("5"), FavKind.ALBUM, false))
        assertEquals("the hearts stay, nothing is said", setOf(album("9")), shown(FavKind.ALBUM))
        assertEquals(setOf(artist("77")), shown(FavKind.ARTIST))
        assertTrue(said.isEmpty())
        assertEquals(listOf("ALBUM 9 LIKE", "ARTIST 77 LIKE", "ALBUM 5 UNLIKE"), queued(one))
        assertTrue(server.writes().isEmpty())

        server.down = false
        syncs.flushAll()
        assertEquals(
            listOf(
                "POST /users/301/likes/albums/add-multiple album-ids=9",
                "POST /users/301/likes/artists/add-multiple artist-ids=77",
                "POST /users/301/likes/albums/remove album-ids=5"
            ),
            server.writes()
        )
        assertTrue(queued(one).isEmpty())
        assertEquals(listOf("9", "6"), server.albums["301"])
        assertTrue(said.isEmpty())
    }

    @Test
    fun aQueuedChangeTheServiceRefusesOnFlushIsDroppedAndTheHeartGoesBack() = runBlocking {
        server.down = true
        favorites.set(album("9"), FavKind.ALBUM, true)
        server.down = false
        server.writeStatus = 403

        syncs.flushAll()

        assertTrue(queued(one).isEmpty())
        assertEquals(emptySet<MediaRef>(), shown(FavKind.ALBUM))
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden), said)
    }

    // endregion

    // region The mirror and the liked lists

    @Test
    fun theMirrorIsReadFromTheShortLists() = runBlocking {
        assertEquals("nothing is registered before the provider is built", null, syncs.of(one))
        favorites // builds the provider, which registers its sync
        val registered = syncs.of(one)!!
        assertFalse(registered.isLoaded(FavKind.ALBUM))

        assertEquals(Outcome.Ok(true), registered.refresh(FavKind.ALBUM))
        assertEquals(Outcome.Ok(true), registered.refresh(FavKind.ARTIST))
        assertEquals(Outcome.Ok(true), registered.refresh(FavKind.PLAYLIST))

        assertEquals(setOf(album("5"), album("6")), shown(FavKind.ALBUM))
        assertEquals(setOf(artist("11")), shown(FavKind.ARTIST))
        assertEquals(setOf(playlist("999", "1003")), shown(FavKind.PLAYLIST))
        assertTrue(registered.isLoaded(FavKind.ALBUM))
        assertTrue("the album list is the short one: an id and a time each", server.requests.contains("GET /users/301/likes/albums?rich=false"))
        assertFalse(server.requests.any { it.contains("rich=true") })
        assertEquals("the mirror is in the cache database", listOf(album("5"), album("6")), mirrored(one, FavKind.ALBUM).sortedBy { it.id })
    }

    @Test
    fun aShortListThatNamesNoAlbumIsNotTrustedAndTheWholeOneIsRead() = runBlocking {
        favorites
        server.shortWithoutIds = true
        assertEquals(Outcome.Ok(true), syncs.of(one)!!.refresh(FavKind.ALBUM))
        assertEquals(setOf(album("5"), album("6")), shown(FavKind.ALBUM))
        assertTrue(server.requests.any { it.endsWith("likes/albums?rich=true") })
    }

    @Test
    fun aLostLinkOnTheReadKeepsTheMirrorAsItWas() = runBlocking {
        favorites
        syncs.of(one)!!.refresh(FavKind.ALBUM)
        server.down = true
        assertEquals(Outcome.Err(ProviderError.Network), syncs.of(one)!!.refresh(FavKind.ALBUM))
        assertEquals(setOf(album("5"), album("6")), shown(FavKind.ALBUM))
    }

    @Test
    fun theLikedListsAreTheServicesRefsNewestFirst() = runBlocking {
        assertEquals(Outcome.Ok(listOf(album("5"), album("6"))), favorites.favourites(FavKind.ALBUM))
        assertEquals(Outcome.Ok(listOf(artist("11"))), favorites.favourites(FavKind.ARTIST))
        assertEquals(Outcome.Ok(listOf(playlist("999", "1003"))), favorites.favourites(FavKind.PLAYLIST))
    }

    @Test
    fun theAlbumsPageAndTheMirrorAgree() = runBlocking {
        val page = (providerOne.browse!!.albums() as Outcome.Ok).value.items
        assertEquals(listOf("Album 5", "Album 6"), page.map { it.title })
        assertEquals(setOf(album("5"), album("6")), shown(FavKind.ALBUM))
        assertTrue(syncs.of(one)!!.isLoaded(FavKind.ALBUM))

        val artists = (providerOne.browse!!.artists() as Outcome.Ok).value.items
        assertEquals(listOf("Artist 11"), artists.map { it.name })
        assertEquals(setOf(artist("11")), shown(FavKind.ARTIST))
    }

    @Test
    fun theAlbumsPageSendsWhatWasQueuedFirstSoAnUnlikeMadeOfflineIsNotShown() = runBlocking {
        server.down = true
        favorites.set(album("5"), FavKind.ALBUM, false)
        server.down = false
        server.requests.clear()

        val page = (providerOne.browse!!.albums() as Outcome.Ok).value.items

        assertEquals(listOf("album 6"), page.map { it.ref.let { r -> "${r.kind} ${r.id}" } })
        assertEquals("POST /users/301/likes/albums/remove album-ids=5", server.requests.first())
        assertEquals(setOf(album("6")), shown(FavKind.ALBUM))
    }

    @Test
    fun theAlbumsPageStillFailsAsItDidWhenThereIsNoLink() = runBlocking {
        server.down = true
        assertEquals(Outcome.Err(ProviderError.Network), providerOne.browse!!.albums())
    }

    @Test
    fun theLikedPlaylistsAreCardsApartFromTheOwnListAndAnEntryWithoutOwnerIsLeftOut() = runBlocking {
        val liked = (providerOne.browse!!.favouritePlaylists() as Outcome.Ok).value
        assertEquals(listOf(playlist("999", "1003")), liked.map { it.ref })
        assertEquals("List 999:1003", liked.single().title)
        assertEquals(3, liked.single().trackCount)
        assertEquals(setOf(playlist("999", "1003")), shown(FavKind.PLAYLIST))

        playlists.refresh(one)
        val own = (providerOne.browse!!.playlists() as Outcome.Ok).value.items
        assertEquals("the own list is the own list: «Liked» stays out of it, nothing liked is in it", listOf(playlist("301", "1003")), own.map { it.ref })
        assertEquals(listOf("Mine"), own.map(Playlist::title))
    }

    // endregion

    // region Who gets a heart

    @Test
    fun aPlaylistYouOwnAndTheLikedCollectionHaveNoHeartButAnotherUsersPlaylistHas() {
        assertEquals(FavKind.entries.toSet(), favorites.supports)
        assertTrue(favorites.canFavourite(playlist("999", "1003"), FavKind.PLAYLIST))
        assertFalse("own", favorites.canFavourite(playlist("301", "1003"), FavKind.PLAYLIST))
        assertFalse("an old ref without an owner is an own playlist", favorites.canFavourite(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "1003"), FavKind.PLAYLIST))
        assertFalse("the Liked collection", favorites.canFavourite(playlist("301", "3"), FavKind.PLAYLIST))
        assertTrue(favorites.canFavourite(album("5"), FavKind.ALBUM))
        assertTrue(favorites.canFavourite(artist("11"), FavKind.ARTIST))
        // The other account's own playlist is another user's for this one
        assertTrue(favorites.canFavourite(playlist("302", "1003"), FavKind.PLAYLIST))
        assertFalse(providerTwo.favorites!!.canFavourite(playlist("302", "1003"), FavKind.PLAYLIST))
    }

    @Test
    fun theHeartIsHiddenNotDisabledForAnOwnPlaylistByTheCapabilityHelper() {
        val hearts = ProviderItemHearts({ if (it == one) favorites else null }, { _, _, _ -> }, { _, _, _ -> })
        assertTrue(hearts.canHeart(one, FavKind.PLAYLIST, playlist("999", "1003")))
        assertFalse(hearts.canHeart(one, FavKind.PLAYLIST, playlist("301", "1003")))
        assertFalse(hearts.canHeart(null, FavKind.PLAYLIST, playlist("301", "1003")))
        assertTrue("albums and artists have no such rule", hearts.canHeart(one, FavKind.ALBUM, album("5")))
        assertTrue(hearts.canHeart(one, FavKind.ARTIST, artist("11")))
    }

    @Test
    fun anOwnPlaylistIsRefusedWithoutARequestIfAStaleTapGetsThere() = runBlocking {
        assertEquals(Outcome.Err(ProviderError.Unsupported(FavKind.PLAYLIST)), favorites.set(playlist("301", "1003"), FavKind.PLAYLIST, true))
        assertTrue(server.writes().isEmpty())
    }

    @Test
    fun anAccountWithoutPlusOffersTracksOnlyAndMakesNoRequestForTheOthers() = runBlocking {
        plusMissing = true
        assertEquals(setOf(FavKind.TRACK), favorites.supports)
        assertEquals(FavUnavailableReason.NO_SUBSCRIPTION, favorites.unavailableReason)
        assertTrue("the hearts of its tracks stay, as today", favorites.can(FavKind.TRACK))
        assertFalse(favorites.can(FavKind.ALBUM))

        assertEquals(Outcome.Err(ProviderError.Unavailable(REASON_REFUSED)), favorites.set(album("9"), FavKind.ALBUM, true))
        assertEquals(Outcome.Err(ProviderError.Unavailable(REASON_REFUSED)), syncs.of(one)!!.refresh(FavKind.ALBUM))
        assertTrue(server.requests.isEmpty())

        plusMissing = false
        assertEquals(FavKind.entries.toSet(), favorites.supports)
        assertEquals(null, favorites.unavailableReason)
    }

    @Test
    fun aProviderWithoutTheFavouritesPartsHasTracksOnlyAsBefore() {
        val bare = YandexProvider(one, NoStreams, library, playlists, SearchRepository(clients), CatalogRepository(clients))
        assertEquals(setOf(FavKind.TRACK), bare.favorites!!.supports)
        assertEquals(emptySet<MediaRef>(), runBlocking { bare.favorites!!.favouriteIds(FavKind.ALBUM).first() })
        assertEquals(Outcome.Err(ProviderError.Unsupported(FavKind.ALBUM)), runBlocking { bare.favorites!!.set(album("9"), FavKind.ALBUM, true) })
    }

    // endregion

    // region Yandex tracks do not change

    private fun track(id: String) = Track(TrackRef.yandex(id), "Track $id", emptyList(), album = null, durationMs = null, cover = null, explicit = false)

    @Test
    fun aTrackLikeGoesThroughTheLikesCacheAndNeverThroughTheItemSync() = runBlocking {
        library.loadCached(one)
        library.syncLikes(one)
        server.requests.clear()

        assertEquals(Outcome.Ok(Unit), favorites.set(track("9"), true))
        assertEquals(listOf("POST /users/301/likes/tracks/add-multiple track-ids=9"), server.writes())
        assertEquals(setOf("9", "1"), library.likedIdsFlow(one).first())
        assertEquals(setOf(TrackRef.yandex("9"), TrackRef.yandex("1")), favorites.likedIds.first())
        assertEquals(setOf(TrackRef.yandex("9").ref, TrackRef.yandex("1").ref), favorites.favouriteIds(FavKind.TRACK).first())
        assertTrue("no track row in the mirror of the item sync", runBlocking { store.mirrored(one.value, FavKind.TRACK) }.isEmpty())

        assertEquals(Outcome.Ok(Unit), favorites.set(track("9"), false))
        assertEquals("POST /users/301/likes/tracks/remove track-ids=9", server.writes().last())
        assertEquals(setOf("1"), library.likedIdsFlow(one).first())
        assertTrue(said.isEmpty())
    }

    @Test
    fun anOfflineTrackLikeWaitsInTheSharedQueueAndOnlyTheLikesPathSendsIt() = runBlocking {
        library.loadCached(one)
        library.syncLikes(one)
        server.down = true
        assertEquals(Outcome.Ok(Unit), favorites.set(track("9"), true))
        assertEquals(listOf("TRACK 9 LIKE"), queued(one))
        assertEquals("the heart stays", setOf("9", "1"), library.likedIdsFlow(one).first())

        server.down = false
        server.requests.clear()
        syncs.flushAll()
        assertTrue("the item sync does not hold tracks: it sends none", server.writes().isEmpty())
        assertEquals(listOf("TRACK 9 LIKE"), queued(one))

        library.flushPendingReactions(one)
        assertEquals(listOf("POST /users/301/likes/tracks/add-multiple track-ids=9"), server.writes())
        assertTrue(queued(one).isEmpty())
    }

    @Test
    fun aDislikeIsAnUnlikeThenADislikeAsBefore() = runBlocking {
        library.loadCached(one)
        library.syncLikes(one)
        server.requests.clear()

        val wasLiked = library.dislike(TrackRefDto("1"), one)
        assertTrue(wasLiked)
        val deadline = System.currentTimeMillis() + 5_000
        while (server.writes().size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(
            listOf("POST /users/301/likes/tracks/remove track-ids=1", "POST /users/301/dislikes/tracks/add-multiple track-ids=1"),
            server.writes()
        )
    }

    @Test
    fun aRefusedTrackLikeGoesBackAsA451UnavailableAsBefore() = runBlocking {
        library.loadCached(one)
        library.syncLikes(one)
        server.trackStatus = 451

        assertEquals(Outcome.Err(ProviderError.Unavailable(REASON_REFUSED)), favorites.set(track("9"), true))
        assertEquals(setOf("1"), library.likedIdsFlow(one).first())
        assertTrue(queued(one).isEmpty())
    }

    private fun TrackRefDto(id: String) = org.tegro.yamp.data.dto.TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive(id))

    // endregion

    private object NoStreams : StreamResolver {
        override fun cached(track: TrackRef): ResolvedStream? = null
        override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
        override fun invalidate(track: TrackRef) = Unit
    }
}
