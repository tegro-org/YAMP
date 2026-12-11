package org.tegro.yamp.provider.jellyfin

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.FavUnavailableReason
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Jellyfin favourites through the real Retrofit client against a fake server (an OkHttp interceptor that answers like the Jellyfin
 * controllers do, docs/favourites.md §4): the route by version, the read per kind, the errors of a write, the version gate.
 */
class JellyfinFavouritesTest {
    private val info = JellyfinClientInfo(client = "YAMP", device = "Phone", deviceId = "dev-1", version = "0.5.0")
    private val mappers = JellyfinMappers(JellyfinRefs("server"), "http://10.0.2.2:8096/")

    private class MapCache : JellyfinListCache {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String) = map[key]
        override suspend fun put(key: String, json: String) {
            map[key] = json
        }
    }

    private data class Req(val method: String, val path: String, val query: String)

    /** The user's favourites by item type; a write changes them. [fail] answers a call with that HTTP status; [down] loses the connection. */
    private class Server {
        val requests = mutableListOf<Req>()
        var fail: (Req) -> Int? = { null }
        var down: IOException? = null
        val tracks = mutableListOf("t1", "t2", "t3")
        val albums = mutableListOf("al1", "al2")
        val playlists = mutableListOf("p1")
        val artists = mutableListOf("ar1")

        val interceptor = Interceptor { chain ->
            val request = chain.request()
            down?.let { throw it }
            val req = Req(request.method, request.url.encodedPath, request.url.query.orEmpty())
            requests += req
            fail(req)?.let { return@Interceptor respond(request, it, "") }
            val start = request.url.queryParameter("StartIndex")?.toInt() ?: 0
            val limit = request.url.queryParameter("Limit")?.toInt() ?: Int.MAX_VALUE
            when {
                req.method == "GET" && req.path == "/Users/user/Items" -> when (request.url.queryParameter("IncludeItemTypes")) {
                    "Audio" -> page(request, tracks, "Audio", start, limit)
                    "MusicAlbum" -> page(request, albums, "MusicAlbum", start, limit)
                    else -> page(request, playlists, "Playlist", start, limit)
                }
                req.method == "GET" && req.path == "/Artists/AlbumArtists" -> page(request, artists, "MusicArtist", start, limit)
                else -> respond(request, 200, """{"IsFavorite":true}""")
            }
        }

        private fun page(request: Request, ids: List<String>, type: String, start: Int, limit: Int): Response {
            val shown = ids.drop(start).take(limit)
            val items = shown.joinToString(",") { """{"Id":"$it","Name":"$it","Type":"$type","UserData":{"IsFavorite":true,"PlayCount":3}}""" }
            return respond(request, 200, """{"Items":[$items],"TotalRecordCount":${ids.size},"StartIndex":$start}""")
        }

        val writes: List<Req> get() = requests.filter { it.method != "GET" }

        private fun respond(request: Request, code: Int, body: String): Response = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private class Rig(val server: Server, val lib: JellyfinLibrary, val favourites: JellyfinFavourites, val cache: MapCache)

    private fun rig(version: String? = "12.4.0", server: Server = Server(), pageSize: Int = JellyfinLibrary.PAGE_SIZE): Rig {
        val base = OkHttpClient.Builder().addInterceptor(server.interceptor).build()
        val api = JellyfinApiFactory.create(base, "http://10.0.2.2:8096", info) { null }
        val cache = MapCache()
        val lib = JellyfinLibrary(api, "user", mappers, cache, pageSize)
        return Rig(server, lib, JellyfinFavourites(lib) { version }, cache)
    }

    private fun album(id: String) = MediaRef("jellyfin@server", "album", id)

    // --- the version gate ---

    @Test
    fun `every kind is supported from 10_8, none before it or for a version nobody could read`() {
        for (version in listOf("10.8.13", "10.9.0", "10.10.7", "10.11.3", "12.4.0", "12.4.20261026-211555", "v10.9.11")) {
            assertEquals(version, FavKind.entries.toSet(), rig(version).favourites.supports)
            assertNull(version, rig(version).favourites.unavailableReason)
        }
        for (version in listOf("10.7.7", "9.0.0", "", "  ", "garbage", "10", null)) {
            assertEquals(version, emptySet<FavKind>(), rig(version).favourites.supports)
            assertEquals(version, FavUnavailableReason.SERVER_VERSION, rig(version).favourites.unavailableReason)
        }
    }

    @Test
    fun `an unreadable or old server is asked for nothing to write`() = runTest {
        for (version in listOf("10.7.7", null, "garbage")) {
            val rig = rig(version)
            val answer = rig.favourites.write(album("al1"), FavKind.ALBUM, true)
            assertEquals(version, ProviderError.Unsupported(FavKind.ALBUM), (answer as Outcome.Err).error)
            assertTrue(rig.server.requests.isEmpty())
        }
    }

    // --- the write ---

    @Test
    fun `from 10_9 a favourite is POST and DELETE of UserFavoriteItems with the user in the query`() = runTest {
        for (version in listOf("10.9.0", "10.10.7", "10.11.3", "12.4.0")) {
            val rig = rig(version)
            assertEquals(Outcome.Ok(Unit), rig.favourites.write(album("al1"), FavKind.ALBUM, true))
            assertEquals(Outcome.Ok(Unit), rig.favourites.write(album("al1"), FavKind.ALBUM, false))
            assertEquals(
                version,
                listOf(Req("POST", "/UserFavoriteItems/al1", "userId=user"), Req("DELETE", "/UserFavoriteItems/al1", "userId=user")),
                rig.server.writes
            )
        }
    }

    @Test
    fun `a 10_8 server gets the one route it has, the user in the path`() = runTest {
        val rig = rig("10.8.13")
        assertEquals(Outcome.Ok(Unit), rig.favourites.write(album("al1"), FavKind.TRACK, true))
        assertEquals(Outcome.Ok(Unit), rig.favourites.write(album("al1"), FavKind.TRACK, false))
        assertEquals(listOf(Req("POST", "/Users/user/FavoriteItems/al1", ""), Req("DELETE", "/Users/user/FavoriteItems/al1", "")), rig.server.writes)
    }

    @Test
    fun `the answer of a write is a Retrofit Unit whatever body the server sends`() = runTest {
        // The server answers the item's UserData; nothing of it is read
        assertEquals(Outcome.Ok(Unit), rig().favourites.write(album("al1"), FavKind.PLAYLIST, true))
    }

    @Test
    fun `403 is Forbidden, 404 and 405 Unsupported for the kind, others as any call`() = runTest {
        suspend fun answer(status: Int): ProviderError {
            val rig = rig(server = Server().apply { fail = { if (it.method != "GET") status else null } })
            return (rig.favourites.write(album("al1"), FavKind.ARTIST, true) as Outcome.Err).error
        }
        assertEquals(ProviderError.Forbidden, answer(403))
        assertEquals(ProviderError.Unsupported(FavKind.ARTIST), answer(404))
        assertEquals(ProviderError.Unsupported(FavKind.ARTIST), answer(405))
        assertEquals(ProviderError.Unauthorized, answer(401))
        assertEquals(ProviderError.RateLimited, answer(429))
        assertEquals(ProviderError.Server(500), answer(500))
    }

    @Test
    fun `a lost connection is Network and a slow one Timeout - the two the queue waits on`() = runTest {
        val down = rig(server = Server().apply { this.down = IOException("no route") })
        assertEquals(ProviderError.Network, (down.favourites.write(album("al1"), FavKind.ALBUM, true) as Outcome.Err).error)
        val slow = rig(server = Server().apply { this.down = SocketTimeoutException("slow") })
        assertEquals(ProviderError.Timeout, (slow.favourites.write(album("al1"), FavKind.ALBUM, true) as Outcome.Err).error)
    }

    @Test
    fun `a write does not tick changes, the sync's own signal does`() = runTest {
        val rig = rig()
        rig.favourites.write(album("al1"), FavKind.ALBUM, true)
        assertEquals(0, rig.lib.changes.value)
        rig.favourites.changed()
        assertEquals(1, rig.lib.changes.value)
    }

    // --- the read, per kind ---

    @Test
    fun `tracks, albums, playlists and artists are each listed with their own filter`() = runTest {
        val rig = rig()
        assertEquals(
            listOf("t1", "t2", "t3").map { MediaRef("jellyfin@server", "track", it) },
            (rig.favourites.read(FavKind.TRACK) as Outcome.Ok).value
        )
        assertEquals(listOf("al1", "al2").map(::album), (rig.favourites.read(FavKind.ALBUM) as Outcome.Ok).value)
        assertEquals(listOf(MediaRef("jellyfin@server", "playlist", "p1")), (rig.favourites.read(FavKind.PLAYLIST) as Outcome.Ok).value)
        assertEquals(listOf(MediaRef("jellyfin@server", "artist", "ar1")), (rig.favourites.read(FavKind.ARTIST) as Outcome.Ok).value)

        val reads = rig.server.requests.map { it.path to it.query }
        fun has(path: String, vararg parts: String) =
            reads.any { (p, q) -> p == path && parts.all { part -> part in q.split('&') } }
        assertTrue(has("/Users/user/Items", "IncludeItemTypes=Audio", "Filters=IsFavorite", "Recursive=true", "EnableUserData=true"))
        assertTrue(has("/Users/user/Items", "IncludeItemTypes=MusicAlbum", "Filters=IsFavorite", "EnableUserData=true"))
        assertTrue(has("/Users/user/Items", "IncludeItemTypes=Playlist", "Filters=IsFavorite", "EnableUserData=true"))
        assertTrue(has("/Artists/AlbumArtists", "UserId=user", "IsFavorite=true", "EnableUserData=true"))
    }

    @Test
    fun `a long list is read to its end in pages`() = runTest {
        val server = Server().apply { albums.addAll((3..7).map { "al$it" }) }
        val rig = rig(server = server, pageSize = 3)
        assertEquals((1..7).map { album("al$it") }, (rig.favourites.read(FavKind.ALBUM) as Outcome.Ok).value)
        assertEquals(listOf("0", "3", "6"), server.requests.mapNotNull { r -> r.query.split('&').firstOrNull { it.startsWith("StartIndex=") }?.substringAfter('=') })
    }

    @Test
    fun `reading works on a version too old to write`() = runTest {
        val rig = rig("10.7.7")
        assertEquals(listOf("al1", "al2").map(::album), (rig.favourites.read(FavKind.ALBUM) as Outcome.Ok).value)
    }

    @Test
    fun `an unreachable server is an error even when a copy of the list is kept - never no favourites`() = runTest {
        val rig = rig()
        assertTrue(rig.favourites.read(FavKind.ALBUM) is Outcome.Ok)
        rig.server.down = IOException("no route")
        assertEquals(ProviderError.Network, (rig.favourites.read(FavKind.ALBUM) as Outcome.Err).error)
        assertEquals(ProviderError.Network, (rig.favourites.tracks(fresh = true) as Outcome.Err).error)
    }

    @Test
    fun `the plain liked list still falls back to the kept copy while the server is away`() = runTest {
        val rig = rig()
        assertEquals(3, (rig.favourites.tracks(fresh = false) as Outcome.Ok).value.size)
        rig.server.down = IOException("no route")
        assertEquals(3, (rig.favourites.tracks(fresh = false) as Outcome.Ok).value.size)
    }

    // --- the page's favourites (5b step 6a) ---

    @Test
    fun `the Albums page reads its favourites as cards, by name, and keeps the copy for an unreachable server`() = runTest {
        val rig = rig()
        val online = (rig.lib.favouriteAlbums() as Outcome.Ok).value
        assertEquals(listOf("al1", "al2"), online.map { it.title })
        assertEquals(listOf("al1", "al2").map(::album), online.map { it.ref })

        // While the server is away this page may show the last visit's favourites (the mirror that releases files may not)
        rig.server.down = IOException("no route")
        assertEquals(listOf("al1", "al2"), (rig.lib.favouriteAlbums() as Outcome.Ok).value.map { it.title })
        assertEquals(ProviderError.Network, (rig.favourites.read(FavKind.ALBUM) as Outcome.Err).error)
    }

    @Test
    fun `the Playlists page reads its favourites as cards (5b step 6b) and keeps the copy for an unreachable server`() = runTest {
        val rig = rig()
        val online = (rig.lib.favouritePlaylists() as Outcome.Ok).value
        assertEquals(listOf("p1"), online.map { it.title })
        assertEquals(listOf(MediaRef("jellyfin@server", "playlist", "p1")), online.map { it.ref })
        assertTrue(rig.server.requests.any { it.path == "/Users/user/Items" && "IncludeItemTypes=Playlist" in it.query && "Filters=IsFavorite" in it.query })

        rig.server.down = IOException("no route")
        assertEquals(listOf("p1"), (rig.lib.favouritePlaylists() as Outcome.Ok).value.map { it.title })
        assertEquals("the mirror that releases files never reads the copy", ProviderError.Network, (rig.favourites.read(FavKind.PLAYLIST) as Outcome.Err).error)
    }

    @Test
    fun `a Playlists favourites list never read and an unreachable server is an error, not no favourites`() = runTest {
        val rig = rig(server = Server().apply { down = IOException("no route") })
        assertEquals(ProviderError.Network, (rig.lib.favouritePlaylists() as Outcome.Err).error)
    }

    @Test
    fun `the Artists page reads the favourite album artists as cards`() = runTest {
        val rig = rig()
        assertEquals(listOf("ar1"), (rig.lib.favouriteArtists() as Outcome.Ok).value.map { it.name })
        assertTrue(rig.server.requests.any { it.path == "/Artists/AlbumArtists" && "IsFavorite=true" in it.query })
    }

    @Test
    fun `a favourites list never read and an unreachable server is an error, not no favourites`() = runTest {
        val rig = rig(server = Server().apply { down = IOException("no route") })
        assertEquals(ProviderError.Network, (rig.lib.favouriteAlbums() as Outcome.Err).error)
        assertEquals(ProviderError.Network, (rig.lib.favouriteArtists() as Outcome.Err).error)
    }

    @Test
    fun `a page of the list says the length of the whole list`() = runTest {
        val server = Server().apply { albums.addAll((3..7).map { "al$it" }) }
        val rig = rig(server = server, pageSize = 3)
        val first = (rig.lib.albums(null) as Outcome.Ok).value
        assertEquals(3, first.items.size)
        assertEquals(7, first.total)
        val last = (rig.lib.albums(first.next) as Outcome.Ok).value.let { second -> (rig.lib.albums(second.next) as Outcome.Ok).value }
        assertNull(last.next)
        assertEquals(7, last.total)
    }

    // --- UserData and the cache version ---

    @Test
    fun `UserData is read when it is there and is unknown when it is not`() {
        val json = JellyfinApiFactory.json
        val on = json.decodeFromString<BaseItemDto>("""{"Id":"a","UserData":{"IsFavorite":true,"PlayCount":2,"Key":"k"}}""")
        val off = json.decodeFromString<BaseItemDto>("""{"Id":"a","UserData":{"IsFavorite":false}}""")
        val bare = json.decodeFromString<BaseItemDto>("""{"Id":"a","UserData":{}}""")
        val absent = json.decodeFromString<BaseItemDto>("""{"Id":"a"}""")
        assertEquals(true, on.userData?.isFavorite)
        assertEquals(false, off.userData?.isFavorite)
        assertNull(bare.userData?.isFavorite)
        assertNull(absent.userData)
    }

    @Test
    fun `a list kept by an older build has no UserData and is not served from the cache any more`() = runTest {
        val rig = rig(server = Server().apply { down = IOException("no route") })
        // What a build before the version prefix kept: no UserData in it
        rig.cache.map["albums@0"] = """{"Items":[{"Id":"al1","Name":"Old"}],"TotalRecordCount":1}"""
        assertTrue(rig.lib.albums(null) is Outcome.Err)

        // A list kept now carries the flag and is served while the server is away
        val online = rig(server = Server())
        assertTrue(online.lib.albums(null) is Outcome.Ok)
        assertTrue(online.cache.map.keys.all { it.startsWith(JellyfinLibrary.CACHE_VERSION) })
        val kept = online.cache.map.getValue("${JellyfinLibrary.CACHE_VERSION}albums@0")
        assertTrue("\"IsFavorite\":true" in kept.replace(" ", ""))
    }
}
