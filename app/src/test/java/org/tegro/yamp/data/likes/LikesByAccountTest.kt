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
import org.tegro.yamp.data.account.syncAccountLikes
import org.tegro.yamp.data.provider.yandex.toYandexTrack
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.TrackRef

/**
 * docs/one-page-per-section.md rows 8–10: every account's likes are synced, each account has its own loading and failed
 * state, the offline queue goes out for every account (also after a restart), and an account without Plus (451) is told
 * apart without hanging or keeping a heart the service refused.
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
        f.library.loadCached(f.idA)
        val seen = mutableListOf<Set<TrackRef>>()
        coroutineScope {
            val collecting = async { favoritesB.likedIds.first { it.isNotEmpty() }.also { seen += it } }
            syncAccountLikes(listOf(f.idB), blocks = { false }) { f.library.refreshLikes(it, 0L) }
            collecting.await()
        }
        assertEquals(ids("2"), seen.single())
        assertEquals(listOf("GET /users/302/likes/tracks · token-b"), f.requests.filter { "/likes/" in it })
        assertTrue(f.library.likedIdsOf(f.idA).isEmpty())
    }

    @Test
    fun aBlockedAccountIsNotAskedAndAFailureOfOneDoesNotStopTheNext() = runBlocking {
        val asked = mutableListOf<String>()
        val third = org.tegro.yamp.domain.account.AccountId.yandex("303")
        val blocked = org.tegro.yamp.domain.account.AccountId.yandex("304")
        syncAccountLikes(listOf(f.idA, f.idB, blocked, third), blocks = { it == blocked }) {
            asked += it.value
            if (it == f.idB) throw java.io.IOException("offline")
        }
        assertEquals(listOf(f.idA.value, f.idB.value, third.value), asked)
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
    fun anExplicitSyncOnlyLoadsTheRequestedAccount() = runBlocking {
        f.library.loadCached(f.idA)
        assertTrue(f.library.syncLikes(f.idA))
        assertEquals(setOf("1"), f.library.likedIdsOf(f.idA))
        assertFalse(f.library.isSyncingLikes.value)
        assertFalse(f.library.likesSyncFailed.value)
        assertTrue(f.requests.contains("GET /users/301/likes/tracks · token-a"))
    }

    // endregion

    // region Row 9: state per account

    @Test
    fun eachAccountHasItsOwnLoadedAndFailedState() = runBlocking {
        f.library.loadCached(f.idA)
        f.library.syncLikes(f.idA)
        f.offline = true

        assertFalse("never read: not 'nothing liked'", favoritesB.isLoaded())
        assertEquals(Outcome.Err(ProviderError.Network), favoritesB.refresh(0L))
        assertFalse("B's failure is not A's", f.library.likesSyncFailed(f.idA))
        assertTrue(f.library.likesSyncFailed(f.idB))
        assertTrue("it is worth another try when the network is back", f.library.likesWaitForNetwork())

        f.offline = false
        assertEquals(Outcome.Ok(true), favoritesB.refresh(0L))
        assertTrue(favoritesB.isLoaded())
        assertFalse(f.library.likesWaitForNetwork())
    }

    @Test
    fun aSuccessfulRefreshOfBDoesNotClearAsFailure() = runBlocking {
        f.library.loadCached(f.idA)
        f.offline = true
        f.library.syncLikes(f.idA)
        assertTrue(f.library.likesSyncFailed.value)
        f.offline = false
        f.library.syncLikes(f.idB)
        assertFalse(f.library.likesSyncFailed(f.idB))
        assertTrue(f.library.likesSyncFailed(f.idA))
        assertTrue(f.library.likesSyncFailed.value)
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

    @Test
    fun aDamagedTrackIsRebuiltFromTheServerWithoutTreatingLikesAsEmpty() = runBlocking {
        f.synced()
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val dao = org.tegro.yamp.data.cache.CacheDatabase.get(context).dao()
        dao.upsertTracks(listOf(org.tegro.yamp.data.cache.TrackEntity("1", "{")))
        val restarted = f.newLibrary()
        assertEquals(setOf("1"), restarted.likedIdsOrNull(f.idA))
        assertTrue(restarted.syncLikes(f.idA))
        assertEquals(1, f.cache.loadLikedTracksOrNull(f.idA.value)?.size)
        assertEquals(setOf("2"), restarted.likedIdsOrNull(f.idB))
    }

}
