package org.tegro.yamp.data.likes

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.favourites.likedIdsOfAccounts
import org.tegro.yamp.data.player.DislikeQueue
import org.tegro.yamp.data.player.DislikeUndo
import org.tegro.yamp.data.player.LinkState
import org.tegro.yamp.data.player.ReactionDownloads
import org.tegro.yamp.data.player.SessionButtons
import org.tegro.yamp.data.player.TrackReactions
import org.tegro.yamp.data.queue.RemovedEntry
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.TrackRef

/**
 * 5b step 7 at [TrackReactions]: the heart of the playing track in the notification, the lock screen, the car and the widgets is its
 * own account's — the capability that offers it, the state that fills it, and the account a press goes to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SessionHeartReactionsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("sessionheart")
    private val jellyfinAccount = AccountId.jellyfin("sessionheart-srv", "alex")
    private val deviceAccount = AccountId.local()

    /** A provider's favourites in memory: the set a heart shows, every write noted in [calls]. */
    private class FakeFavorites(override val supports: Set<FavKind>, liked: Set<TrackRef> = emptySet()) : Favorites {
        override val likedIds = MutableStateFlow(liked)
        override val likedTracks = MutableStateFlow<List<Track>>(emptyList())
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> {
            calls += "${track.ref.id} $liked"
            likedIds.value = if (liked) likedIds.value + track.ref else likedIds.value - track.ref
            return Outcome.Ok(Unit)
        }
    }

    private fun other(provider: String, id: String) =
        Track(TrackRef.of(provider, id), "Track $id", emptyList(), album = null, durationMs = null, cover = null, explicit = false)

    private fun jellyfinTrack(id: String) = other("jellyfin@sessionheart-srv", id)
    private fun deviceTrack(id: String) = other("local", id)

    private val jellyfinFavourites = FakeFavorites(setOf(FavKind.TRACK))
    private val deviceFavourites = FakeFavorites(setOf(FavKind.TRACK))

    /** Signed in nowhere. */
    private val gone = AccountId.jellyfin("gone-srv", "bob")

    /** An account of the same server as [jellyfinAccount] that is not signed in: the account of a stranded queue. */
    private val stranded = AccountId.jellyfin("sessionheart-srv", "bob")

    /** What the fake player did for a dislike, and for Undo. */
    private val queueCalls = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** What the files saw; a queue-only dislike must leave it empty. */
    private val files = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** False: the queue operation finds nothing to remove (a press with nothing to take). */
    private var queueRemoves = true

    /** False: the queue operation is still running; [held] are the undos it has not settled. */
    private var queueSettlesAtOnce = true
    private val held = mutableListOf<DislikeUndo>()

    private val fakeQueue = object : DislikeQueue {
        override fun onTrackDisliked(trackId: String, playingOnly: Boolean): DislikeUndo {
            queueCalls += "dislike $trackId playingOnly=$playingOnly"
            val undo = DislikeUndo(trackId)
            if (queueRemoves) undo.removed = listOf(RemovedEntry(2, QueueEntry(9L, 1L, 2, 2, TrackRef.of(MediaRef.PROVIDER_YANDEX, trackId), "t", "a")))
            if (queueSettlesAtOnce) undo.settled.complete(Unit) else held += undo
            return undo
        }
        override fun undoDislike(undo: DislikeUndo) {
            queueCalls += "back ${undo.trackId}"
        }
    }

    private fun reactions(
        jellyfin: Favorites? = jellyfinFavourites,
        device: Favorites? = deviceFavourites
    ): TrackReactions {
        val accounts = listOf(
            ProviderAccount(Provider.YANDEX, f.idA, "Anna", null, false),
            ProviderAccount(Provider.YANDEX, f.idB, "Boris", null, false),
            ProviderAccount(Provider.JELLYFIN, jellyfinAccount, "Alex", null, false),
            ProviderAccount(Provider.LOCAL, deviceAccount, "This device", null, false)
        )
        val favoritesOf: (AccountId) -> Favorites? = {
            when (it) {
                jellyfinAccount -> jellyfin
                deviceAccount -> device
                else -> f.registry.provider(it)?.favorites
            }
        }
        return TrackReactions(
            f.library, RadioRepository(context), MutableStateFlow(LinkState.NONE),
            fakeQueue,
            object : ReactionDownloads {
                override suspend fun remove(trackId: String, by: AccountId) {
                    files += "remove $trackId by ${by.value}"
                }
                override suspend fun download(trackId: String, account: AccountId) {
                    files += "download $trackId for ${account.value}"
                }
            },
            favoritesOf,
            { it in listOf(f.idA, f.idB, jellyfinAccount, deviceAccount) },
            FavouriteSyncs(),
            likedIdsOfAccounts(flowOf(accounts)) { favoritesOf(it) }
        )
    }

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        f.clean()
        f.synced()
    }

    @After
    fun tearDown() = runBlocking {
        collecting.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        Dispatchers.resetMain()
        f.clean()
    }

    @Test
    fun theHeartIsOfferedByThePlayingAccountsCapability() {
        val ok = reactions()
        assertTrue("Yandex, as before", ok.canHeart(f.track("1"), f.idA))
        assertTrue("Jellyfin with favourites for tracks", ok.canHeart(jellyfinTrack("7"), jellyfinAccount))
        assertTrue("This device", ok.canHeart(deviceTrack("primary/Music/a.mp3"), deviceAccount))

        // A server older than the favourites API: the provider says albums at most, never tracks
        val oldServer = reactions(jellyfin = FakeFavorites(emptySet()))
        assertFalse(oldServer.canHeart(jellyfinTrack("7"), jellyfinAccount))
        assertTrue("the others are not affected", oldServer.canHeart(deviceTrack("x"), deviceAccount))
        assertFalse(reactions(jellyfin = FakeFavorites(setOf(FavKind.ALBUM))).canHeart(jellyfinTrack("7"), jellyfinAccount))
        assertFalse("a provider without favourites at all", reactions(jellyfin = null).canHeart(jellyfinTrack("7"), jellyfinAccount))
        assertFalse("an account that is not signed in", ok.canHeart(jellyfinTrack("7"), gone))
        assertFalse("no account, no heart", ok.heartOffered(jellyfinTrack("7"), null))
        assertFalse(ok.heartOffered(f.track("1"), null))
    }

    @Test
    fun theHeartStateIsThePlayingAccountsAndFollowsTheToggle() {
        val r = reactions()
        // The Yandex context likes "1"; a Jellyfin or This device track with the same id is not that
        assertTrue(r.isLiked(f.track("1"), f.idA))
        assertFalse(r.isLiked(jellyfinTrack("1"), jellyfinAccount))
        assertFalse(r.isLiked(deviceTrack("1"), deviceAccount))
        assertFalse(r.heartFilled(f.track("1"), null))
        // The other Yandex account's own likes, not the context's: an offline-mix entry plays under it
        f.await("B's likes") { r.isLiked(f.track("2"), f.idB) }
        assertFalse(r.isLiked(f.track("1"), f.idB))
        assertFalse(r.isLiked(f.track("2"), f.idA))

        r.toggleLike(jellyfinTrack("1"), jellyfinAccount)
        f.await("jellyfin liked") { r.isLiked(jellyfinTrack("1"), jellyfinAccount) }
        assertEquals(listOf("1 true"), jellyfinFavourites.calls.toList())
        assertFalse("This device's own set is its own", r.isLiked(deviceTrack("1"), deviceAccount))
        assertTrue("and Yandex still likes its own", r.isLiked(f.track("1"), f.idA))

        r.toggleLike(jellyfinTrack("1"), jellyfinAccount)
        f.await("jellyfin unliked") { !r.isLiked(jellyfinTrack("1"), jellyfinAccount) }
        assertEquals(listOf("1 true", "1 false"), jellyfinFavourites.calls.toList())

        r.toggleLike(deviceTrack("primary/Music/a.mp3"), deviceAccount)
        f.await("device liked") { r.isLiked(deviceTrack("primary/Music/a.mp3"), deviceAccount) }
        assertFalse(r.isLiked(jellyfinTrack("primary/Music/a.mp3"), jellyfinAccount))
    }

    @Test
    fun aPressOfTheHeartGoesToTheAccountOfThePlayingTrackAndNoWhereElse() {
        val r = reactions()
        assertTrue(r.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.LIKE_ACTION))
        assertEquals(listOf("7 true"), jellyfinFavourites.calls.toList())
        // The shade now draws the filled heart, a second command: the same press unlikes
        assertTrue(r.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.LIKED_ACTION))
        assertEquals(listOf("7 true", "7 false"), jellyfinFavourites.calls.toList())

        assertTrue(r.onSessionAction(deviceTrack("primary/Music/b.mp3"), deviceAccount, SessionButtons.LIKE_ACTION))
        assertEquals(listOf("primary/Music/b.mp3 true"), deviceFavourites.calls.toList())
        assertEquals("nothing else was written", 2, jellyfinFavourites.calls.size)
        assertTrue("and nothing went to a Yandex account", f.writes().isEmpty())
    }

    @Test
    fun aPressOfTheYandexHeartGoesToThePlayingAccountWhicheverIsInContext() {
        val r = reactions()
        assertTrue(r.onSessionAction(f.track("9"), f.idA, SessionButtons.LIKE_ACTION))
        f.await("like") { f.writes().isNotEmpty() }
        assertEquals(listOf("POST /users/301/likes/tracks/add-multiple · token-a"), f.writes())
        f.requests.clear()
        assertTrue(r.onSessionAction(f.track("8"), f.idB, SessionButtons.LIKE_ACTION))
        f.await("like of B") { f.writes().isNotEmpty() }
        assertEquals(listOf("POST /users/302/likes/tracks/add-multiple · token-b"), f.writes())
        assertTrue(jellyfinFavourites.calls.isEmpty() && deviceFavourites.calls.isEmpty())
    }

    @Test
    fun aStaleOrUnofferedButtonReachesNoAccount() {
        val r = reactions()
        // «Не нравится» on a track whose account is gone (the previous track's shade still drawn): a stranded queue offers none
        assertFalse(r.onSessionAction(jellyfinTrack("7"), stranded, SessionButtons.DISLIKE_ACTION))
        assertFalse(r.onSessionAction(jellyfinTrack("7"), gone, SessionButtons.DISLIKE_ACTION))
        assertFalse("another service's account", r.onSessionAction(deviceTrack("x"), jellyfinAccount, SessionButtons.DISLIKE_ACTION))
        assertTrue("nothing reached the queue", queueCalls.isEmpty())
        assertFalse(r.onSessionAction(jellyfinTrack("7"), jellyfinAccount, "org.tegro.yamp.SOMETHING"))
        // A server without favourites for tracks: no heart is offered, so none is taken
        val oldServer = reactions(jellyfin = FakeFavorites(emptySet()))
        assertFalse(oldServer.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.LIKE_ACTION))
        assertFalse(r.onSessionAction(jellyfinTrack("7"), gone, SessionButtons.LIKE_ACTION))
        // No account is never "the current one"
        assertFalse(r.onSessionAction(f.track("9"), null, SessionButtons.LIKE_ACTION))
        assertFalse(r.onSessionAction(f.track("9"), null, SessionButtons.DISLIKE_ACTION))
        assertTrue(jellyfinFavourites.calls.isEmpty() && deviceFavourites.calls.isEmpty())
        assertTrue(f.writes().isEmpty())
    }

    @Test
    fun theButtonsOfTheNotificationFollowTheTrackAcrossProviders() {
        val r = reactions()
        r.toggleLike(deviceTrack("primary/Music/a.mp3"), deviceAccount)
        f.await("device liked") { r.isLiked(deviceTrack("primary/Music/a.mp3"), deviceAccount) }
        val kinds = listOf(
            f.track("1") to f.idA, jellyfinTrack("1") to jellyfinAccount,
            deviceTrack("primary/Music/a.mp3") to deviceAccount, f.track("2") to f.idA
        ).map { (track, account) ->
            SessionButtons.kindsFor(track, r.isLiked(track, account), r.canHeart(track, account), r.dislikeOffered(track, account))
        }
        assertEquals(
            listOf(
                listOf(SessionButtons.Kind.DISLIKE, SessionButtons.Kind.UNLIKE),
                listOf(SessionButtons.Kind.DISLIKE, SessionButtons.Kind.LIKE),
                listOf(SessionButtons.Kind.DISLIKE, SessionButtons.Kind.UNLIKE),
                listOf(SessionButtons.Kind.DISLIKE, SessionButtons.Kind.LIKE)
            ),
            kinds
        )
    }

    // region Dislike for Jellyfin and This device (Phase 11-a B-2): the removal of the playing entry from the queue

    private val radio = other(MediaRef.PROVIDER_RADIO, "radio_7")

    private val collecting = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)

    private fun TrackReactions.collectDislikes(into: MutableList<org.tegro.yamp.data.player.Dislike>) {
        collecting.launch { dislikes.collect { into += it } }
    }

    @Test
    fun dislikeIsOfferedForYandexAndForASignedInJellyfinOrThisDeviceTrackThatFitsItsAccount() {
        val r = reactions()
        assertTrue("Yandex, as before", r.dislikeOffered(f.track("1"), f.idA))
        assertTrue("Yandex, as before (a press with no account does nothing, as before)", r.dislikeOffered(f.track("1"), null))
        assertTrue(r.dislikeOffered(jellyfinTrack("7"), jellyfinAccount))
        assertTrue(r.dislikeOffered(deviceTrack("primary/Music/a.mp3"), deviceAccount))
        // It is not the heart: a server without track favourites, a provider without favourites at all, still has it
        assertTrue(reactions(jellyfin = FakeFavorites(emptySet())).dislikeOffered(jellyfinTrack("7"), jellyfinAccount))
        assertTrue(reactions(jellyfin = null, device = null).dislikeOffered(jellyfinTrack("7"), jellyfinAccount))
        assertTrue(reactions(device = null).dislikeOffered(deviceTrack("x"), deviceAccount))

        assertFalse("no account", r.dislikeOffered(jellyfinTrack("7"), null))
        assertFalse(r.dislikeOffered(deviceTrack("x"), null))
        assertFalse("a stranded queue: the account was removed", r.dislikeOffered(jellyfinTrack("7"), stranded))
        assertFalse("an account of another server", r.dislikeOffered(jellyfinTrack("7"), gone))
        assertFalse("another service's account", r.dislikeOffered(jellyfinTrack("7"), deviceAccount))
        assertFalse(r.dislikeOffered(deviceTrack("x"), jellyfinAccount))
        assertFalse("a Yandex account does not take a Jellyfin track", r.dislikeOffered(jellyfinTrack("7"), f.idA))
        assertFalse("a station", r.dislikeOffered(radio, jellyfinAccount))
        assertFalse("a station, no account", r.dislikeOffered(radio, null))
        assertFalse("FM under a Yandex account", r.dislikeOffered(radio, f.idA))
    }

    @Test
    fun aJellyfinDislikeRemovesOnlyThePlayingEntryAndTouchesNoAccountNorFile() {
        val r = reactions()
        val got = mutableListOf<org.tegro.yamp.data.player.Dislike>()
        r.collectDislikes(got)

        r.dislike(jellyfinTrack("7"), jellyfinAccount)

        assertEquals(listOf("dislike 7 playingOnly=true"), queueCalls.toList())
        assertEquals("one Dislike, after the operation", 1, got.size)
        assertTrue("it says the entry only left the queue", got.single().queueOnly)
        assertTrue("no request to Yandex", f.writes().isEmpty())
        assertTrue("no file removed or downloaded", files.isEmpty())
        assertTrue("no favourite written", jellyfinFavourites.calls.isEmpty() && deviceFavourites.calls.isEmpty())
    }

    @Test
    fun aThisDeviceDislikeIsTheSame() {
        val r = reactions()
        val got = mutableListOf<org.tegro.yamp.data.player.Dislike>()
        r.collectDislikes(got)

        assertTrue(r.onSessionAction(deviceTrack("primary/Music/a.mp3"), deviceAccount, SessionButtons.DISLIKE_ACTION))

        assertEquals(listOf("dislike primary/Music/a.mp3 playingOnly=true"), queueCalls.toList())
        assertEquals(1, got.size)
        assertTrue(got.single().queueOnly)
        assertTrue(f.writes().isEmpty() && files.isEmpty())
    }

    @Test
    fun theNotificationsThumbOfAJellyfinTrackIsTheSamePath() {
        val r = reactions()
        assertTrue(r.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.DISLIKE_ACTION))
        assertEquals(listOf("dislike 7 playingOnly=true"), queueCalls.toList())
        // An old server without track favourites: its heart is gone, the thumb is not
        val oldServer = reactions(jellyfin = FakeFavorites(emptySet()))
        queueCalls.clear()
        assertTrue(oldServer.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.DISLIKE_ACTION))
        assertFalse(oldServer.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.LIKE_ACTION))
        assertEquals(listOf("dislike 7 playingOnly=true"), queueCalls.toList())
    }

    @Test
    fun aDislikeThatRemovedNothingEmitsNoDislikeAndLeavesNoStrayUndo() {
        val r = reactions()
        val got = mutableListOf<org.tegro.yamp.data.player.Dislike>()
        r.collectDislikes(got)
        queueRemoves = false

        r.dislike(jellyfinTrack("7"), jellyfinAccount)

        assertEquals("the operation ran", 1, queueCalls.size)
        assertTrue("but took nothing: no snackbar, no Undo", got.isEmpty())
    }

    @Test
    fun aDoublePressWhileTheRemovalRunsIsOnePressAndEmitsOnce() {
        val r = reactions()
        val got = mutableListOf<org.tegro.yamp.data.player.Dislike>()
        r.collectDislikes(got)
        queueSettlesAtOnce = false

        r.dislike(jellyfinTrack("7"), jellyfinAccount)
        r.dislike(jellyfinTrack("7"), jellyfinAccount)
        assertEquals("the second press never reaches the queue", listOf("dislike 7 playingOnly=true"), queueCalls.toList())
        assertTrue("nothing is said before the operation has run", got.isEmpty())

        held.forEach { it.settled.complete(Unit) }
        assertEquals(1, got.size)

        // The next press, after the first has finished, is a new one (it may be a copy of the track that is now playing)
        queueSettlesAtOnce = true
        r.dislike(jellyfinTrack("7"), jellyfinAccount)
        assertEquals(2, queueCalls.size)
        assertEquals(2, got.size)
    }

    @Test
    fun undoOfAQueueOnlyDislikeBringsBackTheEntryAndNeverCallsYandex() {
        val r = reactions()
        val got = mutableListOf<org.tegro.yamp.data.player.Dislike>()
        r.collectDislikes(got)
        r.dislike(jellyfinTrack("7"), jellyfinAccount)

        r.undoDislike(got.single())

        assertEquals(listOf("dislike 7 playingOnly=true", "back 7"), queueCalls.toList())
        assertTrue("no Yandex library call (no request)", f.writes().isEmpty())
        assertTrue("and no file", files.isEmpty())
    }

    @Test
    fun theYandexDislikeIsUnchanged() {
        val r = reactions()
        val got = mutableListOf<org.tegro.yamp.data.player.Dislike>()
        r.collectDislikes(got)

        r.dislike(f.track("5"), f.idA)

        assertEquals("every copy leaves", listOf("dislike 5 playingOnly=false"), queueCalls.toList())
        assertEquals(1, got.size)
        assertFalse(got.single().queueOnly)
        f.await("the dislike went to Yandex") { f.writes().any { it.contains("dislikes") } }
    }

    @Test
    fun aDislikeOfAForeignOrUnsignedAccountReachesNothing() {
        val r = reactions()
        r.dislike(jellyfinTrack("7"), stranded)
        r.dislike(jellyfinTrack("7"), deviceAccount)
        r.dislike(deviceTrack("x"), jellyfinAccount)
        assertTrue(queueCalls.isEmpty() && files.isEmpty() && f.writes().isEmpty())
    }

    // endregion
}
