package org.tegro.yamp.data.likes

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.account.syncLikesOfOthers
import org.tegro.yamp.data.provider.yandex.toYandexTrack
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.TrackRef

/**
 * docs/one-page-per-section.md rows 8–10: every account's likes are synced, each account has its own loading and failed
 * state, the offline queue goes out for every account (also after a restart), and an account without Plus (451) is told
 * apart without hanging or keeping a heart the service refused. A is the active account, B is not: nothing here depends on that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LikesByAccountTest {
    private val f = TwoAccountsFixture("likes")
    private val favoritesA get() = f.registry.provider(f.idA)!!.favorites!!
    private val favoritesB get() = f.registry.provider(f.idB)!!.favorites!!

    @Before fun clean() = runBlocking { f.clean() }

    @After fun after() = runBlocking { f.clean() }

    private fun ids(vararg ids: String) = ids.map { TrackRef.yandex(it) }.toSet()

    // region Row 8: sync

    @Test
    fun theOtherAccountsLikesAreSyncedWithItsOwnTokenAndShownLive() = runBlocking {
        val seen = mutableListOf<Set<TrackRef>>()
        coroutineScope {
            val collecting = async { favoritesB.likedIds.first { it.isNotEmpty() }.also { seen += it } }
            syncLikesOfOthers(listOf(f.idA, f.idB), context = f.idA, blocks = { false }) { f.library.refreshLikes(it, 0L) }
            collecting.await()
        }
        assertEquals(ids("2"), seen.single())
        assertEquals("only the account out of context", listOf("GET /users/302/likes/tracks · token-b"), f.requests.filter { "/likes/" in it })
        assertEquals("A's own list: untouched", emptySet<String>(), f.library.likedIdsOrNull(f.idA))
    }

    @Test
    fun aBlockedAccountIsNotAskedAndAFailureOfOneDoesNotStopTheNext() = runBlocking {
        val asked = mutableListOf<String>()
        val third = org.tegro.yamp.domain.account.AccountId.yandex("303")
        val blocked = org.tegro.yamp.domain.account.AccountId.yandex("304")
        syncLikesOfOthers(listOf(f.idA, f.idB, blocked, third), context = f.idA, blocks = { it == blocked }) {
            asked += it.value
            if (it == f.idB) throw java.io.IOException("offline")
        }
        assertEquals(listOf(f.idB.value, third.value), asked)
    }

    @Test
    fun aListReadLatelyIsNotAskedAgainUntilItIsOld() = runBlocking {
        assertEquals(Outcome.Ok(true), favoritesB.refresh(60_000L))
        f.requests.clear()
        assertEquals(Outcome.Ok(false), favoritesB.refresh(60_000L))
        assertTrue("within the five minutes: no request", f.requests.isEmpty())
        favoritesB.refresh(0L)
        assertTrue(f.requests.any { it == "GET /users/302/likes/tracks · token-b" })
    }

    @Test
    fun anAccountSyncsWithItsOwnTokenAndStateWhicheverIsActive() = runBlocking {
        assertTrue(f.library.syncLikes(f.idA))
        assertEquals(setOf("1"), f.library.heldLikedIds(f.idA))
        assertFalse(f.library.isSyncingLikes(f.idA).first())
        assertFalse(f.library.likesSyncFailed(f.idA).first())
        assertTrue(f.requests.contains("GET /users/301/likes/tracks · token-a"))
    }

    // endregion

    // region Row 9: state per account

    @Test
    fun eachAccountHasItsOwnLoadedAndFailedState() = runBlocking {
        f.library.syncLikes(f.idA)
        f.offline = true

        assertFalse("never read: not 'nothing liked'", favoritesB.isLoaded())
        assertEquals(Outcome.Err(ProviderError.Network), favoritesB.refresh(0L))
        assertFalse("B's failure is not A's", f.library.likesSyncFailed(f.idA).first())
        assertTrue(f.library.likesSyncFailed(f.idB).first())
        assertTrue("it is worth another try when the network is back", f.library.likesWaitForNetwork())

        f.offline = false
        assertEquals(Outcome.Ok(true), favoritesB.refresh(0L))
        assertTrue(favoritesB.isLoaded())
        assertFalse(f.library.likesWaitForNetwork())
    }

    @Test
    fun theFailedFlagBelongsToItsAccountWhicheverIsActive() = runBlocking {
        f.offline = true
        f.library.syncLikes(f.idA)
        assertTrue(f.library.likesSyncFailed(f.idA).first())
        assertFalse(f.library.likesSyncFailed(f.idB).first())

        f.auth.switchAccount(f.b.uid)
        assertFalse("A's failure stays A's", f.library.likesSyncFailed(f.idB).first())
        assertTrue(f.library.likesSyncFailed(f.idA).first())
        f.auth.switchAccount(f.a.uid)
        assertTrue(f.library.likesSyncFailed(f.idA).first())
    }

    // endregion

    // region Row 10: the offline queue per account

    @Test
    fun offlineReactionsOfEveryAccountGoOutWithTheirOwnTokenAlsoAfterARestart() = runBlocking {
        f.synced()
        f.offline = true
        assertEquals(Outcome.Ok(Unit), favoritesB.set(f.track("9"), true))
        assertEquals(Outcome.Ok(Unit), favoritesA.set(f.track("1"), false))
        assertEquals("the heart stands while it waits", ids("9", "2"), favoritesB.likedIds.first())
        assertEquals(1, f.cache.loadPendingReactions(f.idB.value).size)
        assertEquals(1, f.cache.loadPendingReactions(f.idA.value).size)

        // The app starts again
        val restarted = f.newLibrary()
        f.offline = false
        f.requests.clear()
        restarted.flushAllPendingReactions()

        assertEquals(
            listOf("POST /users/301/likes/tracks/remove · token-a", "POST /users/302/likes/tracks/add-multiple · token-b"),
            f.writes()
        )
        assertTrue(f.cache.loadPendingReactions(f.idA.value).isEmpty())
        assertTrue(f.cache.loadPendingReactions(f.idB.value).isEmpty())
        assertEquals(listOf("9", "2"), f.liked[f.b.uid])
    }

    // endregion

    // region An account's cache is read before its first change (rows 11, 12)

    @Test
    fun aLikeForAnAccountNotInMemoryKeepsWhatItsCacheHeld() = runBlocking {
        f.synced()
        val fresh = f.newLibrary()
        val done = CompletableDeferred<Boolean>()
        fresh.setLiked(f.track("9").toYandexTrack(), true, f.idB) { done.complete(it) }
        assertTrue(done.await())
        assertEquals(listOf("9", "2"), fresh.likedTracksOf(f.idB).map { it.idString })
        assertEquals(listOf("9", "2"), f.cache.loadLikedTracks(f.idB.value).map { it.idString })
    }

    // endregion

    // region No Plus: HTTP 451

    @Test
    fun aRefusedAccountSaysUnavailableAndTheHeartGoesBack() = runBlocking {
        f.synced()
        f.refused += f.b.token

        assertEquals(Outcome.Err(ProviderError.Unavailable("refused by the service")), favoritesB.set(f.track("9"), true))
        assertEquals(ids("2"), favoritesB.likedIds.first())
        assertEquals(listOf("2"), f.cache.loadLikedTracks(f.idB.value).map { it.idString })
        assertTrue("nothing waits to be sent again", f.cache.loadPendingReactions(f.idB.value).isEmpty())

        assertEquals(Outcome.Err(ProviderError.Unavailable("refused by the service")), favoritesB.refresh(0L))
        assertFalse("not a network failure: no retry on reconnect", f.library.likesWaitForNetwork())
    }

    @Test
    fun twoQuickRefusedHeartsBothGoBack() = runBlocking {
        f.synced()
        f.refused += f.b.token
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Boolean>()
        f.library.setLiked(f.track("8").toYandexTrack(), true, f.idB) { first.complete(it) }
        f.library.setLiked(f.track("9").toYandexTrack(), true, f.idB) { second.complete(it) }
        assertFalse(first.await())
        assertFalse(second.await())
        assertEquals(ids("2"), favoritesB.likedIds.first())
    }

    @Test
    fun aRefusedUnlikePutsTheTrackBackInItsPlace() = runBlocking {
        f.liked[f.b.uid] = listOf("2", "3", "4")
        f.synced()
        f.refused += f.b.token
        favoritesB.set(f.track("3"), false)
        assertEquals(listOf("2", "3", "4"), f.library.likedTracksOf(f.idB).map { it.idString })
    }

    // endregion
}
