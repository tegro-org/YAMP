package org.tegro.yamp.data.download

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef

/** The keep rule's read of a Jellyfin account's favourite tracks (5b): the mirror, no network, failing closed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MirrorLikesTest {
    private lateinit var db: CacheDatabase
    private lateinit var store: FavouriteStore
    private val home = AccountId.jellyfin("srv", "alex")
    private val partner = AccountId.jellyfin("srv", "sam")

    private fun track(id: String) = MediaRef("jellyfin@srv", "track", id)

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CacheDatabase::class.java).allowMainThreadQueries().build()
        store = FavouriteStore(db.favourites())
    }

    @After
    fun close() = db.close()

    @Test
    fun aMirrorNeverReadFromTheServerIsUnreadableEvenWhenItHoldsHeartsMadeMeanwhile() = runBlocking {
        assertEquals(LikesRead.Unreadable, store.favouriteTrackLikes(home))

        // A heart made before the first read (offline start) fills the mirror but does not say it was read
        store.mirrorItem(home.value, FavKind.TRACK, track("t1"), true)
        assertEquals(LikesRead.Unreadable, store.favouriteTrackLikes(home))
    }

    @Test
    fun aMirrorReadFromTheServerGivesTheItemIdsAndAnEmptyOneIsNothingFavourite() = runBlocking {
        store.replaceMirrorFromService(home.value, FavKind.TRACK, listOf(track("t1"), track("t2")))
        store.replaceMirrorFromService(partner.value, FavKind.TRACK, emptyList())

        assertEquals(LikesRead.Ok(setOf("t1", "t2")), store.favouriteTrackLikes(home))
        assertEquals("read and empty: really nothing", LikesRead.Ok(emptySet<String>()), store.favouriteTrackLikes(partner))
    }

    @Test
    fun onlyTheTrackKindCounts() = runBlocking {
        store.replaceMirrorFromService(home.value, FavKind.ALBUM, listOf(MediaRef("jellyfin@srv", "album", "al1")))
        assertEquals("the albums were read, the tracks were not", LikesRead.Unreadable, store.favouriteTrackLikes(home))
    }

    @Test
    fun aStorageErrorIsUnreadableNotAnEmptyList() = runBlocking {
        val failing = FavouriteStore(object : org.tegro.yamp.data.cache.FavouriteDao by db.favourites() {
            override suspend fun marker(account: String, key: String): String? = throw java.io.IOException("disk")
        })
        assertEquals(LikesRead.Unreadable, failing.favouriteTrackLikes(home))
    }

    @Test
    fun theKeepRuleOverTheRealMirrorHoldsAFavouriteAndReleasesAnUnfavourite() = runBlocking {
        store.replaceMirrorFromService(home.value, FavKind.TRACK, listOf(track("jf1")))
        val reader = LikesReader { account -> store.favouriteTrackLikes(account) }

        assertEquals(LikesRead.Ok(setOf("jf1")), reader.likedIds(home))

        // The heart tap: the mirror changes at once
        store.mirrorItem(home.value, FavKind.TRACK, track("jf1"), false)
        assertEquals(LikesRead.Ok(emptySet<String>()), reader.likedIds(home))
    }

    @Test
    fun forgettingAnAccountTakesItsMirrorQueueAndMarksButNoOtherAccounts() = runBlocking {
        store.replaceMirrorFromService(home.value, FavKind.TRACK, listOf(track("t1")))
        store.replaceMirrorFromService(partner.value, FavKind.TRACK, listOf(track("t2")))
        store.queue(home.value, FavKind.ALBUM, MediaRef("jellyfin@srv", "album", "al1"), org.tegro.yamp.data.favourites.Wanted.LIKE)

        store.forget(home.value)

        assertEquals(LikesRead.Unreadable, store.favouriteTrackLikes(home))
        assertEquals(emptyList<Any>(), store.pending(home.value))
        assertEquals(LikesRead.Ok(setOf("t2")), store.favouriteTrackLikes(partner))
    }
}
