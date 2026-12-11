package org.tegro.yamp.data.favourites

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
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
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef

/**
 * [FavouriteSync] over a real database and a fake service (docs/favourites.md §3): the heart flips at once; a link that is down keeps
 * the change queued without a revert; a refusal puts back that one item and is said; the last change wins; the queue goes out in order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FavouriteSyncTest {
    private lateinit var db: CacheDatabase
    private lateinit var store: FavouriteStore
    private val account = AccountId.jellyfin("srv", "alex")
    private val source = FakeSource()
    private val said = mutableListOf<ProviderError>()
    private var ticks = 0

    private fun ref(kind: String, id: String) = MediaRef("jellyfin@srv", kind, id)
    private val a1 = ref("album", "1")
    private val a2 = ref("album", "2")
    private val a3 = ref("album", "3")

    private class FakeSource : FavouriteSource {
        val served = mutableMapOf<FavKind, MutableList<MediaRef>>()
        val calls = mutableListOf<String>()
        var link = true
        var refuse: ProviderError? = null
        var refuseItem: String? = null
        var writesDown = false

        override suspend fun read(kind: FavKind): Outcome<List<MediaRef>> =
            if (!link) Outcome.Err(ProviderError.Network) else Outcome.Ok(served[kind].orEmpty().toList())

        override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
            if (!link || writesDown) return Outcome.Err(ProviderError.Network)
            calls += "$kind ${item.id} $on"
            val error = refuse
            if (error != null && (refuseItem == null || refuseItem == item.id)) return Outcome.Err(error)
            val list = served.getOrPut(kind) { mutableListOf() }
            list.remove(item)
            if (on) list.add(0, item)
            return Outcome.Ok(Unit)
        }
    }

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CacheDatabase::class.java).allowMainThreadQueries().build()
        store = FavouriteStore(db.favourites())
    }

    @After fun close() = db.close()

    private fun sync(kinds: Set<FavKind> = setOf(FavKind.ALBUM, FavKind.ARTIST), from: FavouriteStore = store, acct: AccountId = account) =
        FavouriteSync(acct, source, from, Dispatchers.Unconfined, kinds, onRefusal = { said += it }, onChange = { ticks++ })

    private fun FavouriteSync.shown(kind: FavKind = FavKind.ALBUM) = runBlocking { favouriteIds(kind).first() }

    @Test
    fun aHeartFlipsAndTheChangeGoesToTheServiceAndTicksTheAccount() = runBlocking {
        val sync = sync()
        assertEquals(Outcome.Ok(Unit), sync.set(a1, FavKind.ALBUM, true))
        assertEquals(setOf(a1), sync.shown())
        assertEquals(listOf("ALBUM 1 true"), source.calls)
        assertTrue(store.pending(account.value).isEmpty())
        assertEquals(1, ticks)
        assertTrue(said.isEmpty())

        assertEquals(Outcome.Ok(Unit), sync.set(a1, FavKind.ALBUM, false))
        assertEquals(emptySet<MediaRef>(), sync.shown())
        assertEquals(2, ticks)
    }

    @Test
    fun withoutALinkTheChangeStandsAndWaitsWithNoRevertAndNoRefusal() = runBlocking {
        val sync = sync()
        source.link = false
        assertEquals(Outcome.Ok(Unit), sync.set(a1, FavKind.ALBUM, true))
        assertEquals(setOf(a1), sync.shown())
        assertEquals(listOf("LIKE 1"), store.pending(account.value).map { "${it.wanted} ${it.item.id}" })
        assertTrue(said.isEmpty())
        assertEquals("nothing went through yet", 0, ticks)

        source.link = true
        assertTrue(sync.flush())
        assertTrue(store.pending(account.value).isEmpty())
        assertEquals(listOf("ALBUM 1 true"), source.calls)
        assertEquals(1, ticks)
        assertEquals(setOf(a1), sync.shown())
    }

    @Test
    fun aRefusalPutsBackOnlyThatItemAndSaysWhyThroughTheCallback() = runBlocking {
        val sync = sync()
        sync.set(a2, FavKind.ALBUM, true)
        source.refuse = ProviderError.Forbidden
        source.refuseItem = "1"

        assertEquals(Outcome.Err(ProviderError.Forbidden), sync.set(a1, FavKind.ALBUM, true))
        assertEquals("the other heart is untouched", setOf(a2), sync.shown())
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden), said)
        assertTrue("a refused change is not queued", store.pending(account.value).isEmpty())
        assertEquals("the mirror went back too", setOf(a2), sync(from = store).shown())
        assertEquals("only the successful write ticked", 1, ticks)

        // An unfavourite that is refused puts the heart back on
        source.refuseItem = "2"
        sync.set(a2, FavKind.ALBUM, false)
        assertEquals(setOf(a2), sync.shown())
    }

    @Test
    fun theLastChangeWinsInTheQueueAndNeverGoesOutAsTwo() = runBlocking {
        val sync = sync()
        source.link = false
        sync.set(a1, FavKind.ALBUM, true)
        sync.set(a2, FavKind.ALBUM, true)
        sync.set(a1, FavKind.ALBUM, false)
        assertEquals(listOf("LIKE 2", "UNLIKE 1"), store.pending(account.value).map { "${it.wanted} ${it.item.id}" })
        source.link = true
        sync.flush()
        assertEquals(listOf("ALBUM 2 true", "ALBUM 1 false"), source.calls)
        assertEquals(setOf(a2), sync.shown())
    }

    @Test
    fun aChangeThatGoesThroughReplacesTheOlderWordStillWaiting() = runBlocking {
        val sync = sync()
        source.link = false
        sync.set(a1, FavKind.ALBUM, true)
        source.link = true
        sync.set(a1, FavKind.ALBUM, false)
        assertTrue("the old like must not go out after the unlike", store.pending(account.value).isEmpty())
        assertFalse(sync.flush())
        assertEquals(listOf("ALBUM 1 false"), source.calls)
    }

    @Test
    fun theFlushStopsAtALostLinkKeepsTheRestAndDropsARefusedOneWithItsRefusal() = runBlocking {
        val sync = sync()
        source.link = false
        listOf(a1, a2, a3).forEach { sync.set(it, FavKind.ALBUM, true) }
        source.link = true
        source.refuse = ProviderError.Unavailable("refused")
        source.refuseItem = "2"

        assertTrue(sync.flush())
        assertEquals(listOf("ALBUM 1 true", "ALBUM 2 true", "ALBUM 3 true"), source.calls)
        assertTrue(store.pending(account.value).isEmpty())
        assertEquals(listOf<ProviderError>(ProviderError.Unavailable("refused")), said)
        assertEquals("the refused one is off, the others stand", setOf(a1, a3), sync.shown())
        assertEquals(1, ticks)
    }

    @Test
    fun aFlushThatLosesTheLinkInTheMiddleKeepsTheRestInOrder() = runBlocking {
        val sync = sync()
        source.link = false
        listOf(a1, a2, a3).forEach { sync.set(it, FavKind.ALBUM, true) }
        val flaky = object : FavouriteSource by source {
            override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> =
                if (item.id == "2") Outcome.Err(ProviderError.Timeout) else source.also { it.link = true }.write(item, kind, on)
        }
        val flushing = FavouriteSync(account, flaky, store, Dispatchers.Unconfined, setOf(FavKind.ALBUM), onRefusal = { said += it })
        flushing.flush()
        assertEquals(listOf("ALBUM 1 true"), source.calls)
        assertEquals(listOf("2", "3"), store.pending(account.value).map { it.item.id })
        assertTrue(said.isEmpty())
    }

    @Test
    fun aKindTheSyncDoesNotHoldIsUnsupportedAndNothingIsWritten() = runBlocking {
        val sync = sync(setOf(FavKind.ALBUM))
        assertEquals(Outcome.Err(ProviderError.Unsupported(FavKind.TRACK)), sync.set(ref("track", "1"), FavKind.TRACK, true))
        assertEquals(Outcome.Err(ProviderError.Unsupported(FavKind.ARTIST)), sync.refresh(FavKind.ARTIST))
        assertTrue(source.calls.isEmpty() && store.pending(account.value).isEmpty())
        assertTrue("an unsupported answer is the caller's, not a refusal of the service", said.isEmpty())
    }

    @Test
    fun theMirrorSurvivesARestartAndKindsAreKeptApart() = runBlocking {
        sync().apply {
            set(a1, FavKind.ALBUM, true)
            set(ref("artist", "9"), FavKind.ARTIST, true)
        }
        val restarted = sync()
        assertEquals(setOf(a1), restarted.shown(FavKind.ALBUM))
        assertEquals(setOf(ref("artist", "9")), restarted.shown(FavKind.ARTIST))
        assertFalse("not read from the service yet: not 'nothing liked'", restarted.isLoaded(FavKind.ALBUM))
    }

    @Test
    fun aRefreshSendsTheQueueFirstThenReadsAndKeepsWhatStillWaitsOnTop() = runBlocking {
        val sync = sync()
        source.served[FavKind.ALBUM] = mutableListOf(a2, a1)
        assertEquals(Outcome.Ok(true), sync.refresh(FavKind.ALBUM))
        assertTrue(sync.isLoaded(FavKind.ALBUM))
        assertEquals(listOf(a2, a1), store.mirrored(account.value, FavKind.ALBUM))
        assertEquals(Outcome.Ok(false), sync.refresh(FavKind.ALBUM))

        // The service takes no writes just now: a like and an unlike made meanwhile wait, and a read that has not heard of them
        // must not take them back
        source.writesDown = true
        sync.set(a3, FavKind.ALBUM, true)
        sync.set(a1, FavKind.ALBUM, false)
        assertEquals(Outcome.Ok(false), sync.refresh(FavKind.ALBUM))
        assertEquals(setOf(a3, a2), sync.shown())
        assertEquals(listOf(a3, a2), store.mirrored(account.value, FavKind.ALBUM))
        assertEquals(2, store.pending(account.value).size)

        // Later the queue goes out and the service agrees
        source.writesDown = false
        assertEquals(Outcome.Ok(false), sync.refresh(FavKind.ALBUM))
        assertEquals(listOf("ALBUM 3 true", "ALBUM 1 false"), source.calls)
        assertEquals(setOf(a3, a2), sync.shown())
        assertTrue(store.pending(account.value).isEmpty())
    }

    @Test
    fun aRefreshWithoutALinkAnswersTheErrorAndKeepsTheMirror() = runBlocking {
        val sync = sync()
        sync.set(a1, FavKind.ALBUM, true)
        source.link = false
        sync.set(a2, FavKind.ALBUM, true)
        assertEquals(Outcome.Err(ProviderError.Network), sync.refresh(FavKind.ALBUM))
        assertEquals(setOf(a1, a2), sync.shown())
        assertEquals(1, store.pending(account.value).size)
    }

    @Test
    fun twoAccountsKeepTheirOwnHeartsAndQueues() = runBlocking {
        val other = AccountId.jellyfin("srv", "sam")
        val alex = sync()
        val sam = sync(acct = other)
        source.link = false
        alex.set(a1, FavKind.ALBUM, true)
        sam.set(a2, FavKind.ALBUM, true)
        assertEquals(setOf(a1), alex.shown())
        assertEquals(setOf(a2), sam.shown())
        source.link = true
        assertTrue(alex.flush())
        assertEquals(listOf("ALBUM 1 true"), source.calls)
        assertEquals("sam's change still waits", listOf("2"), store.pending(other.value).map { it.item.id })
    }

    @Test
    fun theRegistryFlushesEveryAccountAndOneFailureDoesNotStopTheNext() = runBlocking {
        val syncs = FavouriteSyncs()
        val other = AccountId.jellyfin("srv", "sam")
        val alex = sync()
        val sam = sync(acct = other)
        syncs.register(alex)
        syncs.register(sam)
        assertEquals(alex, syncs.of(account))
        source.link = false
        alex.set(a1, FavKind.ALBUM, true)
        sam.set(a2, FavKind.ALBUM, true)
        source.link = true

        syncs.flushAll()

        assertEquals(setOf("ALBUM 1 true", "ALBUM 2 true"), source.calls.toSet())
        assertTrue(store.pending(account.value).isEmpty() && store.pending(other.value).isEmpty())

        syncs.unregister(other)
        assertEquals(null, syncs.of(other))
    }

    @Test
    fun theRegistryCarriesRefusalsToOneChannel() = runBlocking {
        val syncs = FavouriteSyncs()
        val heard = mutableListOf<ProviderError>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { syncs.refusals.collect { heard += it } }
        val sync = FavouriteSync(account, source, store, Dispatchers.Unconfined, setOf(FavKind.ALBUM), onRefusal = syncs::refused)
        source.refuse = ProviderError.Forbidden
        sync.set(a1, FavKind.ALBUM, true)
        yield()
        assertEquals(listOf<ProviderError>(ProviderError.Forbidden), heard)
        collecting.cancel()
    }
}
