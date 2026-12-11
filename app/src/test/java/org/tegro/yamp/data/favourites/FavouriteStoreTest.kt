package org.tegro.yamp.data.favourites

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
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
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef

/** The shared queue and the mirror (docs/favourites.md §2, §3) over a real database: last change wins, order, flush rules, owner keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FavouriteStoreTest {
    private lateinit var db: CacheDatabase
    private var now = 1_000L
    private lateinit var store: FavouriteStore

    private fun ref(kind: String, id: String) = MediaRef("jellyfin@s", kind, id)
    private val album1 = ref("album", "1")
    private val album2 = ref("album", "2")
    private val track1 = ref("track", "1")

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CacheDatabase::class.java).allowMainThreadQueries().build()
        store = FavouriteStore(db.favourites()) { now }
    }

    @After fun close() = db.close()

    private suspend fun sentOf(account: String, answer: (PendingFavourite) -> Outcome<Unit> = { Outcome.Ok(Unit) }): List<String> {
        val sent = mutableListOf<String>()
        store.flush(account, FavKind.entries.toSet()) { change ->
            sent += "${change.wanted} ${change.item.id}"
            answer(change)
        }
        return sent
    }

    @Test
    fun theLastChangeAboutAnItemWinsAndGoesLast() = runBlocking {
        store.queue("a", FavKind.ALBUM, album1, Wanted.LIKE)
        store.queue("a", FavKind.ALBUM, album2, Wanted.LIKE)
        store.queue("a", FavKind.ALBUM, album1, Wanted.UNLIKE)
        assertEquals(listOf("LIKE 2", "UNLIKE 1"), store.pending("a").map { "${it.wanted} ${it.item.id}" })
    }

    @Test
    fun theOrderHoldsEvenWhenTheClockStandsStillOrGoesBack() = runBlocking {
        store.queue("a", FavKind.ALBUM, album1, Wanted.LIKE)
        now = 500
        store.queue("a", FavKind.ALBUM, album2, Wanted.LIKE)
        store.queue("a", FavKind.TRACK, track1, Wanted.LIKE)
        val times = store.pending("a").map { it.queuedAt }
        assertEquals(times.sorted(), times)
        assertEquals(3, times.toSet().size)
        assertEquals(listOf("1", "2", "1"), store.pending("a").map { it.item.id })
    }

    @Test
    fun aKindIsAnItemOfItsOwnAndAccountsStayApart() = runBlocking {
        store.queue("a", FavKind.ALBUM, album1, Wanted.LIKE)
        store.queue("a", FavKind.TRACK, album1, Wanted.UNLIKE)
        store.queue("b", FavKind.ALBUM, album1, Wanted.UNLIKE)
        assertEquals(2, store.pending("a").size)
        assertEquals(listOf(Wanted.UNLIKE), store.pending("b").map { it.wanted })
        assertEquals(setOf("a", "b"), store.accountsWithPending().toSet())
    }

    @Test(expected = IllegalArgumentException::class)
    fun onlyATrackCanBeDisliked() {
        runBlocking { store.queue("a", FavKind.ALBUM, album1, Wanted.DISLIKE) }
    }

    @Test
    fun aDislikeIsTheTracksLastWordLikeAnyOther() = runBlocking {
        store.queue("a", FavKind.TRACK, track1, Wanted.LIKE)
        store.queue("a", FavKind.TRACK, track1, Wanted.DISLIKE)
        assertEquals(listOf(Wanted.DISLIKE), store.pending("a").map { it.wanted })
    }

    @Test
    fun theFlushSendsOldestFirstOneAtATimeAndEmptiesTheQueue() = runBlocking {
        store.queue("a", FavKind.ALBUM, album1, Wanted.LIKE)
        store.queue("a", FavKind.ALBUM, album2, Wanted.UNLIKE)
        store.queue("b", FavKind.ALBUM, album2, Wanted.LIKE)
        assertEquals(listOf("LIKE 1", "UNLIKE 2"), sentOf("a"))
        assertTrue(store.pending("a").isEmpty())
        assertEquals("another account's queue is not touched", 1, store.pending("b").size)
    }

    @Test
    fun aLinkThatIsDownStopsTheFlushAndKeepsThatChangeAndTheRest() = runBlocking {
        listOf("1", "2", "3").forEach { store.queue("a", FavKind.ALBUM, ref("album", it), Wanted.LIKE) }
        val sent = sentOf("a") { if (it.item.id == "2") Outcome.Err(ProviderError.Timeout) else Outcome.Ok(Unit) }
        assertEquals(listOf("LIKE 1", "LIKE 2"), sent)
        assertEquals(listOf("2", "3"), store.pending("a").map { it.item.id })
    }

    @Test
    fun aRefusalIsDroppedHeardAndTheFlushGoesOn() = runBlocking {
        listOf("1", "2", "3").forEach { store.queue("a", FavKind.ALBUM, ref("album", it), Wanted.LIKE) }
        val refused = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val n = store.flush("a", setOf(FavKind.ALBUM), onRefused = { change, error -> refused += "${change.item.id} $error" }) {
            sent += it.item.id
            if (it.item.id == "2") Outcome.Err(ProviderError.Forbidden) else Outcome.Ok(Unit)
        }
        assertEquals(listOf("1", "2", "3"), sent)
        assertEquals(2, n)
        assertEquals(listOf("2 ${ProviderError.Forbidden}"), refused)
        assertTrue(store.pending("a").isEmpty())
    }

    @Test
    fun aFlushTakesOnlyTheKindsItIsGiven() = runBlocking {
        store.queue("a", FavKind.ALBUM, album1, Wanted.LIKE)
        store.queue("a", FavKind.TRACK, track1, Wanted.LIKE)
        store.flush("a", setOf(FavKind.TRACK)) { Outcome.Ok(Unit) }
        assertEquals(listOf(FavKind.ALBUM), store.pending("a").map { it.kind })
    }

    @Test
    fun theMirrorKeepsTheServicesOrderAndAnUnreadKindIsNotLoaded() = runBlocking {
        assertFalse(store.isLoaded("a", FavKind.ALBUM))
        store.replaceMirrorFromService("a", FavKind.ALBUM, listOf(album2, album1))
        assertTrue(store.isLoaded("a", FavKind.ALBUM))
        assertFalse("another kind is its own", store.isLoaded("a", FavKind.ARTIST))
        assertEquals(listOf(album2, album1), store.mirrored("a", FavKind.ALBUM))

        now += 10
        store.mirrorItem("a", FavKind.ALBUM, ref("album", "3"), true)
        assertEquals(listOf("3", "2", "1"), store.mirrored("a", FavKind.ALBUM).map { it.id })
        store.mirrorItem("a", FavKind.ALBUM, album2, false)
        assertEquals(listOf("3", "1"), store.mirrored("a", FavKind.ALBUM).map { it.id })
        assertEquals(emptyList<MediaRef>(), store.mirrored("b", FavKind.ALBUM))
    }

    @Test
    fun anAccountsRowsFollowARenameAndGoWithAClear() = runBlocking {
        store.queue("old", FavKind.ALBUM, album1, Wanted.LIKE)
        store.queue("old", FavKind.ALBUM, album2, Wanted.LIKE)
        store.queue("new", FavKind.ALBUM, album2, Wanted.UNLIKE)
        store.replaceMirrorFromService("old", FavKind.ALBUM, listOf(album1))
        assertTrue("an account that has only a queue is still an owner", "old" in db.dao().owners())

        db.dao().renameOwner("old", "new")

        assertEquals("what the new key already had stays", listOf("UNLIKE 2", "LIKE 1").sorted(), store.pending("new").map { "${it.wanted} ${it.item.id}" }.sorted())
        assertTrue(store.pending("old").isEmpty())
        assertEquals(listOf(album1), store.mirrored("new", FavKind.ALBUM))
        assertTrue(store.mirrored("old", FavKind.ALBUM).isEmpty())

        db.dao().deleteOwner("new")
        assertTrue(store.pending("new").isEmpty() && store.mirrored("new", FavKind.ALBUM).isEmpty())
        assertFalse("the mark goes with the account", store.isLoaded("new", FavKind.ALBUM))
    }

    @Test
    fun clearingEverythingClearsTheQueueAndTheMirror() = runBlocking {
        store.queue("a", FavKind.ALBUM, album1, Wanted.LIKE)
        store.replaceMirrorFromService("a", FavKind.ALBUM, listOf(album1))
        db.dao().deleteAll()
        assertTrue(store.pending("a").isEmpty() && store.mirrored("a", FavKind.ALBUM).isEmpty())
    }
}
