package org.tegro.yamp.data.download

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager.ResolvedStream
import org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality
import org.tegro.yamp.data.player.fakes.FakeSettingsRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.main.FakePlaylistProvider
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.Catalog
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream as ProviderStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.TrackRef
import java.io.File

/**
 * docs/downloads.md, steps 4–5 (queue, Stop / Remove, Plus, refresh, followed edits): the queue is the index's queued rows, first
 * come, first served over every account and item, one file at a time; Stop lets the file in progress finish, Remove discards it;
 * a Plus-blocked row waits and holds nobody; a refresh is all-or-nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ItemDownloadsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("items")
    private val tracksDir = File(context.filesDir, "tracks")

    private val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val atOnce = java.util.concurrent.atomic.AtomicInteger()
    private val mostAtOnce = java.util.concurrent.atomic.AtomicInteger()
    private val files = Interceptor { chain ->
        mostAtOnce.accumulateAndGet(atOnce.incrementAndGet(), ::maxOf)
        Thread.sleep(3)
        fetched += chain.request().url.encodedPath.removePrefix("/")
        atOnce.decrementAndGet()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(64) { 7 }.toResponseBody("audio/mpeg".toMediaType())).build()
    }

    private val unwilling = mutableSetOf<String>()
    private val refusedByService = mutableSetOf<AccountId>()
    private var online = true
    private var onResolve: suspend (String, AccountId) -> Unit = { _, _ -> }
    private fun login(account: AccountId) = if (account == f.idA) "anna" else "boris"

    private val resolver = DownloadResolver { id, account ->
        onResolve(id, account)
        when {
            account in refusedByService -> DownloadLink.Refused
            id in unwilling -> DownloadLink.None
            else -> DownloadLink.Stream(ResolvedStream("https://files.example/${login(account)}/$id", StreamQuality("mp3", 320), StreamQuality("mp3", 192)))
        }
    }

    private val blockedKeys = MutableStateFlow<Set<String>>(emptySet())
    private val plusGate = object : PlusGate {
        override val blocked: StateFlow<Set<String>> = blockedKeys
    }
    private val prefs = context.getSharedPreferences("items_test", Context.MODE_PRIVATE)
    private val activity = DownloadActivity { prefs }
    private val accounts = FakeDownloadAccounts()
    private val provider = FakePlaylistProvider(f.idA)
    private val providers = mutableMapOf<AccountId, MusicProvider>()
    private val queued = java.util.concurrent.atomic.AtomicInteger()

    private lateinit var downloads: TrackDownloadManager
    private lateinit var index: DownloadIndex
    private lateinit var items: ItemDownloads
    private lateinit var cleanup: DownloadCleanup
    private val settings = FakeSettingsRepository()
    private val savedLikes = LikesReader { account -> LikesRead.Ok(emptySet()).also { account.value } }

    @Before
    fun setUp(): Unit = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        tracksDir.deleteRecursively()
        prefs.edit().clear().commit()
        f.clean()
        providers[f.idA] = provider
        index = inMemoryDownloadIndex(context)
        downloads = TrackDownloadManager(context, OkHttpClient.Builder().addInterceptor(files).build(), index = index)
        accounts.yandex = listOf(f.idA, f.idB)
        cleanup = cleanupOf(index, downloads, savedLikes, accounts, FakeCache(), leaving = activity::isLeaving)
        items = ItemDownloads(
            index, downloads, cleanup, activity, accounts, plusGate, resolver, f.registry, f.jellyfinClients,
            ItemExpansion { providers[it] }, settings, PlaybackGate.Open, { online }, { queued.incrementAndGet() }
        )
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        f.clean()
    }

    private fun track(id: String) = DownloadTrack(id, "yandex:track:$id", "T$id", "Artist")
    private fun tracks(vararg ids: String) = ids.map(::track)
    private fun spec(account: AccountId, type: String, ref: String, title: String = ref) = ItemSpec(account, type, ref, title)
    private fun saved() = tracksDir.listFiles { file -> file.extension == "mp3" }.orEmpty().map { it.nameWithoutExtension }.sorted()
    private suspend fun album(account: AccountId, ref: String, vararg ids: String) =
        items.start(spec(account, Downloads.ALBUM, ref), tracks(*ids), replace = true, requeue = true, userAsked = true)!!

    private fun state(origin: Long) = items.itemsNow().first { it.id == origin }

    @Test
    fun aStaleConfirmationCannotCreateAnItemForANewSessionOfTheSameUser() = runBlocking {
        val captured = activity.generation(f.idA)
        activity.leaving(listOf(f.idA))
        activity.left(listOf(f.idA))
        assertNull(items.start(ItemSpec.likes(f.idA), tracks("1"), false, true, true, generation = captured))
        assertTrue(items.itemsNow().isEmpty())
    }

    @Test
    fun aSharedRetryUsesTheRequestingHolderThenFallsBackToAnotherRealHolder() = runBlocking {
        album(f.idA, "yandex:album:1", "1", "2")
        val other = album(f.idB, "yandex:album:2", "1", "2")
        unwilling += setOf("1", "2")
        items.drain()
        unwilling.clear()
        items.retry(other, "1")
        items.drain()
        items.retry(other, "2")
        blockedKeys.value = setOf(f.idB.value)
        items.drain()
        assertEquals(listOf("boris/1", "anna/2"), fetched.toList())
    }

    @Test
    fun theQueueIsFirstComeFirstServedOverEveryAccountAndKindOfItemOneFileAtATime() = runBlocking {
        album(f.idA, "yandex:album:1", "1", "2")
        items.start(spec(f.idB, Downloads.PLAYLIST, "yandex:playlist:9"), tracks("3"), replace = true, requeue = true, userAsked = true)
        items.startSong(f.idA, track("4"))

        val outcome = items.drain()

        assertEquals("the single song waits behind the large item; nothing jumps ahead", listOf("anna/1", "anna/2", "boris/3", "anna/4"), fetched.toList())
        assertEquals(DownloadOutcome(done = 4, failed = 0), outcome)
        assertEquals(1, mostAtOnce.get())
        assertEquals(3, queued.get())
    }

    @Test
    fun stopLetsTheFileInProgressFinishAndKeepsItTheRestWaitsForTheNextStartOrPull() = runBlocking {
        val origin = album(f.idA, "yandex:album:1", "1", "2", "3")
        onResolve = { id, _ -> if (id == "1") items.stop(origin) }
        items.drain()

        assertEquals("the file in progress finished and stays", listOf("1"), saved())
        assertEquals(listOf("anna/1"), fetched.toList())
        val stopped = state(origin)
        assertTrue("its first run is over", stopped.firstRunEnded)
        assertFalse("a stopped item has nothing pending: later Cancels just stop", stopped.cancelAsks)
        assertEquals(2, stopped.failed)

        onResolve = { _, _ -> }
        items.requeue()
        items.drain()
        assertEquals(listOf("1", "2", "3"), saved())
    }

    @Test
    fun removeDiscardsTheFileInProgressAndLeavesWhatAnotherItemHolds() = runBlocking {
        val origin = album(f.idA, "yandex:album:1", "1", "2")
        onResolve = { id, _ -> if (id == "1") items.remove(origin) }
        items.drain()
        assertEquals("the file in progress was discarded", emptyList<String>(), saved())
        assertTrue(items.itemsNow().isEmpty())

        // The same track held by another item of another account: removing one keeps the file
        val a = album(f.idA, "yandex:album:2", "5")
        album(f.idB, "yandex:album:3", "5")
        onResolve = { id, _ -> if (id == "5") items.remove(a) }
        items.drain()
        assertEquals(listOf("5"), saved())
    }

    @Test
    fun removingAnItemReleasesItsCoverFileOnlyWhenNoOtherItemUsesIt() = runBlocking {
        // 5c-4: two items of two accounts with the one image; the file stays while one of them is there
        val dir = File(context.cacheDir, "items-covers").apply { deleteRecursively() }
        val image = Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(ByteArray(90) { 3 }.toResponseBody("image/jpeg".toMediaType())).build()
        }
        val store = CoverStore(dir, OkHttpClient.Builder().addInterceptor(image).build())
        CoverCleanup(index, store, {}, {})
        val cover = "https://srv.example/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}"
        val a = items.start(ItemSpec(f.idA, Downloads.ALBUM, "yandex:album:1", "A", coverUrl = cover), tracks("1"), replace = true, requeue = true, userAsked = true)!!
        val b = items.start(ItemSpec(f.idB, Downloads.ALBUM, "yandex:album:2", "B", coverUrl = cover), tracks("2"), replace = true, requeue = true, userAsked = true)!!
        CoverSync(index, store).run()
        assertEquals(1, dir.list()!!.size)

        items.remove(a)
        assertEquals("the other item still shows it", 1, dir.list()!!.size)

        items.remove(b)
        assertEquals("the last one took it", 0, dir.list()!!.size)
    }

    @Test
    fun aBlockedAccountsQueuedRowsWaitWithoutFailingAndDoNotHoldTheQueue() = runBlocking {
        val a = album(f.idA, "yandex:album:1", "1", "2")
        album(f.idB, "yandex:album:2", "3")
        blockedKeys.value = setOf(f.idA.value)

        val outcome = items.drain()

        assertEquals(listOf("boris/3"), fetched.toList())
        assertEquals("nothing is failed", DownloadOutcome(done = 1, failed = 0), outcome)
        assertEquals(2, state(a).pending)
        blockedKeys.value = emptySet()
        items.drain()
        assertEquals(listOf("1", "2", "3"), saved())
    }

    @Test
    fun aNewDownloadForAnAccountWithoutPlusIsRefusedAndWritesNothing() = runBlocking {
        blockedKeys.value = setOf(f.idA.value)
        assertNull(items.start(spec(f.idA, Downloads.ALBUM, "yandex:album:1"), tracks("1"), replace = true, requeue = true, userAsked = true))
        assertTrue(items.itemsNow().isEmpty())
        assertEquals(0, queued.get())
    }

    @Test
    fun aRefusalByTheServiceSkipsTheAccountAndNeverFailsTheRow() = runBlocking {
        val origin = album(f.idA, "yandex:album:1", "1")
        refusedByService += f.idA
        val outcome = items.drain()
        assertEquals(DownloadOutcome(0, 0), outcome)
        assertEquals(1, state(origin).pending)
        assertEquals(0, state(origin).failed)
    }

    @Test
    fun offlineLeavesTheRowQueuedAndAsksForARetryAnyOtherErrorFailsIt() = runBlocking {
        val origin = album(f.idA, "yandex:album:1", "1", "2")
        unwilling += "1"
        online = false
        val outcome = items.drain()
        assertTrue("the worker is asked to come back", outcome.failed > 0)
        assertEquals("no connection is no failure", 0, state(origin).failed)
        assertEquals(2, state(origin).pending)

        online = true
        items.drain()
        assertEquals("any other error fails the row", 1, state(origin).failed)
        assertEquals(listOf("2"), saved())
    }

    @Test
    fun cancelAsksOnlyInAFirstRunAndASongAddedLaterDoesNotAskAgain() = runBlocking {
        val origin = album(f.idA, "yandex:album:1", "1", "2")
        assertTrue(state(origin).cancelAsks)
        items.drain()
        assertTrue(state(origin).firstRunEnded)

        // A refresh or an edit adds a song after the first run: Cancel just stops it
        items.start(spec(f.idA, Downloads.ALBUM, "yandex:album:1"), tracks("1", "2", "3"), replace = true, requeue = false, userAsked = false)
        assertEquals(1, state(origin).pending)
        assertFalse(state(origin).cancelAsks)
    }

    @Test
    fun aWholeItemAbsorbsEarlierSongsOnlyWhenEverySongHasDownloaded() = runBlocking {
        items.startSong(f.idA, track("1"))
        items.drain()
        unwilling += "2"
        val origin = album(f.idA, "yandex:album:1", "1", "2")
        items.drain()
        assertEquals("a failed song: nothing is absorbed", 1, items.itemsNow().count { it.origin.type == Downloads.SONG })
        assertEquals("the earlier song's file is reused, never fetched again", listOf("anna/1"), fetched.toList())

        unwilling.clear()
        items.requeue()
        items.drain()
        assertEquals("finished: the single-song entry goes", 0, items.itemsNow().count { it.origin.type == Downloads.SONG })
        assertEquals(2, state(origin).done)
    }

    // --- Settings → Storage → Downloads (5a-6, step 6) ---

    @Test
    fun aSongTheAccountsLikesDownloadHoldsHasNoRowOfItsOwnUntilTheUnlikeAndOtherAccountsKeepTheirs() = runBlocking {
        val likes = items.start(ItemSpec.likes(f.idA), tracks("1", "2"), replace = true, requeue = true, userAsked = true)!!
        val song = items.startSong(f.idA, track("1"))!!
        val others = items.startSong(f.idB, track("1"))!!
        items.drain()

        assertTrue("A's likes hold the song: its Song row is hidden", state(song).likeHeld)
        assertFalse("B's likes do not: its row stays", state(others).likeHeld)
        assertFalse(state(likes).likeHeld)

        // The unlike: the track leaves A's likes download and the Song row comes back
        items.start(ItemSpec.likes(f.idA), tracks("2"), replace = true, requeue = false, userAsked = false)
        assertFalse(state(song).likeHeld)
    }

    @Test
    fun aSongWithNoLikesDownloadHasItsRowEvenWhenHeartedBecauseTheHeartAloneBlocksNothing() = runBlocking {
        val song = items.startSong(f.idA, track("1"))!!
        items.drain()
        assertFalse(state(song).likeHeld)
    }

    @Test
    fun theDetailsListsEveryMemberInItsOrderWithItsStateAndRetryQueuesOnlyTheFailedOne() = runBlocking {
        unwilling += "2"
        val origin = album(f.idA, "yandex:album:1", "3", "2", "1")
        items.drain()

        val rows = items.membersOf(origin)
        assertEquals(listOf("3", "2", "1"), rows.map { it.trackId })
        assertEquals(listOf(Downloads.DONE, Downloads.FAILED, Downloads.DONE), rows.map { it.state })
        assertTrue("sizes are the bytes on disk", rows.filter { it.state == Downloads.DONE }.all { it.bytes > 0 })

        unwilling.clear()
        val before = queued.get()
        items.retry(origin + 1L, "2")
        assertEquals("not this origin's member", before, queued.get())
        items.retry(origin, "2")
        assertEquals("the worker starts", before + 1, queued.get())
        items.drain()
        assertEquals(listOf(Downloads.DONE, Downloads.DONE, Downloads.DONE), items.membersOf(origin).map { it.state })
        // A song that did not fail is not queued again
        items.retry(origin, "1")
        assertEquals(before + 1, queued.get())
    }

    @Test
    fun removeAllDeletesEveryFileLikedOnesTooDropsEveryAccountsReasonsAndSwitchesAutoDownloadOffForThoseWithALikesItem() = runBlocking {
        items.start(ItemSpec.likes(f.idB), tracks("3"), replace = true, requeue = true, userAsked = true)
        album(f.idA, "yandex:album:1", "1", "2")
        items.startSong(f.idA, track("3"))
        settings.setAccountAutoDownload(f.idB.value, true)
        settings.setAccountAutoDownload(f.idA.value, true)
        items.drain()
        assertEquals(listOf("1", "2", "3"), saved())
        assertEquals(listOf(f.idB), items.likersNow())

        items.removeAll()

        assertEquals(emptyList<String>(), saved())
        assertTrue(items.itemsNow().isEmpty())
        assertEquals("only the account with a likes item", false, settings.accountAutoDownloads.value[org.tegro.yamp.domain.repository.SettingsRepository.accountAutoDownloadKey(f.idB.value)])
        assertEquals(true, settings.accountAutoDownloads.value[org.tegro.yamp.domain.repository.SettingsRepository.accountAutoDownloadKey(f.idA.value)])
    }

    // --- refresh ---

    private suspend fun playlist(vararg ids: String) = provider.seed("Road", *ids)

    private suspend fun downloadPlaylist(ref: MediaRef, vararg ids: String) =
        items.start(spec(f.idA, Downloads.PLAYLIST, ref.value, "Road"), tracks(*ids), replace = true, requeue = true, userAsked = true)!!

    @Test
    fun aRefreshAddsNewTracksAndReleasesTheOnesTheServiceDroppedFromACompleteAnswer() = runBlocking {
        val list = playlist("1", "2")
        downloadPlaylist(list.ref, "1", "2")
        items.drain()
        provider.changeElsewhere(list.ref, listOf("2", "3"))

        items.refresh(f.idA, Downloads.PLAYLIST, requeue = false)
        items.drain()

        assertEquals(listOf("2", "3"), index.memberIdsOf(items.itemsNow().single().id))
        assertEquals("a Yandex file with no key is deleted as an implicit loss", listOf("2", "3"), saved())
    }

    @Test
    fun aFailedOrDeletedReadChangesNothingExceptASuccessfulNotFoundForAPlaylist() = runBlocking {
        val list = playlist("1")
        val origin = downloadPlaylist(list.ref, "1")
        items.drain()
        providers.remove(f.idA)
        items.refresh(f.idA, requeue = false)
        assertEquals("no provider: no answer, nothing removed", 1, items.itemsNow().size)
        assertEquals(listOf("1"), saved())

        providers[f.idA] = provider
        provider.changeElsewhere(list.ref, emptyList())
        // An empty but successful answer is a complete list: the track leaves, the item stays
        items.refresh(f.idA, requeue = false)
        assertEquals(emptyList<String>(), index.memberIdsOf(origin))
        assertEquals(1, items.itemsNow().size)
    }

    @Test
    fun aPlaylistTheServiceNoLongerHasGoesWithItsFiles() = runBlocking {
        val list = playlist("1")
        downloadPlaylist(list.ref, "1")
        items.drain()
        provider.delete(list.ref)

        items.refresh(f.idA, Downloads.PLAYLIST, requeue = false)

        assertTrue(items.itemsNow().isEmpty())
        assertEquals(emptyList<String>(), saved())
    }

    @Test
    fun aRefreshNeverBringBackARemovedItem() = runBlocking {
        val list = playlist("1")
        val origin = downloadPlaylist(list.ref, "1")
        items.remove(origin)
        items.refresh(f.idA, requeue = true)
        assertTrue(items.itemsNow().isEmpty())
    }

    // --- an incomplete or stale answer never reads as "removed" ---

    /** A provider whose ordinary reads give what a copy saved earlier says and whose fresh reads give what the test sets. */
    private inner class SourceProvider : MusicProvider {
        override val account: AccountId = f.idA
        var savedPlaylist: List<Track> = emptyList()
        var freshPlaylist: Outcome<List<Track>> = Outcome.Err(ProviderError.Network)
        var page: Outcome<ArtistPage> = Outcome.Err(ProviderError.Network)
        val releases = mutableMapOf<MediaRef, Outcome<Album>>()

        override val streams = object : StreamResolver {
            override fun cached(track: TrackRef): ProviderStream? = null
            override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ProviderStream> = Outcome.Err(ProviderError.NotFound)
            override fun invalidate(track: TrackRef) = Unit
        }
        override val library = object : Library {
            override suspend fun likedTracks(): Outcome<List<Track>> = Outcome.Ok(emptyList())
            override suspend fun playlists() = Outcome.Ok(emptyList<org.tegro.yamp.domain.media.Playlist>())
            override suspend fun playlistTracks(playlist: MediaRef): Outcome<List<Track>> = Outcome.Ok(savedPlaylist)
            override suspend fun playlistTracksFresh(playlist: MediaRef): Outcome<List<Track>> = freshPlaylist
        }
        override val catalog = object : Catalog {
            override suspend fun album(album: MediaRef): Outcome<Album> = releases[album] ?: Outcome.Err(ProviderError.NotFound)
            override suspend fun artist(artist: MediaRef): Outcome<ArtistPage> = page
            override suspend fun albumFresh(album: MediaRef): Outcome<Album> = releases[album] ?: Outcome.Err(ProviderError.NotFound)
            override suspend fun artistFresh(artist: MediaRef): Outcome<ArtistPage> = page
        }
    }

    private fun yTrack(id: String) = Track(TrackRef.yandex(id), "T$id", emptyList(), null, null, null, explicit = false)

    @Test
    fun aSavedPlaylistCopyLackingANewerTrackNeverRemovesTheMember() = runBlocking {
        val source = SourceProvider().also { providers[f.idA] = it }
        val ref = MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "p1")
        val origin = downloadPlaylist(ref, "1", "2")
        items.drain()
        // The copy saved earlier has only track 1; the service could not be asked: the member 2 stays
        source.savedPlaylist = listOf(yTrack("1"))
        items.refresh(f.idA, Downloads.PLAYLIST, requeue = false)
        assertEquals(listOf("1", "2"), index.memberIdsOf(origin))
        assertEquals(listOf("1", "2"), saved())
        // The service's own list of this call: now it counts, and a newer track joins
        source.freshPlaylist = Outcome.Ok(listOf(yTrack("1"), yTrack("2"), yTrack("3")))
        items.refresh(f.idA, Downloads.PLAYLIST, requeue = false)
        assertEquals(listOf("1", "2", "3"), index.memberIdsOf(origin))
    }

    private fun release(id: String, vararg tracks: String) = MediaRef(MediaRef.PROVIDER_YANDEX, "album", id) to
        Outcome.Ok(Album(MediaRef(MediaRef.PROVIDER_YANDEX, "album", id), "A$id", emptyList(), null, 2001, tracks.size, tracks = tracks.map(::yTrack)))

    private fun artistPage(complete: Boolean, vararg releaseIds: String) = ArtistPage(
        artist = Artist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9"), "Band", null), popularTracks = emptyList(),
        albums = releaseIds.map { Album(MediaRef(MediaRef.PROVIDER_YANDEX, "album", it), "A$it", emptyList(), null, 2001, 1) },
        releasesComplete = complete
    )

    private suspend fun downloadArtist(vararg ids: String) = items.start(
        ItemSpec(f.idA, Downloads.ARTIST, "yandex:artist:9", "Band", expand = Downloads.EXPAND_ALBUMS),
        tracks(*ids), replace = true, requeue = true, userAsked = true
    )!!

    @Test
    fun aTruncatedReleaseListNeverRemovesMembersButStillAddsWhatItHas() = runBlocking {
        val source = SourceProvider().also { providers[f.idA] = it }
        val origin = downloadArtist("1", "2")
        items.drain()
        listOf(release("r1", "1", "3")).forEach { (ref, album) -> source.releases[ref] = album }
        // Release r2 (track 2) is missing from a list the service cut short
        source.page = Outcome.Ok(artistPage(complete = false, "r1"))
        items.refresh(f.idA, Downloads.ARTIST, requeue = false)
        assertEquals("nothing is taken away, the new track is added", listOf("1", "2", "3"), index.memberIdsOf(origin).sorted())
        assertEquals(listOf("1", "2"), saved())

        // The same answer, whole this time: what the artist no longer has leaves
        source.page = Outcome.Ok(artistPage(complete = true, "r1"))
        items.refresh(f.idA, Downloads.ARTIST, requeue = false)
        assertEquals(listOf("1", "3"), index.memberIdsOf(origin).sorted())
    }

    @Test
    fun aReleaseThatFailedToLoadNeverRemovesMembers() = runBlocking {
        val source = SourceProvider().also { providers[f.idA] = it }
        val origin = downloadArtist("1", "2")
        items.drain()
        listOf(release("r1", "1")).forEach { (ref, album) -> source.releases[ref] = album }
        // r2 fails to load (no entry: not found), the page itself claims to be whole
        source.page = Outcome.Ok(artistPage(complete = true, "r1", "r2"))
        items.refresh(f.idA, Downloads.ARTIST, requeue = false)
        assertEquals(listOf("1", "2"), index.memberIdsOf(origin).sorted())
    }

    @Test
    fun theSizeIsDurationTimesTheRateAndAFileOnTheDeviceCountsNothing() {
        val tracks = listOf(
            DownloadTrack("1", "yandex:track:1", "a", durationMs = 60_000),
            DownloadTrack("2", "yandex:track:2", "b", durationMs = 60_000),
            DownloadTrack("3", "yandex:track:3", "c", durationMs = null)
        )
        val bytes = DownloadEstimate.bytes(tracks, { it == "2" }, 320)
        assertEquals(60_000L * 320 / 8 + DownloadEstimate.UNKNOWN_DURATION_MS * 320 / 8, bytes)
        assertEquals(900, DownloadEstimate.kbps(compatible = false, economy = false))
        assertEquals(192, DownloadEstimate.kbps(compatible = true, economy = true))
        assertTrue(DownloadPlan(1, 0, 10, 20).fits)
        assertFalse(DownloadPlan(1, 0, 30, 20).fits)
    }

    @Test
    fun aDownloadedPlaylistFollowsYampEditsOfItsAccountAtOnceAndOnlyThatAccounts() = runBlocking {
        val list = playlist("1")
        downloadPlaylist(list.ref, "1")
        items.drain()
        val edits = MutableSharedFlow<AccountId>(extraBufferCapacity = 4)
        val triggers = DownloadTriggers(
            LikedDownloads(f.library, f.auth, downloads, resolver, org.tegro.yamp.data.player.SoundMode(kotlinx.coroutines.flow.flowOf(false), {}, { true }, object : org.tegro.yamp.data.player.AccountQualitySource {
                override fun chosen(account: String, metered: Boolean): Boolean? = null
                override fun isMetered() = false
            }), f.registry, FakeSettingsRepository(), plusGate, activity, index, cleanup, items),
            items, index, { edits }, kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        )
        triggers.followEdits()

        provider.changeElsewhere(list.ref, listOf("1", "2"), notify = false)
        edits.emit(f.idA)
        f.await("queued") { runBlocking { index.memberIdsOf(items.itemsNow().single().id) } == listOf("1", "2") }
        items.drain()
        assertEquals(listOf("1", "2"), saved())
        assertEquals(0, items.itemsNow().single().pending)
    }

    private fun triggersWith(coverSync: (CoverSyncWhy) -> Unit, online: () -> kotlinx.coroutines.flow.Flow<Boolean>, settleMs: Long) = DownloadTriggers(
        LikedDownloads(f.library, f.auth, downloads, resolver, org.tegro.yamp.data.player.SoundMode(kotlinx.coroutines.flow.flowOf(false), {}, { true }, object : org.tegro.yamp.data.player.AccountQualitySource {
            override fun chosen(account: String, metered: Boolean): Boolean? = null
            override fun isMetered() = false
        }), f.registry, FakeSettingsRepository(), plusGate, activity, index, cleanup, items),
        items, index, { kotlinx.coroutines.flow.emptyFlow() }, kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined), coverSync, online, settleMs
    )

    @Test
    fun theConnectionComingBackAsksForOneCoverRunOnceItHasSettledAndNotBefore() = runBlocking {
        val network = MutableSharedFlow<Boolean>(extraBufferCapacity = 16)
        val asked = java.util.concurrent.CopyOnWriteArrayList<CoverSyncWhy>()
        val triggers = triggersWith({ asked += it }, { network }, settleMs = 150)
        triggers.followNetwork()
        triggers.followNetwork() // once per process, however often it is called

        network.emit(true)
        Thread.sleep(300)
        assertEquals("online at the start is no return", emptyList<CoverSyncWhy>(), asked.toList())

        // a flapping connection: down and up again, quickly, several times
        repeat(3) {
            network.emit(false)
            Thread.sleep(20)
            network.emit(true)
            Thread.sleep(20)
        }
        assertEquals("not before it has held", emptyList<CoverSyncWhy>(), asked.toList())
        f.await("the cover run is asked for") { asked.isNotEmpty() }
        Thread.sleep(300)
        assertEquals("one request for the whole burst", listOf(CoverSyncWhy.NETWORK_BACK), asked.toList())

        // staying offline asks for nothing; the next return asks again
        network.emit(false)
        Thread.sleep(300)
        assertEquals(1, asked.size)
        network.emit(true)
        f.await("the second return") { asked.size == 2 }
        assertEquals(listOf(CoverSyncWhy.NETWORK_BACK, CoverSyncWhy.NETWORK_BACK), asked.toList())
    }
}
