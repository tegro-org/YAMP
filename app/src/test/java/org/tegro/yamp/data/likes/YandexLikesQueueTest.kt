package org.tegro.yamp.data.likes

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.provider.yandex.toYandexTrack

/**
 * The Yandex likes as they behave through the offline queue (Phase 5b step 1: the queue moved from `list_items` to the shared
 * `pending_favourites` table). Characterization: these pass on the old storage and must pass on the new one. The queue is read
 * in its saved form ("LIKE:9"), oldest first. The service starts with A: 1 and B: 2.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class YandexLikesQueueTest {
    private val f = TwoAccountsFixture("likesqueue")

    @Before fun clean() = runBlocking { f.clean() }

    @After fun after() = runBlocking { f.clean() }

    private fun like(track: String, liked: Boolean, account: org.tegro.yamp.domain.account.AccountId = f.idA): Throwable? {
        val done = CompletableDeferred<Throwable?>()
        f.library.changeLike(f.track(track).toYandexTrack(), liked, account) { done.complete(it) }
        return runBlocking { done.await() }
    }

    private fun synced() = runBlocking { f.synced() }

    private fun queue(account: org.tegro.yamp.domain.account.AccountId = f.idA) = runBlocking { f.cache.loadPendingReactions(account.value) }

    @Test
    fun likeAndUnlikeOnlineGoStraightToTheServiceAndQueueNothing() {
        synced()
        assertNull(like("9", true))
        assertEquals(listOf("9", "1"), f.liked[f.a.uid])
        assertEquals(setOf("9", "1"), f.library.likedIdsOf(f.idA))
        assertNull(like("9", false))
        assertEquals(listOf("1"), f.liked[f.a.uid])
        assertEquals(setOf("1"), f.library.likedIdsOf(f.idA))
        assertEquals(
            listOf("POST /users/301/likes/tracks/add-multiple · token-a", "POST /users/301/likes/tracks/remove · token-a"),
            f.writes()
        )
        assertTrue(queue().isEmpty())
    }

    @Test
    fun dislikeOnlineUnlikesTheLikeFirstAndQueuesNothing() {
        synced()
        assertTrue(f.library.dislike(f.track("1").toYandexTrack(), f.idA))
        f.await("dislike") { f.requests.any { "/dislikes/tracks/add-multiple" in it } }
        assertEquals(
            listOf("POST /users/301/likes/tracks/remove · token-a", "POST /users/301/dislikes/tracks/add-multiple · token-a"),
            f.writes()
        )
        assertEquals("the heart is gone at once", emptySet<String>(), f.library.likedIdsOf(f.idA))
        assertTrue(queue().isEmpty())
    }

    @Test
    fun withoutANetworkTheLikeStandsAndWaitsInTheQueue() {
        synced()
        f.offline = true
        assertNull("no connection is not a refusal", like("9", true))
        assertEquals(setOf("9", "1"), f.library.likedIdsOf(f.idA))
        assertEquals(listOf("LIKE:9"), queue())
        assertEquals("nothing reached the service", listOf("1"), f.liked[f.a.uid])
    }

    @Test
    fun theLastWordAboutATrackIsTheOnlyOneKept() {
        synced()
        f.offline = true
        like("9", true)
        like("1", false)
        like("9", false)
        assertEquals(listOf("UNLIKE:1", "UNLIKE:9"), queue())
        like("1", true)
        assertEquals("the old word about 1 leaves, the new one goes last", listOf("UNLIKE:9", "LIKE:1"), queue())
    }

    @Test
    fun aDislikeWithoutANetworkIsQueuedAndTheHeartIsGone() {
        synced()
        f.offline = true
        assertTrue(f.library.dislike(f.track("1").toYandexTrack(), f.idA))
        f.await("queued") { queue().isNotEmpty() }
        assertEquals(listOf("DISLIKE:1"), queue())
        assertEquals(emptySet<String>(), f.library.likedIdsOf(f.idA))
    }

    @Test
    fun theQueueGoesOutOldestFirstAndIsEmptyAfterwards() = runBlocking {
        synced()
        f.offline = true
        like("8", true)
        like("2", false, f.idB)
        like("9", true)
        assertEquals(listOf("LIKE:8", "LIKE:9"), queue())
        f.offline = false
        f.requests.clear()

        f.library.flushAllPendingReactions()

        assertEquals(
            listOf(
                "POST /users/301/likes/tracks/add-multiple · token-a",
                "POST /users/301/likes/tracks/add-multiple · token-a",
                "POST /users/302/likes/tracks/remove · token-b"
            ),
            f.writes()
        )
        assertEquals(listOf("9", "8", "1"), f.liked[f.a.uid])
        assertEquals(emptyList<String>(), f.liked[f.b.uid])
        assertTrue(queue().isEmpty() && queue(f.idB).isEmpty())
    }

    @Test
    fun aDislikeInTheQueueSendsTheUnlikeThenTheDislike() = runBlocking {
        synced()
        f.offline = true
        f.library.dislike(f.track("1").toYandexTrack(), f.idA)
        f.await("queued") { queue().isNotEmpty() }
        f.offline = false
        f.requests.clear()
        f.library.flushPendingReactions(f.idA)
        assertEquals(
            listOf("POST /users/301/likes/tracks/remove · token-a", "POST /users/301/dislikes/tracks/add-multiple · token-a"),
            f.writes()
        )
        assertTrue(queue().isEmpty())
    }

    @Test
    fun aLostConnectionStopsTheFlushAndKeepsTheRestInOrder() = runBlocking {
        synced()
        f.offline = true
        like("7", true)
        like("8", true)
        like("9", true)
        f.offline = false
        f.offlineAfterWrites = 1
        f.library.flushPendingReactions(f.idA)
        assertEquals("the first went, the second hit the lost link and stopped", listOf("LIKE:8", "LIKE:9"), queue())
        assertEquals(listOf("7", "1"), f.liked[f.a.uid])

        f.offlineAfterWrites = null
        f.library.flushPendingReactions(f.idA)
        assertTrue(queue().isEmpty())
        assertEquals(listOf("9", "8", "7", "1"), f.liked[f.a.uid])
    }

    @Test
    fun aRefusedQueuedChangeIsDroppedNotSentAgain() = runBlocking {
        synced()
        f.offline = true
        like("9", true)
        f.offline = false
        f.refused += f.a.token
        f.library.flushPendingReactions(f.idA)
        assertTrue("sending it again will not help", queue().isEmpty())
        assertEquals(listOf("1"), f.liked[f.a.uid])
    }

    @Test
    fun aRefusedLikeIsTakenBackAndNotQueued() {
        synced()
        f.refused += f.a.token
        assertNotNull(like("9", true))
        assertEquals(setOf("1"), f.library.likedIdsOf(f.idA))
        assertNotNull(like("1", false))
        assertEquals("a refused unlike puts the heart back", setOf("1"), f.library.likedIdsOf(f.idA))
        assertTrue(queue().isEmpty())
    }

    @Test
    fun aLikeOfTheOtherAccountIsQueuedUnderItsOwnKeyAndSurvivesARestart() = runBlocking {
        synced()
        f.offline = true
        like("9", true, f.idB)
        assertTrue(queue().isEmpty())
        assertEquals(listOf("LIKE:9"), queue(f.idB))

        val restarted = f.newLibrary()
        f.offline = false
        f.requests.clear()
        restarted.flushAllPendingReactions()
        assertEquals(listOf("POST /users/302/likes/tracks/add-multiple · token-b"), f.writes())
        assertEquals(listOf("9", "2"), f.liked[f.b.uid])
        assertTrue(queue(f.idB).isEmpty())
    }

    @Test
    fun theUndoOfADislikeWithoutANetworkQueuesTheLikeAgain() {
        synced()
        f.offline = true
        f.library.undoDislike(f.track("1").toYandexTrack(), wasLiked = true, account = f.idA)
        f.await("queued") { queue().isNotEmpty() }
        assertEquals(listOf("LIKE:1"), queue())
    }

    @Test
    fun developerListInvalidationPreservesAPendingUnlikeAndTheWave() = runBlocking {
        f.synced()
        f.offline = true
        assertNull(like("2", false, f.idB))
        val owner = f.idB.value
        val tracks = listOf(f.track("42").toYandexTrack())
        f.cache.saveWaveQueue(owner, tracks)
        f.cache.saveRecentTrackIds(owner, listOf("42"))
        f.cache.savePlaylistTracks(owner, "7", 1, tracks)
        f.library.invalidateLists(f.idB)
        assertEquals(listOf("UNLIKE:2"), queue(f.idB))
        assertEquals(listOf("42"), f.cache.loadWaveQueue(owner).map { it.idString })
        assertEquals(listOf("42"), f.cache.loadRecentTrackIds(owner))
        assertTrue(f.cache.loadLastPlaylistTracks(owner, "7").isEmpty())
        assertNull(f.cache.loadLikesRevision(owner))
        assertEquals(setOf("1"), f.library.likedIdsOf(f.idA))
        f.offline = false
        f.library.flushAllPendingReactions()
        assertEquals(listOf("POST /users/302/likes/tracks/remove · token-b"), f.writes())
    }
}
