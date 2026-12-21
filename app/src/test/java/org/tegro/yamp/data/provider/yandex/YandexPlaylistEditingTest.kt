package org.tegro.yamp.data.provider.yandex

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.PlaylistTrackDto
import org.tegro.yamp.data.dto.ResponseWrapper
import org.tegro.yamp.data.dto.TrackAlbumDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.provider.yandex.repository.CatalogRepository
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.SearchRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * Yandex playlist editing for every account (docs/playlist-editing.md, step 3): the repository's edits take the
 * account they are for, `YandexProvider.playlistEdit` is the capability over them, `changes` ticks per account, and
 * another account's list is read fresh. The "server" applies the diffs it receives to one list per user, so a write
 * for one account can be told from a write for the other.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class YandexPlaylistEditingTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    private val context: android.content.Context = ApplicationProvider.getApplicationContext()

    private val first = UserAccount(uid = "101", login = "first", token = "token-first")
    private val second = UserAccount(uid = "202", login = "second", token = "token-second")
    private val one = first.accountId()
    private val two = second.accountId()

    /** [first] is the active account; [second] is signed in beside it: each is read and edited by its own account. */
    private val auth = FakeAuthRepository(first).apply { allAccounts.value = listOf(first, second) }
    private val server = FakeServer()
    private val clients = FixedYandexClients(server)
    private val cache = PlaylistCacheManager(context, json)
    private val library = LibraryRepository(clients, auth, cache)
    private val repository = UserPlaylistsRepository(clients, library, cache)

    private fun providerOf(account: AccountId) =
        YandexProvider(account, NoStreams, library, repository, SearchRepository(clients), CatalogRepository(clients))

    private val editOne get() = providerOf(one).playlistEdit
    private val editTwo get() = providerOf(two).playlistEdit

    private val listOne = ref("101", "1003")
    private val listTwo = ref("202", "2003")

    @Before
    fun setUp() = runBlocking {
        listOf(one, two).forEach { cache.clearUserCache(it.value) }
        assertTrue(repository.refresh(one))
        assertTrue(repository.refresh(two))
        Unit
    }

    // region Which account an edit goes to

    @Test
    fun anEditForAnotherAccountChangesThatAccountsListAndNotTheFirstOnes() = runBlocking {
        val shownBefore = repository.playlistsFor(one)
        server.writes.clear()

        assertEquals(Outcome.Ok(Unit), editTwo.rename(listTwo, "Second, renamed"))

        assertEquals("Second, renamed", server.list("202").title)
        assertEquals("Мой плейлист", server.list("101").title)
        assertEquals("the first account's list: untouched", shownBefore, repository.playlistsFor(one))
        assertEquals("Second, renamed", repository.playlistsFor(two).single().title)
        assertEquals("Мой плейлист", repository.playlistsFor(one).single().title)
        assertTrue("only the second account's playlists were written: ${server.writes}", server.writes.all { it.startsWith("202 ") })
        assertEquals("the second account's list is cached", "Second, renamed", cache.loadUserPlaylists(two.value).single().title)
    }

    @Test
    fun anEditForTheFirstAccountLeavesAnotherAccountsListAlone() = runBlocking {
        val otherBefore = repository.playlistsFor(two)
        server.writes.clear()

        assertEquals(Outcome.Ok(Unit), editOne.rename(listOne, "First, renamed"))

        assertEquals("First, renamed", server.list("101").title)
        assertEquals("Second", server.list("202").title)
        assertEquals("the first account's list shows the new title", "First, renamed", repository.playlistsFor(one).single().title)
        assertEquals(otherBefore, repository.playlistsFor(two))
        assertTrue(server.writes.all { it.startsWith("101 ") })
    }

    @Test
    fun everyOperationWorksForAnAccountThatIsNotTheContext() = runBlocking {
        val created = (editTwo.create("  Fresh  ", listOf(track("7"))) as Outcome.Ok).value
        assertEquals("Fresh", created.title)
        assertEquals(1, created.trackCount)
        val fresh = created.ref
        assertEquals(listOf("7"), server.list("202", kindOf(fresh)).trackIds())

        assertEquals(Outcome.Ok(2), editTwo.add(fresh, listOf(track("8"), track("9"))))
        assertEquals(listOf("8", "9", "7"), server.list("202", kindOf(fresh)).trackIds())

        assertEquals(Outcome.Ok(Unit), editTwo.move(fresh, slot(0, "8"), 2))
        assertEquals(listOf("9", "7", "8"), server.list("202", kindOf(fresh)).trackIds())

        assertEquals(Outcome.Ok(Unit), editTwo.remove(fresh, listOf(slot(1, "7"))))
        assertEquals(listOf("9", "8"), server.list("202", kindOf(fresh)).trackIds())

        assertEquals(Outcome.Ok(Unit), editTwo.setPublic(fresh, true))
        assertEquals("public", server.list("202", kindOf(fresh)).visibility)
        assertEquals(Outcome.Ok(Unit), editTwo.setPublic(fresh, false))
        assertEquals("private", server.list("202", kindOf(fresh)).visibility)

        assertEquals(Outcome.Ok(Unit), editTwo.delete(fresh))
        assertFalse(server.has("202", kindOf(fresh)))
        assertEquals(listOf("2003"), repository.playlistsFor(two).map { it.kindString })

        assertTrue("nothing of the context account was touched", server.writes.none { it.startsWith("101 ") })
        assertEquals(listOf("1003"), repository.playlistsFor(one).map { it.kindString })
    }

    @Test
    fun theRepositoryEditsTheAccountItIsGivenAndKeepsEachListApart() = runBlocking {
        val created = repository.create(one, "Via the repository")
        repository.addTrack(one, created, track("7"))
        val createdRef = created.toPlaylist()!!.ref
        assertEquals("the new playlist is the first account's", listOf(created.title, "Мой плейлист"), repository.playlistsFor(one).map { it.title })
        assertEquals(listOf("7"), server.list("101", kindOf(createdRef)).trackIds())

        fun listed(ref: MediaRef) = runBlocking { repository.playlistsFor(one) }.first { it.toPlaylist()?.ref == ref }
        repository.rename(one, listed(listOne), "Renamed on screen")
        repository.setPublic(one, listed(listOne), true)
        assertEquals(UserPlaylistsRepository.AddTrackResult.ADDED, repository.addTrack(one, listed(listOne), track("3")))
        assertEquals(1, repository.addTracks(one, listed(listOne), listOf(track("4"), track("3"))))
        repository.removeTrack(one, listed(listOne), "1")
        repository.reorder(one, listed(listOne), listOf("4", "3", "2"), listOf("2", "4", "3"))
        assertEquals(listOf("2", "4", "3"), server.list("101").trackIds())
        assertEquals("Renamed on screen", server.list("101").title)
        repository.delete(one, listed(createdRef))

        assertTrue("the second account was never written: ${server.writes}", server.writes.none { it.startsWith("202 ") })
        assertEquals(listOf("Renamed on screen"), repository.playlistsFor(one).map { it.title })
        assertEquals(listOf("Second"), repository.playlistsFor(two).map { it.title })
    }

    // endregion

    // region The capability

    @Test
    fun everyOperationIsSupportedAndTheEditIsTheProvidersOwn() {
        assertEquals(PlaylistOp.entries.toSet(), editOne.supports)
        assertEquals(PlaylistOp.entries.toSet(), editTwo.supports)
    }

    @Test
    fun addCountsWhatWasReallyAdded() = runBlocking {
        assertEquals(Outcome.Ok(1), editOne.add(listOne, listOf(track("3"), track("2"), track("3"))))
        assertEquals(listOf("3", "1", "2"), server.list("101").trackIds())

        server.writes.clear()
        assertEquals("all there already", Outcome.Ok(0), editOne.add(listOne, listOf(track("1"), track("3"))))
        assertTrue("no change was sent", server.writes.isEmpty())

        val foreign = track("9").copy(ref = TrackRef.of("jellyfin@srv", "9"))
        assertEquals("another provider's track cannot be in the playlist", Outcome.Ok(0), editOne.add(listOne, listOf(foreign)))
        assertTrue(server.writes.isEmpty())
    }

    @Test
    fun removeTakesOnlyTheNamedEntryAndNotItsOtherCopies() = runBlocking {
        server.list("101").tracks.add("1" to "100") // [1, 2, 1]

        assertEquals(Outcome.Ok(Unit), editOne.remove(listOne, listOf(slot(2, "1"))))

        assertEquals(listOf("1", "2"), server.list("101").trackIds())
        assertEquals("""[{"op":"delete","from":2,"to":3}]""", server.diffs.single())
        assertEquals(2, repository.playlistsFor(one).single().trackCount)
    }

    @Test
    fun removeSeveralEntriesAtOnce() = runBlocking {
        server.list("101").tracks.addAll(listOf("3" to "300", "4" to "400")) // [1, 2, 3, 4]

        assertEquals(Outcome.Ok(Unit), editOne.remove(listOne, listOf(slot(0, "1"), slot(2, "3"))))

        assertEquals(listOf("2", "4"), server.list("101").trackIds())
        assertEquals(1, server.diffs.size)
    }

    @Test
    fun moveEndsTheEntryAtTheIndexAndKeepsDuplicates() = runBlocking {
        server.list("101").tracks.add("1" to "100") // [1, 2, 1]

        assertEquals(Outcome.Ok(Unit), editOne.move(listOne, slot(2, "1"), 0))
        assertEquals(listOf("1", "1", "2"), server.list("101").trackIds())

        assertEquals(Outcome.Ok(Unit), editOne.move(listOne, slot(0, "1"), 2))
        assertEquals(listOf("1", "2", "1"), server.list("101").trackIds())
        assertEquals("the cached copy still opens with the duplicates", listOf("1", "2", "1"),
            repository.tracks(repository.playlistsFor(one).single(), one).map { it.idString })
        assertEquals(3, repository.playlistsFor(one).single().trackCount)
    }

    @Test
    fun movingToTheSamePlaceSendsNothing() = runBlocking {
        server.writes.clear()
        assertEquals(Outcome.Ok(Unit), editOne.move(listOne, slot(1, "2"), 1))
        assertTrue(server.writes.isEmpty())
    }

    @Test
    fun aSlotThatNoLongerMatchesIsAConflictAndNothingIsWritten() = runBlocking {
        server.writes.clear()

        assertEquals(Outcome.Err(ProviderError.Conflict), editOne.remove(listOne, listOf(slot(0, "1"), slot(1, "5"))))
        assertEquals(Outcome.Err(ProviderError.Conflict), editOne.remove(listOne, listOf(slot(7, "1"))))
        assertEquals(Outcome.Err(ProviderError.Conflict), editOne.move(listOne, slot(0, "2"), 1))
        assertEquals("the target is past the end", Outcome.Err(ProviderError.Conflict), editOne.move(listOne, slot(0, "1"), 2))
        assertEquals(Outcome.Err(ProviderError.Conflict), editOne.move(listOne, slot(0, "1"), -1))

        assertEquals(listOf("1", "2"), server.list("101").trackIds())
        assertTrue("no change reached the server: ${server.writes}", server.writes.isEmpty())
    }

    @Test
    fun aPlaylistChangedElsewhereIsAConflictForTheSameAccount() = runBlocking {
        server.list("202").tracks.add(0, "6" to "600") // another device put a track on top after the page was read

        assertEquals(Outcome.Err(ProviderError.Conflict), editTwo.remove(listTwo, listOf(slot(0, "5"))))
        assertEquals(Outcome.Err(ProviderError.Conflict), editTwo.move(listTwo, slot(1, "6"), 0))

        assertEquals(listOf("6", "5", "6"), server.list("202").trackIds())
    }

    @Test
    fun aRefusedWriteIsForbiddenAndOtherFailuresKeepTheirKind() = runBlocking {
        server.failChange = HttpException(retrofit2.Response.error<Any>(403, "".toResponseBody()))
        assertEquals(Outcome.Err(ProviderError.Forbidden), editOne.add(listOne, listOf(track("3"))))

        server.failChange = HttpException(retrofit2.Response.error<Any>(500, "".toResponseBody()))
        assertEquals(Outcome.Err(ProviderError.Server(500)), editOne.add(listOne, listOf(track("3"))))

        server.failChange = IOException("offline")
        assertEquals(Outcome.Err(ProviderError.Network), editOne.remove(listOne, listOf(slot(0, "1"))))

        server.failChange = null
        server.failRename = HttpException(retrofit2.Response.error<Any>(404, "".toResponseBody()))
        assertEquals(Outcome.Err(ProviderError.NotFound), editOne.rename(listOne, "x"))
        server.failRename = HttpException(retrofit2.Response.error<Any>(403, "".toResponseBody()))
        assertEquals(Outcome.Err(ProviderError.Forbidden), editOne.rename(listOne, "x"))

        assertEquals("after all of it the list is as it was", listOf("1", "2"), server.list("101").trackIds())
        assertEquals("Мой плейлист", repository.playlistsFor(one).single().title)
    }

    @Test
    fun http451IsUnavailableForEveryWriteAndEveryRead() = runBlocking {
        // An account without Plus: the service refuses all of its requests with 451 (reads and edits alike)
        val refused = ProviderError.Unavailable(REASON_REFUSED)
        assertEquals(refused, providerErrorOf(HttpException(retrofit2.Response.error<Any>(451, "".toResponseBody()))))
        assertEquals(refused, editErrorOf(HttpException(retrofit2.Response.error<Any>(451, "".toResponseBody()))))

        server.failChange = HttpException(retrofit2.Response.error<Any>(451, "".toResponseBody()))
        assertEquals(Outcome.Err(refused), editOne.add(listOne, listOf(track("3"))))
        assertEquals(Outcome.Err(refused), editOne.remove(listOne, listOf(slot(0, "1"))))
        server.failChange = null
        server.failRename = HttpException(retrofit2.Response.error<Any>(451, "".toResponseBody()))
        assertEquals(Outcome.Err(refused), editOne.rename(listOne, "x"))
    }

    @Test
    fun anAccountTheGateRefusesCanEditNothingAndSaysWhy() = runBlocking {
        var blocked = true
        val gated = YandexProvider(one, NoStreams, library, repository, SearchRepository(clients), CatalogRepository(clients)) { blocked }
        val edit = gated.playlistEdit!!

        assertTrue("read-only", edit.supports.isEmpty())
        assertEquals(org.tegro.yamp.domain.provider.PlaylistUnavailableReason.NO_SUBSCRIPTION, edit.unavailableReason)
        server.writes.clear()
        assertEquals(Outcome.Err(ProviderError.Unsupported(PlaylistOp.CREATE)), edit.create("x", emptyList()))
        assertEquals(Outcome.Err(ProviderError.Unsupported(PlaylistOp.RENAME)), edit.rename(listOne, "x"))
        assertTrue("nothing reached the service: ${server.writes}", server.writes.isEmpty())

        // The gate is asked at each call: Plus found later, the same provider edits again
        blocked = false
        assertEquals(PlaylistOp.entries.toSet(), edit.supports)
        assertEquals(null, edit.unavailableReason)
        assertEquals(Outcome.Ok(Unit), edit.rename(listOne, "Renamed"))
    }

    @Test
    fun aProviderWithoutAGateKeepsAllOperations() {
        assertEquals(PlaylistOp.entries.toSet(), editOne.supports)
        assertEquals(null, editOne.unavailableReason)
    }

    @Test
    fun anUnknownPlaylistIsNotFound() = runBlocking {
        val gone = ref("202", "9999")
        assertEquals(Outcome.Err(ProviderError.NotFound), editTwo.rename(gone, "x"))
        assertEquals(Outcome.Err(ProviderError.NotFound), editTwo.delete(gone))
        assertEquals(Outcome.Err(ProviderError.NotFound), editTwo.add(gone, listOf(track("1"))))
        assertEquals(Outcome.Err(ProviderError.NotFound), editOne.setPublic(gone, true))
        assertEquals(Outcome.Err(ProviderError.NotFound), editOne.remove(gone, listOf(slot(0, "1"))))
        assertEquals(Outcome.Err(ProviderError.NotFound), editOne.move(gone, slot(0, "1"), 1))
        assertTrue(server.writes.isEmpty())
    }

    // endregion

    // region The signal

    @Test
    fun changesTicksForTheAccountWrittenAndNotTheOther() = runBlocking {
        val oneBefore = providerOf(one).changes.value
        val twoBefore = providerOf(two).changes.value

        editTwo.rename(listTwo, "Again")
        assertEquals(twoBefore + 1, providerOf(two).changes.value)
        assertEquals("the context account's signal did not move", oneBefore, providerOf(one).changes.value)

        editOne.setPublic(listOne, true)
        assertEquals(oneBefore + 1, providerOf(one).changes.value)
        assertEquals(twoBefore + 1, providerOf(two).changes.value)
    }

    @Test
    fun everyWriteTicksOnceAfterItIsDone() = runBlocking {
        val provider = providerOf(two)
        val start = provider.changes.value

        val created = (editTwo.create("Signals", emptyList()) as Outcome.Ok).value.ref
        assertEquals(start + 1, provider.changes.value)
        editTwo.add(created, listOf(track("3")))
        assertEquals(start + 2, provider.changes.value)
        editTwo.move(created, slot(0, "3"), 0)
        assertEquals("a move to the same place wrote nothing", start + 2, provider.changes.value)
        editTwo.rename(created, "Signals 2")
        editTwo.setPublic(created, true)
        editTwo.remove(created, listOf(slot(0, "3")))
        editTwo.delete(created)
        assertEquals(start + 6, provider.changes.value)
    }

    @Test
    fun aRefusedAConflictingOrEmptyWriteDoesNotTick() = runBlocking {
        val provider = providerOf(one)
        val start = provider.changes.value

        assertEquals(Outcome.Ok(0), editOne.add(listOne, listOf(track("1"))))
        assertEquals(Outcome.Err(ProviderError.Conflict), editOne.remove(listOne, listOf(slot(0, "2"))))
        server.failChange = IOException("offline")
        editOne.add(listOne, listOf(track("3")))
        server.failChange = null
        editOne.rename(ref("101", "9999"), "x")

        assertEquals(start, provider.changes.value)
    }

    /** 5a-5 row 7: an open Playlists page or playlist follows a change made on another device. */
    @Test
    fun aRefreshThatFindsAnotherListTicksOnce() = runBlocking {
        val before = providerOf(two).changes.value
        val contextBefore = providerOf(one).changes.value
        server.list("202").title = "Renamed elsewhere"

        repository.refresh(two)

        assertEquals(before + 1, providerOf(two).changes.value)
        assertEquals(contextBefore, providerOf(one).changes.value)
        repository.refresh(two)
        assertEquals("the same list again is silent", before + 1, providerOf(two).changes.value)

        // The account in context too: its page is the same catalog page now
        server.list("101").tracks += "3" to "300"
        repository.refresh(one)
        assertEquals(contextBefore + 1, providerOf(one).changes.value)
    }

    @Test
    fun aRefreshIsAReadAndDoesNotTick() = runBlocking {
        val start = providerOf(two).changes.value
        repository.refresh(two)
        repository.playlistsForRead(two)
        assertEquals(start, providerOf(two).changes.value)
    }

    @Test
    fun theSignalIsOnePerAccountWhateverProviderInstanceAsksForIt() = runBlocking {
        val before = repository.changesOf(two).value
        editTwo.rename(listTwo, "Shared")
        assertEquals(before + 1, providerOf(two).changes.value)
        assertEquals(before + 1, repository.changesOf(two).value)
    }

    // endregion

    // region New playlists are private

    @Test
    fun aNewPlaylistIsCreatedPrivateAndTheVisibilityIsSentExplicitly() = runBlocking {
        val bodies = mutableListOf<String>()
        val wire = Interceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith("/playlists/create")) {
                bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            }
            val body = when {
                request.url.encodedPath.endsWith("/playlists/create") -> """{"result":{"kind":7,"title":"T","revision":1,"visibility":"private"}}"""
                else -> """{"result":[]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
        val api = Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(OkHttpClient.Builder().addInterceptor(wire).build())
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(YandexMusicApi::class.java)
        val wireClients = FixedYandexClients(api)
        val wireRepository = UserPlaylistsRepository(wireClients, LibraryRepository(wireClients, auth, cache), cache)

        wireRepository.create(two, "T")

        assertEquals(listOf("title=T&visibility=private"), bodies)
    }

    @Test
    fun theCapabilitysCreateSendsPrivate() = runBlocking {
        editTwo.create("Hidden", emptyList())
        editOne.create("Hidden too", emptyList())
        assertEquals(listOf("private", "private"), server.createdVisibility)
    }

    // endregion

    // region Another account's list is read fresh

    @Test
    fun anotherAccountsListIsReadFromTheServerAndNotOnlyFromItsCache() = runBlocking {
        // The set-up's own refresh counted as a read: start as an app that has only its cache
        repository.resetForAccountChange()
        val clock = Clock().also { repository.now = it::now }
        server.lists += FakeList("202", "2010", "Added elsewhere")

        val shown = (providerOf(two).library.playlists() as Outcome.Ok).value
        assertEquals(setOf("Second", "Added elsewhere"), shown.map { it.title }.toSet())

        val asked = server.listCalls("202")
        providerOf(two).library.playlists()
        providerOf(two).browse.playlists(null)
        assertEquals("reads close together share the request", asked, server.listCalls("202"))

        server.list("202").title = "Second, again"
        clock.advance(25_000)
        assertEquals("Second, again", (providerOf(two).library.playlists() as Outcome.Ok).value.first { it.ref == listTwo }.title)
        assertEquals(asked + 1, server.listCalls("202"))
    }

    @Test
    fun aCreateForAnAccountNeverLoadedKeepsItsOtherPlaylists() = runBlocking {
        // A repository that has never seen either list: nothing in memory, nothing cached
        listOf(one, two).forEach { cache.clearUserCache(it.value) }
        val fresh = UserPlaylistsRepository(clients, library, cache)
        val clock = Clock().also { fresh.now = it::now }
        val provider = YandexProvider(two, NoStreams, library, fresh, SearchRepository(clients), CatalogRepository(clients))

        val created = (provider.playlistEdit.create("Brand new", emptyList()) as Outcome.Ok).value

        assertEquals("the list is the whole list at once", setOf("Brand new", "Second"), fresh.playlistsFor(two).map { it.title }.toSet())
        assertEquals(setOf("Brand new", "Second"), (provider.library.playlists() as Outcome.Ok).value.map { it.title }.toSet())
        assertEquals("Brand new", created.title)
        assertEquals("cached whole", 2, cache.loadUserPlaylists(two.value).size)
        clock.advance(1)
    }

    @Test
    fun aCreateThatCouldNotLoadTheListMakesTheNextReadRefresh() = runBlocking {
        listOf(one, two).forEach { cache.clearUserCache(it.value) }
        val fresh = UserPlaylistsRepository(clients, library, cache)
        val clock = Clock().also { fresh.now = it::now }
        val provider = YandexProvider(two, NoStreams, library, fresh, SearchRepository(clients), CatalogRepository(clients))
        // A read just happened and failed (offline): the throttle is running
        server.failList = true
        fresh.playlistsForRead(two)
        assertEquals(emptyList<String>(), fresh.playlistsFor(two).map { it.title })

        provider.playlistEdit.create("Brand new", emptyList())
        assertEquals("only the new one is known so far", listOf("Brand new"), fresh.playlistsFor(two).map { it.title })

        server.failList = false
        clock.advance(1_000) // well inside the 20 s window
        val shown = (provider.library.playlists() as Outcome.Ok).value
        assertEquals(setOf("Brand new", "Second"), shown.map { it.title }.toSet())
    }

    @Test
    fun theContextAccountsListIsNotRefreshedByAReadAndOpeningAPlaylistReadsItsTracks() = runBlocking {
        val clock = Clock().also { repository.now = it::now }
        val asked = server.listCalls("101")

        clock.advance(60_000)
        assertEquals(1, (providerOf(one).library.playlists() as Outcome.Ok).value.size)
        assertEquals(asked, server.listCalls("101"))

        val opened = (providerOf(two).catalog.playlist(listTwo) as Outcome.Ok).value
        assertEquals(listOf("5", "6"), opened.tracks.map { it.ref.id })
    }

    @Test
    fun offlineAnotherAccountsListFallsBackToItsCache() = runBlocking {
        val clock = Clock().also { repository.now = it::now }
        server.offline = true
        clock.advance(60_000)

        val shown = (providerOf(two).library.playlists() as Outcome.Ok).value

        assertEquals(listOf("Second"), shown.map { it.title })
    }

    // endregion

    // region Fixtures

    private fun ref(uid: String, kind: String) = MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "$uid:$kind")

    private fun kindOf(ref: MediaRef) = ref.id.substringAfter(':')

    private fun slot(index: Int, trackId: String) = PlaylistSlot(index, TrackRef.yandex(trackId).ref)

    /** A track as the screens hold it. */
    private fun track(id: String): Track = dtoOf(id).toTrack()

    private fun dtoOf(id: String) = TrackDetailsDto(
        id = JsonPrimitive(id),
        title = "Track $id",
        artists = listOf(ArtistDto(name = "Artist")),
        albums = listOf(TrackAlbumDto(JsonPrimitive("${id}00")))
    )

    private class Clock {
        private var t = 1_000_000L
        fun now() = t
        fun advance(ms: Long) { t += ms }
    }

    private object NoStreams : StreamResolver {
        override fun cached(track: TrackRef): ResolvedStream? = null
        override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
        override fun invalidate(track: TrackRef) = Unit
    }

    private class FakeList(val uid: String, val kind: String, var title: String) {
        var revision = 10
        var visibility = "private"
        val tracks = mutableListOf<Pair<String, String>>()
        fun trackIds() = tracks.map { it.first }
    }

    /** Playlists per user; `change-relative` is applied like the real API. [writes]: "<uid> <what>". */
    private inner class FakeServer : YandexMusicApi by unimplemented() {
        val lists = mutableListOf(
            FakeList("101", "1003", "Мой плейлист").apply { tracks += listOf("1" to "100", "2" to "200") },
            FakeList("202", "2003", "Second").apply { tracks += listOf("5" to "500", "6" to "600") }
        )
        val writes = mutableListOf<String>()
        val diffs = mutableListOf<String>()
        val createdVisibility = mutableListOf<String>()
        private val calls = mutableMapOf<String, Int>()
        var failChange: Exception? = null
        var failRename: Exception? = null
        var offline = false
        var failList = false

        fun list(uid: String, kind: String? = null) = lists.first { it.uid == uid && (kind == null || it.kind == kind) }
        fun has(uid: String, kind: String) = lists.any { it.uid == uid && it.kind == kind }
        fun listCalls(uid: String) = calls[uid] ?: 0

        private fun check() {
            if (offline) throw IOException("offline")
        }

        private fun dto(list: FakeList, withTracks: Boolean) = UserPlaylistDto(
            uid = JsonPrimitive(list.uid.toLong()),
            kind = JsonPrimitive(list.kind.toInt()),
            title = list.title,
            trackCount = list.tracks.size,
            revision = list.revision,
            visibility = list.visibility,
            tracks = if (withTracks) list.tracks.map { (id, album) ->
                PlaylistTrackDto(id = JsonPrimitive(id.toInt()), albumId = JsonPrimitive(album.toInt()), track = dtoOf(id))
            } else emptyList()
        )

        override suspend fun getUserPlaylists(userId: String): ResponseWrapper<List<UserPlaylistDto>> {
            check()
            if (failList) throw IOException("list unavailable")
            calls[userId] = listCalls(userId) + 1
            return ResponseWrapper(result = lists.filter { it.uid == userId }.map { dto(it, false) })
        }

        override suspend fun getUserPlaylist(userId: String, kind: String): ResponseWrapper<UserPlaylistDto> {
            check()
            return ResponseWrapper(result = dto(list(userId, kind), true))
        }

        override suspend fun getTracksMetadata(trackIds: List<String>) = ResponseWrapper(result = trackIds.map { dtoOf(it) })

        override suspend fun changePlaylist(userId: String, kind: String, diff: String, revision: Int): ResponseWrapper<UserPlaylistDto> {
            check()
            failChange?.let { throw it }
            val list = list(userId, kind)
            check(revision == list.revision) { "wrong revision" }
            writes += "$userId change $kind"
            diffs += diff
            for (op in json.parseToJsonElement(diff).jsonArray.map { it.jsonObject }) {
                when (op["op"]!!.jsonPrimitive.content) {
                    "insert" -> op["tracks"]!!.jsonArray.reversed().forEach { t ->
                        val o = t.jsonObject
                        list.tracks.add(op["at"]!!.jsonPrimitive.int, o["id"]!!.jsonPrimitive.content to o["albumId"]!!.jsonPrimitive.content)
                    }
                    "delete" -> repeat(op["to"]!!.jsonPrimitive.int - op["from"]!!.jsonPrimitive.int) {
                        list.tracks.removeAt(op["from"]!!.jsonPrimitive.int)
                    }
                }
            }
            list.revision++
            return ResponseWrapper(result = dto(list, false))
        }

        override suspend fun createPlaylist(userId: String, title: String, visibility: String): ResponseWrapper<UserPlaylistDto> {
            check()
            writes += "$userId create"
            createdVisibility += visibility
            val list = FakeList(userId, "${4000 + lists.size}", title).apply { this.visibility = visibility; revision = 1 }
            lists += list
            return ResponseWrapper(result = dto(list, false))
        }

        override suspend fun renamePlaylist(userId: String, kind: String, title: String): ResponseWrapper<UserPlaylistDto> {
            check()
            failRename?.let { throw it }
            val list = list(userId, kind)
            writes += "$userId rename $kind"
            list.title = title
            list.revision++
            return ResponseWrapper(result = dto(list, false))
        }

        override suspend fun setPlaylistVisibility(userId: String, kind: String, value: String): ResponseWrapper<UserPlaylistDto> {
            check()
            val list = list(userId, kind)
            writes += "$userId visibility $kind"
            list.visibility = value
            list.revision++
            return ResponseWrapper(result = dto(list, false))
        }

        override suspend fun deletePlaylist(userId: String, kind: String): ResponseWrapper<JsonElement> {
            check()
            writes += "$userId delete $kind"
            lists.removeAll { it.uid == userId && it.kind == kind }
            return ResponseWrapper(result = JsonPrimitive("ok"))
        }
    }

    // endregion
}

/** An implementation whose every call fails; delegate to it and override only what a test needs. */
private inline fun <reified T : Any> unimplemented(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        throw UnsupportedOperationException("Not faked: ${method.name}")
    } as T
