package org.tegro.yamp.data.likes

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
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
            object : DislikeQueue {
                override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId)
                override fun undoDislike(undo: DislikeUndo) = Unit
            },
            object : ReactionDownloads {
                override suspend fun remove(trackId: String, by: AccountId) = Unit
                override suspend fun download(trackId: String, account: AccountId) = Unit
            },
            favoritesOf,
            { f.auth.getActiveAccount()?.accountId() },
            FavouriteSyncs(),
            { ref ->
                when {
                    ref.providerType == "jellyfin" -> jellyfinAccount
                    ref.providerType == "local" -> deviceAccount
                    else -> null
                }
            },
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
        // «Не нравится» on a track that has none (the previous track's shade still drawn)
        assertFalse(r.onSessionAction(jellyfinTrack("7"), jellyfinAccount, SessionButtons.DISLIKE_ACTION))
        assertFalse(r.onSessionAction(deviceTrack("x"), deviceAccount, SessionButtons.DISLIKE_ACTION))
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
        ).map { (track, account) -> SessionButtons.kindsFor(track, r.isLiked(track, account), r.canHeart(track, account)) }
        assertEquals(
            listOf(
                listOf(SessionButtons.Kind.DISLIKE, SessionButtons.Kind.UNLIKE),
                listOf(SessionButtons.Kind.LIKE),
                listOf(SessionButtons.Kind.UNLIKE),
                listOf(SessionButtons.Kind.DISLIKE, SessionButtons.Kind.LIKE)
            ),
            kinds
        )
    }
}
