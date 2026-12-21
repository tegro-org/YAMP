package org.tegro.yamp.data.likes

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.favourites.FavouriteSource
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.data.favourites.FavouriteSync
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.player.DislikeQueue
import org.tegro.yamp.data.player.DislikeUndo
import org.tegro.yamp.data.player.LinkState
import org.tegro.yamp.data.player.ReactionDownloads
import org.tegro.yamp.data.player.TrackReactions
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/**
 * docs/one-page-per-section.md rows 10–14 at [TrackReactions]: a heart names its account, the context account's path is
 * as before (files included), the offline queue of every account goes out when the link is good, and the Undo of a
 * dislike goes to the account it was made in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TrackReactionsAccountTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("reactions")
    private val link = MutableStateFlow(LinkState.NONE)
    private val files = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val queueCalls = mutableListOf<String>()

    private lateinit var reactions: TrackReactions
    private val syncs = FavouriteSyncs()
    private val jellyfinAccount = AccountId.jellyfin("reactions-srv", "alex")

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        f.clean()
        f.synced()
        reactions = TrackReactions(
            f.library, RadioRepository(context), link,
            object : DislikeQueue {
                override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId).also { queueCalls += "disliked $trackId" }
                override fun undoDislike(undo: DislikeUndo) {
                    queueCalls += "back ${undo.trackId}"
                }
            },
            object : ReactionDownloads {
                override suspend fun remove(trackId: String, by: AccountId) {
                    files += "remove $trackId by ${by.value}"
                }
                override suspend fun download(trackId: String, account: AccountId) {
                    files += "download $trackId for ${account.value}"
                }
            },
            { f.registry.provider(it)?.favorites },
            { f.auth.getActiveAccount()?.accountId() },
            syncs
        )
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        CacheDatabase.get(context).dao().deleteOwner(jellyfinAccount.value)
        f.clean()
    }

    private fun likedOf(account: org.tegro.yamp.domain.account.AccountId) =
        runBlocking { f.library.likedTracksOf(account).map { it.idString } }

    @Test
    fun aHeartOfTheOtherAccountChangesItsLikesOnly() {
        reactions.toggleLike(f.track("9"), f.idB)
        f.await("like") { f.writes().isNotEmpty() }
        assertEquals(listOf("9", "2"), likedOf(f.idB))
        assertEquals(listOf("POST /users/302/likes/tracks/add-multiple · token-b"), f.writes())
        assertEquals("the context's likes are untouched", setOf("1"), f.library.likedIds.value)

        reactions.toggleLike(f.track("9"), f.idB)
        f.await("unlike") { f.writes().size == 2 }
        assertEquals(listOf("2"), likedOf(f.idB))
        assertEquals("POST /users/302/likes/tracks/remove · token-b", f.writes().last())
        f.await("files") { files.size == 2 }
        assertEquals("rows 18, 19: the files follow B", listOf("download 9 for ${f.idB.value}", "remove 9 by ${f.idB.value}"), files.toList())
    }

    @Test
    fun unlikingInTheOtherAccountATrackBothLikeLeavesTheContextsLike() {
        f.liked[f.b.uid] = listOf("1", "2")
        runBlocking { f.library.syncLikes(f.idB) }
        f.requests.clear()
        reactions.toggleLike(f.track("1"), f.idB)
        f.await("unlike") { f.writes().isNotEmpty() }
        assertEquals(listOf("POST /users/302/likes/tracks/remove · token-b"), f.writes())
        assertEquals(setOf("1"), f.library.likedIds.value)
        // Whether the file stays is the downloads' decision, which knows who else likes it (LikedDownloadsTest)
        f.await("files") { files.isNotEmpty() }
        assertEquals(listOf("remove 1 by ${f.idB.value}"), files.toList())
    }

    @Test
    fun theContextAccountsHeartWorksThroughThePublishedSet() {
        reactions.toggleLike(f.track("9"), f.idA)
        f.await("like") { files.contains("download 9 for ${f.idA.value}") }
        assertEquals(setOf("9", "1"), f.library.likedIds.value)

        reactions.toggleLike(f.track("9"), f.idA)
        f.await("unlike") { files.contains("remove 9 by ${f.idA.value}") }
        assertEquals(setOf("1"), f.library.likedIds.value)
        assertEquals(
            listOf("POST /users/301/likes/tracks/add-multiple · token-a", "POST /users/301/likes/tracks/remove · token-a"),
            f.writes()
        )
        assertEquals(listOf("2"), likedOf(f.idB))
    }

    @Test
    fun aRefusalIsReportedForBothPaths() {
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }
        f.refused += f.b.token
        f.refused += f.a.token

        reactions.toggleLike(f.track("9"), f.idB)
        f.await("refusal of B") { said.size == 1 }
        reactions.toggleLike(f.track("9"), f.idA)
        f.await("refusal of A") { said.size == 2 }

        assertEquals(List(2) { ProviderError.Unavailable("refused by the service") }, said.toList())
        assertEquals(listOf("2"), likedOf(f.idB))
        assertEquals(setOf("1"), f.library.likedIds.value)
        assertTrue(files.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    /** The sync a Yandex account has for its albums, artists and playlists (5b step 5): its tracks are not in it. */
    private fun yandexItemsSync(account: AccountId): FavouriteSync = FavouriteSync(
        account,
        object : FavouriteSource {
            override suspend fun read(kind: FavKind) = Outcome.Ok(emptyList<MediaRef>())
            override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
        },
        FavouriteStore(CacheDatabase.get(context).favourites()), Dispatchers.Unconfined,
        setOf(FavKind.ALBUM, FavKind.ARTIST, FavKind.PLAYLIST), onRefusal = syncs::refused
    ).also { syncs.register(it) }

    @Test
    fun aRefusedYandexTrackLikeIsStillSaidOnceWhenTheAccountHasASyncForItsOtherKinds() {
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }
        yandexItemsSync(f.idB)
        f.refused += f.b.token

        reactions.toggleLike(f.track("9"), f.idB)
        f.await("refusal of B") { said.isNotEmpty() }
        Thread.sleep(SETTLE_MS)

        // The sync does not hold tracks, so nobody else says it: the tap does, once, as before the sync existed
        assertEquals(listOf<ProviderError>(ProviderError.Unavailable("refused by the service")), said.toList())
        assertEquals(listOf("2"), likedOf(f.idB))
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun aGoodLinkSendsEveryAccountsQueue() {
        f.offline = true
        reactions.toggleLike(f.track("9"), f.idB)
        reactions.toggleLike(f.track("8"), f.idA)
        f.await("queued") {
            runBlocking { f.cache.loadPendingReactions(f.idA.value).size == 1 && f.cache.loadPendingReactions(f.idB.value).size == 1 }
        }
        f.offline = false
        f.requests.clear()

        link.value = LinkState.GOOD
        f.await("flushed") { f.writes().size == 2 }
        assertEquals(
            listOf("POST /users/301/likes/tracks/add-multiple · token-a", "POST /users/302/likes/tracks/add-multiple · token-b"),
            f.writes().sorted()
        )
    }

    /** A favourites sync of another provider's account, over a service that [up] says is reachable. */
    private fun jellyfinSync(up: MutableStateFlow<Boolean>, written: MutableList<String>, answer: () -> ProviderError?): FavouriteSync {
        val source = object : FavouriteSource {
            override suspend fun read(kind: FavKind) = Outcome.Ok(emptyList<MediaRef>())
            override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
                if (!up.value) return Outcome.Err(ProviderError.Network)
                written += "$kind ${item.id} $on"
                return answer()?.let { Outcome.Err(it) } ?: Outcome.Ok(Unit)
            }
        }
        return FavouriteSync(
            jellyfinAccount, source, FavouriteStore(CacheDatabase.get(context).favourites()), Dispatchers.Unconfined,
            setOf(FavKind.ALBUM), onRefusal = syncs::refused
        ).also { syncs.register(it) }
    }

    @Test
    fun aGoodLinkAlsoSendsTheQueueOfAnAccountThatKeepsItsFavouritesInTheSharedQueue() {
        val up = MutableStateFlow(false)
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sync = jellyfinSync(up, written) { null }
        runBlocking { sync.set(MediaRef("jellyfin@reactions-srv", "album", "7"), FavKind.ALBUM, true) }
        assertTrue(written.isEmpty())

        up.value = true
        link.value = LinkState.GOOD
        f.await("flushed") { written.isNotEmpty() }
        assertEquals(listOf("ALBUM 7 true"), written.toList())
    }

    @Test
    fun aRefusalOfAnotherProvidersFavouriteReachesTheSameChannelAsAYandexOne() {
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }
        val sync = jellyfinSync(MutableStateFlow(true), java.util.concurrent.CopyOnWriteArrayList()) { ProviderError.Forbidden }

        runBlocking { sync.set(MediaRef("jellyfin@reactions-srv", "album", "7"), FavKind.ALBUM, true) }
        f.await("refusal") { said.isNotEmpty() }
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden), said.toList())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun theUndoOfADislikeGoesToItsAccountAfterAQueueSwitch() {
        val dislikes = java.util.concurrent.CopyOnWriteArrayList<org.tegro.yamp.data.player.Dislike>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.dislikes.collect { dislikes += it } }

        reactions.dislike(f.track("1"), f.idA)
        f.await("disliked") { f.writes().any { "/dislikes/tracks/add-multiple" in it } }

        // The user switches to a queue of B: B is the context now
        f.auth.switchAccount(f.b.uid)
        runBlocking { f.library.loadCached() }
        f.requests.clear()
        files.clear()

        reactions.undoDislike(dislikes.single())
        f.await("undone") { f.writes().size == 2 }

        assertEquals(
            listOf("POST /users/301/dislikes/tracks/remove · token-a", "POST /users/301/likes/tracks/add-multiple · token-a"),
            f.writes()
        )
        assertEquals(listOf("1"), likedOf(f.idA))
        assertEquals("B's likes are B's", setOf("2"), f.library.likedIds.value)
        f.await("files") { files.isNotEmpty() }
        assertEquals("row 18: A's liked track comes back for A", listOf("download 1 for ${f.idA.value}"), files.toList())
        assertEquals(listOf("disliked 1", "back 1"), queueCalls)
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    // region 5b step 2: the heart routes by the track's own provider and account

    /** A provider's favourites in memory: [likedIds] as the heart shows them, every write noted in [calls]. */
    private class FakeFavorites(
        override val supports: Set<FavKind>,
        liked: Set<TrackRef> = emptySet()
    ) : org.tegro.yamp.domain.provider.Favorites {
        override val likedIds = MutableStateFlow(liked)
        override val likedTracks = MutableStateFlow<List<org.tegro.yamp.domain.media.Track>>(emptyList())
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: org.tegro.yamp.domain.media.Track, liked: Boolean): Outcome<Unit> {
            calls += "${track.ref.id} $liked"
            likedIds.value = if (liked) likedIds.value + track.ref else likedIds.value - track.ref
            return Outcome.Ok(Unit)
        }
    }

    private fun jellyfinTrack(id: String) = org.tegro.yamp.domain.media.Track(
        TrackRef.of("jellyfin@reactions-srv", id), "Track $id", emptyList(), album = null, durationMs = null, cover = null, explicit = false
    )

    /** Reactions whose provider of [jellyfinAccount] is [favourites] (null: none); its ref names that account unless [named] says no. */
    private fun reactionsWith(favourites: FakeFavorites?, named: Boolean = true) = TrackReactions(
        f.library, RadioRepository(context), link,
        object : DislikeQueue {
            override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId)
            override fun undoDislike(undo: DislikeUndo) = Unit
        },
        object : ReactionDownloads {
            override suspend fun remove(trackId: String, by: AccountId) {
                files += "remove $trackId by ${by.value}"
            }
            override suspend fun download(trackId: String, account: AccountId) {
                files += "download $trackId for ${account.value}"
            }
        },
        { if (it == jellyfinAccount) favourites else f.registry.provider(it)?.favorites },
        { f.auth.getActiveAccount()?.accountId() },
        syncs,
        { ref -> jellyfinAccount.takeIf { named && ref.providerType == "jellyfin" } }
    )

    @Test
    fun aJellyfinTrackIsLikedInTheAccountNamed() {
        val favourites = FakeFavorites(setOf(FavKind.TRACK))
        val jf = reactionsWith(favourites)

        jf.toggleLike(jellyfinTrack("7"), jellyfinAccount)
        assertEquals(listOf("7 true"), favourites.calls.toList())
        jf.toggleLike(jellyfinTrack("7"), jellyfinAccount)
        assertEquals("the state is the provider's own set: the second tap unlikes", listOf("7 true", "7 false"), favourites.calls.toList())
        assertTrue("nothing went to Yandex", f.writes().isEmpty())
        assertEquals(setOf("1"), f.library.likedIds.value)
        f.await("files") { files.size == 2 }
        assertEquals(listOf("download 7 for ${jellyfinAccount.value}", "remove 7 by ${jellyfinAccount.value}"), files.toList())
    }

    @Test
    fun aHeartOnAJellyfinPageNamesItsAccount() {
        val favourites = FakeFavorites(setOf(FavKind.TRACK))
        reactionsWith(favourites, named = false).toggleLike(jellyfinTrack("8"), jellyfinAccount)
        assertEquals(listOf("8 true"), favourites.calls.toList())
        assertTrue(f.writes().isEmpty())
    }

    @Test
    fun aProviderWithoutFavouritesForTracksTakesNoHeart() {
        val onlyAlbums = FakeFavorites(setOf(FavKind.ALBUM))
        reactionsWith(onlyAlbums).toggleLike(jellyfinTrack("7"), jellyfinAccount)
        reactionsWith(null).toggleLike(jellyfinTrack("7"), jellyfinAccount)
        assertTrue(onlyAlbums.calls.isEmpty())
        assertTrue("and never a Yandex account's", f.writes().isEmpty())
        assertTrue(files.isEmpty())
    }

    @Test
    fun aTrackOfAnAccountThatIsNotSignedInIsNotLikedInTheContext() {
        val favourites = FakeFavorites(setOf(FavKind.TRACK))
        val unnamed = reactionsWith(favourites, named = false)
        assertEquals("a surface without an account finds none for it", null, unnamed.accountOfUnnamedSurface(jellyfinTrack("7")))
        unnamed.pressHeart(jellyfinTrack("7"), unnamed.accountOfUnnamedSurface(jellyfinTrack("7")))
        // and a Yandex account never takes another service's track
        unnamed.toggleLike(jellyfinTrack("7"), f.idA)
        unnamed.toggleLike(jellyfinTrack("7"), f.idB)
        assertTrue(favourites.calls.isEmpty())
        assertTrue(f.writes().isEmpty())
        assertEquals(setOf("1"), f.library.likedIds.value)
    }

    // endregion

    // region 5b step 4: This device hearts go to the device's own favourites and follow no download

    private val deviceAccount = AccountId.local()

    private fun deviceTrack(id: String) = org.tegro.yamp.domain.media.Track(
        TrackRef.of("local", id), "Track $id", emptyList(), album = null, durationMs = null, cover = null, explicit = false
    )

    private fun deviceReactions(favourites: org.tegro.yamp.domain.provider.Favorites) = TrackReactions(
        f.library, RadioRepository(context), link,
        object : DislikeQueue {
            override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId)
            override fun undoDislike(undo: DislikeUndo) = Unit
        },
        object : ReactionDownloads {
            override suspend fun remove(trackId: String, by: AccountId) {
                files += "remove $trackId by ${by.value}"
            }
            override suspend fun download(trackId: String, account: AccountId) {
                files += "download $trackId for ${account.value}"
            }
        },
        { if (it == deviceAccount) favourites else f.registry.provider(it)?.favorites },
        { f.auth.getActiveAccount()?.accountId() },
        syncs,
        { ref -> deviceAccount.takeIf { ref.providerType == "local" } }
    )

    @Test
    fun aThisDeviceTrackHeartGoesToTheDevicesFavouritesAndStartsNoDownload() {
        val favourites = FakeFavorites(setOf(FavKind.TRACK))
        val device = deviceReactions(favourites)

        device.toggleLike(deviceTrack("primary/Music/a.mp3"), deviceAccount)
        assertEquals(listOf("primary/Music/a.mp3 true"), favourites.calls.toList())
        device.toggleLike(deviceTrack("primary/Music/a.mp3"), deviceAccount)
        assertEquals("the state is the device's own set: the second tap clears", listOf("primary/Music/a.mp3 true", "primary/Music/a.mp3 false"), favourites.calls.toList())
        Thread.sleep(SETTLE_MS)
        assertTrue("This device has no downloads: nothing to fetch or release", files.isEmpty())
        assertTrue("nothing went to Yandex", f.writes().isEmpty())
        assertEquals(setOf("1"), f.library.likedIds.value)
    }

    @Test
    fun aThisDeviceItemHeartFlipsByTheDevicesOwnSetAndSaysARefusalOnce() {
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ids = MutableStateFlow(emptySet<MediaRef>())
        var refuse = false
        val favourites = object : org.tegro.yamp.domain.provider.Favorites {
            override val supports = FavKind.entries.toSet()
            override val likedIds = MutableStateFlow(emptySet<TrackRef>())
            override val likedTracks = MutableStateFlow(emptyList<org.tegro.yamp.domain.media.Track>())
            override suspend fun isLoaded() = true
            override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
            override suspend fun set(track: org.tegro.yamp.domain.media.Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
            override fun favouriteIds(kind: FavKind) = ids
            override suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
                calls += "$kind ${item.id} $on"
                if (refuse) return Outcome.Err(ProviderError.Unknown("disk full"))
                ids.value = if (on) ids.value + item else ids.value - item
                return Outcome.Ok(Unit)
            }
        }
        val device = deviceReactions(favourites)
        scope.launch { device.refusals.collect { said += it } }
        val playlist = MediaRef("local", "playlist", "3")

        device.toggleFavourite(playlist, FavKind.PLAYLIST, deviceAccount)
        f.await("added") { calls.size == 1 }
        device.toggleFavourite(playlist, FavKind.PLAYLIST, deviceAccount)
        f.await("removed") { calls.size == 2 }
        assertEquals(listOf("PLAYLIST 3 true", "PLAYLIST 3 false"), calls.toList())
        assertTrue(said.isEmpty())

        refuse = true
        device.toggleFavourite(playlist, FavKind.PLAYLIST, deviceAccount)
        f.await("refused") { said.isNotEmpty() }
        Thread.sleep(SETTLE_MS)
        assertEquals("this device has no sync to say it: the tap says it, once", listOf<ProviderError>(ProviderError.Unknown("disk full")), said.toList())
        assertTrue(files.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    // endregion

    // region 5b step 3a: a Jellyfin account's heart goes through its sync

    /** Favourites of the Jellyfin account whose tracks are written through [sync], as `JellyfinFavorites` does. */
    private class SyncedFavorites(private val sync: FavouriteSync) : org.tegro.yamp.domain.provider.Favorites {
        override val supports = setOf(FavKind.TRACK)
        override val likedIds = kotlinx.coroutines.flow.flow<Set<TrackRef>> {
            sync.favouriteIds(FavKind.TRACK).collect { refs -> emit(refs.mapTo(HashSet()) { TrackRef(it.value) }) }
        }
        override val likedTracks = MutableStateFlow<List<org.tegro.yamp.domain.media.Track>>(emptyList())
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: org.tegro.yamp.domain.media.Track, liked: Boolean) = sync.set(track.ref.ref, FavKind.TRACK, liked)
    }

    private fun trackSync(answer: () -> ProviderError?, written: MutableList<String> = mutableListOf()): FavouriteSync {
        val source = object : FavouriteSource {
            override suspend fun read(kind: FavKind) = Outcome.Ok(emptyList<MediaRef>())
            override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
                written += "$kind ${item.id} $on"
                return answer()?.let { Outcome.Err(it) } ?: Outcome.Ok(Unit)
            }
        }
        return FavouriteSync(
            jellyfinAccount, source, FavouriteStore(CacheDatabase.get(context).favourites()), Dispatchers.Unconfined,
            setOf(FavKind.TRACK), onRefusal = syncs::refused
        ).also { syncs.register(it) }
    }

    @Test
    fun aRefusedJellyfinHeartIsSaidOnceAndFollowsNoFile() {
        val reactions = reactionsOver(SyncedFavorites(trackSync({ ProviderError.Forbidden })))
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }

        reactions.toggleLike(jellyfinTrack("7"), jellyfinAccount)

        f.await("refusal") { said.isNotEmpty() }
        assertEquals("the sync's channel says it; the tap does not say it a second time", listOf<ProviderError>(ProviderError.Forbidden), said.toList())
        assertTrue("a refused heart downloads nothing", files.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun aJellyfinHeartThatStandsRunsTheFollowHookAndAQueuedOneToo() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val up = java.util.concurrent.atomic.AtomicBoolean(true)
        val reactions = reactionsOver(SyncedFavorites(trackSync({ if (up.get()) null else ProviderError.Network }, written)))

        reactions.toggleLike(jellyfinTrack("7"), jellyfinAccount)
        f.await("liked") { files.size == 1 }
        up.set(false)
        reactions.toggleLike(jellyfinTrack("7"), jellyfinAccount)
        f.await("unliked") { files.size == 2 }

        assertEquals(listOf("TRACK 7 true", "TRACK 7 false"), written.toList())
        assertEquals(listOf("download 7 for ${jellyfinAccount.value}", "remove 7 by ${jellyfinAccount.value}"), files.toList())
    }

    @Test
    fun aGoodLinkAlsoReadsTheMirrorsAnOfflineStartLeftUnread() {
        val reads = java.util.concurrent.CopyOnWriteArrayList<FavKind>()
        val source = object : FavouriteSource {
            override suspend fun read(kind: FavKind): Outcome<List<MediaRef>> {
                reads += kind
                return Outcome.Ok(listOf(MediaRef("jellyfin@reactions-srv", "album", "1")))
            }
            override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean) = Outcome.Ok(Unit)
        }
        val store = FavouriteStore(CacheDatabase.get(context).favourites())
        val sync = FavouriteSync(jellyfinAccount, source, store, Dispatchers.Unconfined, setOf(FavKind.ALBUM)).also { syncs.register(it) }
        reactionsWith(null)

        link.value = LinkState.GOOD
        f.await("read") { reads.isNotEmpty() }
        Thread.sleep(SETTLE_MS)
        assertEquals("every read is of the album kind: the only one this sync holds", setOf(FavKind.ALBUM), reads.toSet())
        assertTrue(runBlocking { sync.isLoaded(FavKind.ALBUM) })

        // Read already: another good link does not read it again
        val before = reads.size
        link.value = LinkState.NONE
        link.value = LinkState.GOOD
        Thread.sleep(SETTLE_MS)
        assertEquals(before, reads.size)
    }

    private companion object {
        const val SETTLE_MS = 400L
    }

    // region 5b step 3b: the heart of an album, artist or playlist flips in the page's own account

    private val album = MediaRef("jellyfin@reactions-srv", "album", "al7")

    /** Favourites of the Jellyfin account for [kinds] over [sync]: the set a heart shows and the write are the sync's, as `JellyfinFavorites`. */
    private class SyncedItems(private val sync: FavouriteSync, override val supports: Set<FavKind>) : org.tegro.yamp.domain.provider.Favorites {
        override val likedIds = MutableStateFlow<Set<TrackRef>>(emptySet())
        override val likedTracks = MutableStateFlow<List<org.tegro.yamp.domain.media.Track>>(emptyList())
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: org.tegro.yamp.domain.media.Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
        override fun favouriteIds(kind: FavKind) = sync.favouriteIds(kind)
        override suspend fun set(item: MediaRef, kind: FavKind, on: Boolean) = sync.set(item, kind, on)
    }

    private fun itemSync(kinds: Set<FavKind>, written: MutableList<String>, answer: () -> ProviderError?): FavouriteSync {
        val source = object : FavouriteSource {
            override suspend fun read(kind: FavKind) = Outcome.Ok(emptyList<MediaRef>())
            override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
                written += "$kind ${item.id} $on"
                return answer()?.let { Outcome.Err(it) } ?: Outcome.Ok(Unit)
            }
        }
        return FavouriteSync(
            jellyfinAccount, source, FavouriteStore(CacheDatabase.get(context).favourites()), Dispatchers.Unconfined, kinds,
            onRefusal = syncs::refused
        ).also { syncs.register(it) }
    }

    private fun shownIn(favourites: org.tegro.yamp.domain.provider.Favorites, kind: FavKind) = runBlocking { favourites.favouriteIds(kind).first() }

    @Test
    fun theHeartOfAnAlbumFlipsInItsAccountByTheAccountsOwnSet() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), written) { null }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)

        reactions.toggleFavourite(album, FavKind.ALBUM, jellyfinAccount)
        f.await("added") { written.size == 1 }
        assertEquals(setOf(album), shownIn(favourites, FavKind.ALBUM))
        reactions.toggleFavourite(album, FavKind.ALBUM, jellyfinAccount)
        f.await("removed") { written.size == 2 }

        assertEquals(listOf("ALBUM al7 true", "ALBUM al7 false"), written.toList())
        assertEquals(emptySet<MediaRef>(), shownIn(favourites, FavKind.ALBUM))
        assertTrue("nothing went to Yandex", f.writes().isEmpty())
        assertTrue("an album has no file to follow", files.isEmpty())
    }

    @Test
    fun theRowHeartOfAFavouritesGroupRemovesEvenWhenTheSetIsNotReadYet() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        // An offline start: the account's set is empty at the tap, yet the page shows the album as a favourite
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), written) { null }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)
        assertEquals(emptySet<MediaRef>(), shownIn(favourites, FavKind.ALBUM))

        reactions.setFavourite(album, FavKind.ALBUM, jellyfinAccount, on = false)

        f.await("removed") { written.size == 1 }
        assertEquals("an explicit removal, not a flip of the empty set into an add", listOf("ALBUM al7 false"), written.toList())
        assertEquals(emptySet<MediaRef>(), shownIn(favourites, FavKind.ALBUM))
    }

    @Test
    fun theRowHeartRemovalGoesThroughTheSameKindAndRefusalChecks() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), written) { null }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }

        reactions.setFavourite(MediaRef("jellyfin@reactions-srv", "playlist", "p1"), FavKind.PLAYLIST, jellyfinAccount, on = false)
        reactions.setFavourite(album, FavKind.TRACK, jellyfinAccount, on = false)

        assertEquals(listOf<ProviderError>(ProviderError.Unsupported(FavKind.PLAYLIST)), said.toList())
        assertTrue(written.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun theHeaderHeartStillFlipsByTheAccountsSetEvenAfterAnExplicitRemoval() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), written) { null }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)

        reactions.toggleFavourite(album, FavKind.ALBUM, jellyfinAccount)
        f.await("added") { written.size == 1 }
        reactions.setFavourite(album, FavKind.ALBUM, jellyfinAccount, on = false)
        f.await("removed") { written.size == 2 }
        reactions.toggleFavourite(album, FavKind.ALBUM, jellyfinAccount)
        f.await("added again") { written.size == 3 }

        assertEquals(listOf("ALBUM al7 true", "ALBUM al7 false", "ALBUM al7 true"), written.toList())
        assertEquals(setOf(album), shownIn(favourites, FavKind.ALBUM))
    }

    @Test
    fun aRefusedAlbumHeartGoesBackAndIsSaidOnce() {
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), java.util.concurrent.CopyOnWriteArrayList()) { ProviderError.Forbidden }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }

        reactions.toggleFavourite(album, FavKind.ALBUM, jellyfinAccount)

        f.await("refusal") { said.isNotEmpty() }
        Thread.sleep(SETTLE_MS)
        assertEquals("the sync's channel says it; the tap does not say it twice", listOf<ProviderError>(ProviderError.Forbidden), said.toList())
        assertEquals("the heart is back, no stuck overlay", emptySet<MediaRef>(), shownIn(favourites, FavKind.ALBUM))
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun anAlbumHeartTappedOfflineStaysAndNothingIsSaid() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), written) { ProviderError.Network }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }

        reactions.toggleFavourite(album, FavKind.ALBUM, jellyfinAccount)

        f.await("tried") { written.isNotEmpty() }
        Thread.sleep(SETTLE_MS)
        assertEquals("no network never reverts", setOf(album), shownIn(favourites, FavKind.ALBUM))
        assertTrue(said.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun aKindTheAccountCannotFavouriteSaysSoWithoutAWrite() {
        val written = java.util.concurrent.CopyOnWriteArrayList<String>()
        val favourites = SyncedItems(itemSync(setOf(FavKind.ALBUM), written) { null }, setOf(FavKind.ALBUM))
        val reactions = reactionsOver(favourites)
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }

        reactions.toggleFavourite(MediaRef("jellyfin@reactions-srv", "playlist", "p1"), FavKind.PLAYLIST, jellyfinAccount)

        assertEquals(listOf<ProviderError>(ProviderError.Unsupported(FavKind.PLAYLIST)), said.toList())
        assertTrue(written.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun anAccountWithoutAProviderAndATrackKindDoNothing() {
        val favourites = FakeFavorites(setOf(FavKind.TRACK, FavKind.ALBUM))
        val reactions = reactionsOver(favourites)
        reactions.toggleFavourite(album, FavKind.TRACK, jellyfinAccount)
        reactions.toggleFavourite(album, FavKind.ALBUM, AccountId.jellyfin("not-signed-in", "bob"))
        assertTrue(favourites.calls.isEmpty())
        assertTrue(f.writes().isEmpty())
    }

    // endregion

    private fun reactionsOver(favourites: org.tegro.yamp.domain.provider.Favorites) = TrackReactions(
        f.library, RadioRepository(context), link,
        object : DislikeQueue {
            override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId)
            override fun undoDislike(undo: DislikeUndo) = Unit
        },
        object : ReactionDownloads {
            override suspend fun remove(trackId: String, by: AccountId) {
                files += "remove $trackId by ${by.value}"
            }
            override suspend fun download(trackId: String, account: AccountId) {
                files += "download $trackId for ${account.value}"
            }
        },
        { if (it == jellyfinAccount) favourites else f.registry.provider(it)?.favorites },
        { f.auth.getActiveAccount()?.accountId() },
        syncs,
        { ref -> jellyfinAccount.takeIf { ref.providerType == "jellyfin" } }
    )

    // endregion
}
