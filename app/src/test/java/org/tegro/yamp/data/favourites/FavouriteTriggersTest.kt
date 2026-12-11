package org.tegro.yamp.data.favourites

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
 * Start and pull (docs/favourites.md §2, §4): the providers are built (which registers their syncs), what waited in the queue goes out,
 * then every mirror is read again. A link that is down stops an account at its first kind and says nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FavouriteTriggersTest {
    private lateinit var db: CacheDatabase
    private lateinit var store: FavouriteStore
    private val syncs = FavouriteSyncs()
    private val account = AccountId.jellyfin("srv", "alex")
    private val calls = mutableListOf<String>()
    private var link = true
    private fun album(id: String) = MediaRef("jellyfin@srv", "album", id)

    private val source = object : FavouriteSource {
        override suspend fun read(kind: FavKind): Outcome<List<MediaRef>> {
            if (!link) return Outcome.Err(ProviderError.Network)
            calls += "read $kind"
            return Outcome.Ok(if (kind == FavKind.ALBUM) listOf(album("1")) else emptyList())
        }

        override suspend fun write(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> {
            if (!link) return Outcome.Err(ProviderError.Network)
            calls += "write $kind ${item.id} $on"
            return Outcome.Ok(Unit)
        }
    }

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CacheDatabase::class.java).allowMainThreadQueries().build()
        store = FavouriteStore(db.favourites())
    }

    @After fun close() = db.close()

    private fun triggers(built: () -> Unit) = FavouriteTriggers(built, syncs, CoroutineScope(Dispatchers.Unconfined))

    @Test
    fun aStartBuildsTheProvidersSendsTheQueueThenReadsEveryKind() = runBlocking {
        val sync = FavouriteSync(account, source, store, Dispatchers.Unconfined, setOf(FavKind.TRACK, FavKind.ALBUM))
        var built = 0
        val triggers = triggers { built++; syncs.register(sync) }
        link = false
        sync.set(album("9"), FavKind.ALBUM, true)
        link = true

        triggers.onStart().join()

        assertEquals(1, built)
        // The queue first, then each kind (a refresh flushes again, finding nothing)
        assertEquals(listOf("write ALBUM 9 true", "read TRACK", "read ALBUM"), calls)
        assertTrue(sync.isLoaded(FavKind.TRACK) && sync.isLoaded(FavKind.ALBUM))
        assertEquals("what the service said last", setOf(album("1")), sync.favouriteIdsNow(FavKind.ALBUM))
    }

    @Test
    fun aLinkThatIsDownIsNotAnErrorAndLeavesTheMirrorsUnread() = runBlocking {
        val sync = FavouriteSync(account, source, store, Dispatchers.Unconfined, setOf(FavKind.TRACK, FavKind.ALBUM)).also { syncs.register(it) }
        link = false

        triggers { }.onPull().join()

        assertTrue(calls.isEmpty())
        assertEquals(false, sync.isLoaded(FavKind.TRACK))
    }

    private fun FavouriteSync.favouriteIdsNow(kind: FavKind) = runBlocking { favouriteIds(kind).first() }
}
