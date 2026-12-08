package org.tegro.yamp.provider.jellyfin

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.PlaylistUnavailableReason
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/**
 * Playlist editing through the real Retrofit client against a fake server (an OkHttp interceptor that answers like
 * the Jellyfin controller does), so the method, path, query and body of every call are what goes on the wire.
 */
class JellyfinPlaylistEditingTest {
    private val info = JellyfinClientInfo(client = "YAMP", device = "Phone", deviceId = "dev-1", version = "0.5.0")
    private val mappers = JellyfinMappers(JellyfinRefs("server"), "http://10.0.2.2:8096/")
    private val cache = object : JellyfinListCache {
        override suspend fun get(key: String): String? = null
        override suspend fun put(key: String, json: String) {}
    }
    private val playlist = MediaRef("jellyfin@server", "playlist", "p1")

    private data class Req(val method: String, val path: String, val query: String, val body: String)

    /** The entries of playlist `p1` as (entry id, track id); [fail] answers a call with that HTTP status instead. */
    private class Server(val entries: MutableList<Pair<String, String>> = mutableListOf("e1" to "a", "e2" to "b", "e3" to "c")) {
        val requests = mutableListOf<Req>()
        var fail: (Req) -> Int? = { null }
        var withEntryIds = true

        val interceptor = Interceptor { chain ->
            val request = chain.request()
            val body = request.body?.let { Buffer().also { buffer -> it.writeTo(buffer) }.readUtf8() }.orEmpty()
            val req = Req(request.method, request.url.encodedPath, request.url.query.orEmpty(), body)
            requests += req
            fail(req)?.let { return@Interceptor respond(request, it, "") }
            when {
                req.method == "GET" && req.path.startsWith("/Playlists/") && req.path.endsWith("/Items") -> {
                    val start = request.url.queryParameter("StartIndex")?.toInt() ?: 0
                    val limit = request.url.queryParameter("Limit")?.toInt() ?: Int.MAX_VALUE
                    val page = if (req.path == "/Playlists/p1/Items") entries.drop(start).take(limit) else emptyList()
                    val items = page.joinToString(",") { (entry, track) ->
                        val entryId = if (withEntryIds) "\"PlaylistItemId\":\"$entry\"," else ""
                        "{\"Id\":\"$track\",${entryId}\"Name\":\"$track\",\"Type\":\"Audio\"}"
                    }
                    respond(request, 200, """{"Items":[$items],"TotalRecordCount":${entries.size},"StartIndex":$start}""")
                }
                req.method == "GET" && req.path.startsWith("/Users/user/Items/") ->
                    respond(request, 200, """{"Id":"${req.path.substringAfterLast('/')}","Name":"Road trip","Type":"Playlist"}""")
                req.method == "POST" && req.path == "/Playlists" -> respond(request, 200, """{"Id":"new"}""")
                else -> respond(request, 204, "")
            }
        }

        val writes: List<Req> get() = requests.filter { it.method != "GET" }

        private fun respond(request: Request, code: Int, body: String): Response = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private class Rig(val server: Server, val lib: JellyfinLibrary, val editor: PlaylistEdit)

    private fun rig(version: String? = "12.4.0", server: Server = Server()): Rig {
        val base = OkHttpClient.Builder().addInterceptor(server.interceptor).build()
        val api = JellyfinApiFactory.create(base, "http://10.0.2.2:8096", info) { null }
        val lib = JellyfinLibrary(api, "user", mappers, cache)
        return Rig(server, lib, JellyfinPlaylistEditor(lib) { version })
    }

    private fun track(id: String) = Track(TrackRef.of("jellyfin@server", id), id, emptyList(), null, null, null, false)
    private fun slot(index: Int, id: String) = PlaylistSlot(index, MediaRef("jellyfin@server", "track", id))
    private fun error(outcome: Outcome<*>): ProviderError = (outcome as Outcome.Err).error

    // region the calls on the wire

    @Test
    fun `add sends the new ids in one POST and skips what is there`() = runTest {
        val r = rig()
        assertEquals(1, (r.editor.add(playlist, listOf(track("a"), track("d"))) as Outcome.Ok).value)
        assertEquals(Req("POST", "/Playlists/p1/Items", "ids=d&userId=user", ""), r.server.writes.single())
    }

    @Test
    fun `remove sends the entry ids of the checked slots, not the track ids`() = runTest {
        val r = rig()
        assertTrue(r.editor.remove(playlist, listOf(slot(0, "a"), slot(2, "c"))) is Outcome.Ok)
        assertEquals(Req("DELETE", "/Playlists/p1/Items", "entryIds=e1,e3", ""), r.server.writes.single())
    }

    @Test
    fun `remove with no slots calls nothing`() = runTest {
        val r = rig()
        assertTrue(r.editor.remove(playlist, emptyList()) is Outcome.Ok)
        assertTrue(r.server.requests.isEmpty())
    }

    @Test
    fun `move sends the entry id and the new index in the path`() = runTest {
        val r = rig()
        assertTrue(r.editor.move(playlist, slot(0, "a"), 2) is Outcome.Ok)
        assertEquals(Req("POST", "/Playlists/p1/Items/e1/Move/2", "", ""), r.server.writes.single())
    }

    @Test
    fun `move to its own place calls nothing`() = runTest {
        val r = rig()
        assertTrue(r.editor.move(playlist, slot(1, "b"), 1) is Outcome.Ok)
        assertTrue(r.server.requests.isEmpty())
    }

    @Test
    fun `rename and visibility are partial updates of the one POST`() = runTest {
        val r = rig()
        assertTrue(r.editor.rename(playlist, "  New name ") is Outcome.Ok)
        assertTrue(r.editor.setPublic(playlist, true) is Outcome.Ok)
        assertTrue(r.editor.setPublic(playlist, false) is Outcome.Ok)
        assertEquals(
            listOf(
                Req("POST", "/Playlists/p1", "", """{"Name":"New name"}"""),
                Req("POST", "/Playlists/p1", "", """{"IsPublic":true}"""),
                Req("POST", "/Playlists/p1", "", """{"IsPublic":false}""")
            ),
            r.server.writes
        )
    }

    @Test
    fun `delete removes the item`() = runTest {
        val r = rig()
        assertTrue(r.editor.delete(playlist) is Outcome.Ok)
        assertEquals(Req("DELETE", "/Items/p1", "", ""), r.server.writes.single())
    }

    // endregion

    // region create, per server version

    private suspend fun createBody(version: String?): String? {
        val r = rig(version)
        val outcome = r.editor.create(" Road trip ", listOf(track("x"), track("y"), track("x")))
        return if (outcome is Outcome.Ok) r.server.writes.single().also { assertEquals("/Playlists", it.path) }.body else null
    }

    @Test
    fun `create says private on servers from 10_9 and never sends the field to 10_8`() = runTest {
        val common = """{"Name":"Road trip","Ids":["x","y"],"UserId":"user","MediaType":"Audio""" + "\""
        assertEquals("$common}", createBody("10.8.13"))
        assertEquals("$common,\"IsPublic\":false}", createBody("10.9.11"))
        assertEquals("$common,\"IsPublic\":false}", createBody("10.10.3"))
        assertEquals("$common,\"IsPublic\":false}", createBody("12.4.0"))
        assertFalse(createBody("12.4.0")!!.contains("Users"))
    }

    @Test
    fun `create returns the playlist as the library shows it`() = runTest {
        val r = rig()
        val created = (r.editor.create("Road trip", listOf(track("x"))) as Outcome.Ok).value
        assertEquals("Road trip", created.title)
        assertEquals("new", created.ref.id)
    }

    @Test
    fun `the library's own create sends nothing it was not asked to`() = runTest {
        val r = rig()
        r.lib.createPlaylist("A", listOf("x"))
        assertEquals("""{"Name":"A","Ids":["x"],"UserId":"user","MediaType":"Audio"}""", r.server.writes.single().body)
    }

    // endregion

    // region the version gate

    @Test
    fun `the gate table`() {
        val all = PlaylistOp.entries.toSet()
        val noVisibility = all - PlaylistOp.RENAME - PlaylistOp.SET_PUBLIC
        listOf("10.9.0", "10.9.11", "10.10.3", "10.11.0", "12.4.0", "12.4.20261026", "11.0.0", "12.4.0-rc1", " 10.9.1 ").forEach {
            assertEquals(it, all, JellyfinPlaylistEditor.opsFor(it))
        }
        listOf("10.8.0", "10.8.13", "10.8.13-beta").forEach {
            assertEquals(it, noVisibility, JellyfinPlaylistEditor.opsFor(it))
        }
        listOf("10.7.7", "10.0.0", "9.9.9", "4.1", null, "", "garbage", "10", "10.x", "-10.9.0").forEach {
            assertEquals("$it", emptySet<PlaylistOp>(), JellyfinPlaylistEditor.opsFor(it))
        }
    }

    @Test
    fun `parsing keeps major and minor only`() {
        assertEquals(10 to 9, JellyfinPlaylistEditor.parse("10.9.11"))
        assertEquals(12 to 4, JellyfinPlaylistEditor.parse("12.4.0"))
        assertEquals(10 to 8, JellyfinPlaylistEditor.parse("10.8.13"))
        assertNull(JellyfinPlaylistEditor.parse("garbage"))
        assertNull(JellyfinPlaylistEditor.parse(null))
    }

    @Test
    fun `an unknown version is read-only and nothing reaches the server`() = runTest {
        listOf(null, "", "garbage", "10.7.7").forEach { version ->
            val r = rig(version)
            assertTrue(r.editor.supports.isEmpty())
            assertEquals("$version", PlaylistUnavailableReason.SERVER_VERSION, r.editor.unavailableReason)
            assertEquals(ProviderError.Unsupported(PlaylistOp.CREATE), error(r.editor.create("x", listOf(track("x")))))
            assertEquals(ProviderError.Unsupported(PlaylistOp.ADD), error(r.editor.add(playlist, listOf(track("x")))))
            assertEquals(ProviderError.Unsupported(PlaylistOp.REMOVE), error(r.editor.remove(playlist, listOf(slot(0, "a")))))
            assertEquals(ProviderError.Unsupported(PlaylistOp.MOVE), error(r.editor.move(playlist, slot(0, "a"), 1)))
            assertEquals(ProviderError.Unsupported(PlaylistOp.RENAME), error(r.editor.rename(playlist, "x")))
            assertEquals(ProviderError.Unsupported(PlaylistOp.SET_PUBLIC), error(r.editor.setPublic(playlist, true)))
            assertEquals(ProviderError.Unsupported(PlaylistOp.DELETE), error(r.editor.delete(playlist)))
            assertTrue("$version", r.server.requests.isEmpty())
        }
    }

    @Test
    fun `a 10_8 server cannot rename or change visibility and is not asked to`() = runTest {
        val r = rig("10.8.13")
        assertNull("not read-only: no reason", r.editor.unavailableReason)
        assertEquals(ProviderError.Unsupported(PlaylistOp.RENAME), error(r.editor.rename(playlist, "x")))
        assertEquals(ProviderError.Unsupported(PlaylistOp.SET_PUBLIC), error(r.editor.setPublic(playlist, true)))
        assertTrue(r.server.requests.isEmpty())
        assertTrue(r.editor.delete(playlist) is Outcome.Ok)
        assertTrue(r.editor.remove(playlist, listOf(slot(0, "a"))) is Outcome.Ok)
    }

    @Test
    fun `the version is read at every call, so a refreshed one takes effect`() = runTest {
        var version: String? = null
        val server = Server()
        val base = OkHttpClient.Builder().addInterceptor(server.interceptor).build()
        val lib = JellyfinLibrary(JellyfinApiFactory.create(base, "http://10.0.2.2:8096", info) { null }, "user", mappers, cache)
        val editor = JellyfinPlaylistEditor(lib) { version }

        assertTrue(editor.supports.isEmpty())
        assertEquals(PlaylistUnavailableReason.SERVER_VERSION, editor.unavailableReason)
        version = "12.4.0"
        assertEquals(PlaylistOp.entries.toSet(), editor.supports)
        assertNull(editor.unavailableReason)
        assertTrue(editor.delete(playlist) is Outcome.Ok)
    }

    // endregion

    // region slots

    @Test
    fun `a slot whose track is not at that position is a Conflict and nothing is deleted`() = runTest {
        val r = rig()
        assertEquals(ProviderError.Conflict, error(r.editor.remove(playlist, listOf(slot(0, "b")))))
        assertEquals(ProviderError.Conflict, error(r.editor.remove(playlist, listOf(slot(0, "a"), slot(1, "c")))))
        assertEquals(ProviderError.Conflict, error(r.editor.remove(playlist, listOf(slot(7, "a")))))
        assertEquals(ProviderError.Conflict, error(r.editor.move(playlist, slot(2, "a"), 0)))
        assertEquals(ProviderError.Conflict, error(r.editor.move(playlist, slot(0, "a"), 3)))
        assertEquals(ProviderError.Conflict, error(r.editor.move(playlist, slot(0, "a"), -1)))
        assertTrue(r.server.writes.isEmpty())
    }

    @Test
    fun `duplicates are told apart by position`() = runTest {
        val r = rig(server = Server(mutableListOf("e1" to "a", "e2" to "b", "e3" to "a")))
        assertTrue(r.editor.remove(playlist, listOf(slot(2, "a"))) is Outcome.Ok)
        assertEquals("entryIds=e3", r.server.writes.single().query)
    }

    @Test
    fun `a missing entry id is not guessed from the track id`() = runTest {
        val server = Server().apply { withEntryIds = false }
        val r = rig(server = server)
        assertEquals(ProviderError.Unsupported(PlaylistOp.REMOVE), error(r.editor.remove(playlist, listOf(slot(0, "a")))))
        assertEquals(ProviderError.Unsupported(PlaylistOp.MOVE), error(r.editor.move(playlist, slot(0, "a"), 1)))
        assertTrue(server.writes.isEmpty())
    }

    @Test
    fun `a large playlist is paged through to the slot and no further`() = runTest {
        val entries = MutableList(1200) { "e$it" to "t$it" }
        val r = rig(server = Server(entries))

        assertTrue(r.editor.remove(playlist, listOf(slot(3, "t3"))) is Outcome.Ok)
        assertEquals(1, r.server.requests.count { it.method == "GET" })

        r.server.requests.clear()
        assertTrue(r.editor.remove(playlist, listOf(slot(1100, "t1100"))) is Outcome.Ok)
        val reads = r.server.requests.filter { it.method == "GET" }
        assertEquals(listOf("UserId=user&StartIndex=0&Limit=500", "UserId=user&StartIndex=500&Limit=500", "UserId=user&StartIndex=1000&Limit=500"), reads.map { it.query })
        assertEquals("entryIds=e1100", r.server.writes.single().query)
    }

    @Test
    fun `move to the last place of a large playlist reads far enough to know its size`() = runTest {
        val r = rig(server = Server(MutableList(1200) { "e$it" to "t$it" }))
        assertTrue(r.editor.move(playlist, slot(0, "t0"), 1199) is Outcome.Ok)
        assertEquals("/Playlists/p1/Items/e0/Move/1199", r.server.writes.single().path)
        assertEquals(ProviderError.Conflict, error(r.editor.move(playlist, slot(0, "t0"), 1200)))
    }

    // endregion

    // region errors

    private suspend fun failures(status: Int): Map<PlaylistOp, ProviderError> {
        val answers = mutableMapOf<PlaylistOp, ProviderError>()
        suspend fun run(op: PlaylistOp, call: suspend (PlaylistEdit) -> Outcome<*>) {
            val server = Server()
            server.fail = { if (it.method != "GET") status else null }
            val r = rig(server = server)
            // The GET of the slot check or the add check works; the write is what is refused
            answers[op] = error(call(r.editor))
        }
        run(PlaylistOp.ADD) { it.add(playlist, listOf(track("d"))) }
        run(PlaylistOp.REMOVE) { it.remove(playlist, listOf(slot(0, "a"))) }
        run(PlaylistOp.MOVE) { it.move(playlist, slot(0, "a"), 1) }
        run(PlaylistOp.RENAME) { it.rename(playlist, "x") }
        run(PlaylistOp.SET_PUBLIC) { it.setPublic(playlist, true) }
        run(PlaylistOp.DELETE) { it.delete(playlist) }
        run(PlaylistOp.CREATE) { it.create("x", emptyList()) }
        return answers
    }

    @Test
    fun `403 is Forbidden for every write`() = runTest {
        failures(403).forEach { (op, error) -> assertEquals("$op", ProviderError.Forbidden, error) }
    }

    @Test
    fun `405 is Unsupported for every write`() = runTest {
        failures(405).forEach { (op, error) -> assertEquals("$op", ProviderError.Unsupported(op), error) }
    }

    @Test
    fun `404 means the endpoint is missing for rename, visibility, move and remove, and the playlist for delete and add`() = runTest {
        val answers = failures(404)
        listOf(PlaylistOp.RENAME, PlaylistOp.SET_PUBLIC, PlaylistOp.MOVE, PlaylistOp.REMOVE).forEach {
            assertEquals("$it", ProviderError.Unsupported(it), answers.getValue(it))
        }
        assertEquals(ProviderError.NotFound, answers.getValue(PlaylistOp.DELETE))
        assertEquals(ProviderError.NotFound, answers.getValue(PlaylistOp.CREATE))
    }

    @Test
    fun `404 on the read of a playlist to edit is NotFound, not Unsupported`() = runTest {
        val server = Server()
        server.fail = { if (it.method == "GET") 404 else null }
        val r = rig(server = server)
        assertEquals(ProviderError.NotFound, error(r.editor.remove(playlist, listOf(slot(0, "a")))))
        assertEquals(ProviderError.NotFound, error(r.editor.move(playlist, slot(0, "a"), 1)))
        assertEquals(ProviderError.NotFound, error(r.editor.add(playlist, listOf(track("d")))))
    }

    @Test
    fun `the other statuses keep their kinds`() = runTest {
        failures(401).forEach { (op, error) -> assertEquals("$op", ProviderError.Unauthorized, error) }
        failures(500).forEach { (op, error) -> assertEquals("$op", ProviderError.Server(500), error) }
        failures(429).forEach { (op, error) -> assertEquals("$op", ProviderError.RateLimited, error) }
    }

    // endregion

    // region changes

    @Test
    fun `changes ticks after every successful write and only then`() = runTest {
        val r = rig()
        assertEquals(0, r.lib.changes.value)

        r.editor.add(playlist, listOf(track("d")))
        assertEquals(1, r.lib.changes.value)
        r.editor.add(playlist, listOf(track("a")))
        assertEquals("nothing new was added: nothing written", 1, r.lib.changes.value)

        r.editor.remove(playlist, listOf(slot(0, "a")))
        r.editor.move(playlist, slot(1, "b"), 0)
        r.editor.rename(playlist, "x")
        r.editor.setPublic(playlist, true)
        r.editor.create("y", listOf(track("x")))
        r.editor.delete(playlist)
        assertEquals(7, r.lib.changes.value)

        r.editor.remove(playlist, listOf(slot(9, "a")))
        assertEquals("a conflict writes nothing", 7, r.lib.changes.value)
    }

    @Test
    fun `a refused write does not tick changes`() = runTest {
        val server = Server()
        server.fail = { if (it.method != "GET") 403 else null }
        val r = rig(server = server)
        r.editor.rename(playlist, "x")
        r.editor.delete(playlist)
        assertEquals(0, r.lib.changes.value)
    }

    // endregion
}
