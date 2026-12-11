package org.tegro.yamp.presentation.likes

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.favourites.ProviderItemHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/**
 * docs/favourites.md §7 (step 3b), the one rule behind every header heart and ⋮ row of an album, artist or playlist: the item's own
 * account's provider says so by its capability for that kind; the context account only for a page that names none.
 */
class ItemHeartsTest {
    private val yandex = AccountId.yandex("301")
    private val jellyfin = AccountId.jellyfin("srv", "alex")
    private val local = AccountId.local()

    /** A provider whose favourites hold [supports]; [ids] per kind is what its hearts show. */
    private class Provider(override val supports: Set<FavKind>) : Favorites {
        val ids = mutableMapOf<FavKind, MutableStateFlow<Set<MediaRef>>>()
        override val likedIds = MutableStateFlow(emptySet<TrackRef>())
        override val likedTracks = MutableStateFlow(emptyList<Track>())
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
        override fun favouriteIds(kind: FavKind): Flow<Set<MediaRef>> = ids.getOrPut(kind) { MutableStateFlow(emptySet()) }
    }

    private val album = MediaRef("jellyfin@srv", "album", "a1")
    private val flips = mutableListOf<Triple<AccountId, MediaRef, FavKind>>()
    private val removes = mutableListOf<Triple<AccountId, MediaRef, FavKind>>()
    private val providers = mapOf<AccountId, Favorites>(
        jellyfin to Provider(FavKind.entries.toSet()),
        yandex to Provider(setOf(FavKind.TRACK)),
        local to Provider(setOf(FavKind.TRACK, FavKind.ALBUM))
    )
    private fun hearts(context: AccountId? = yandex) =
        ProviderItemHearts({ providers[it] }, { context }, { account, item, kind -> flips += Triple(account, item, kind) }, { account, item, kind -> removes += Triple(account, item, kind) })

    @Test
    fun theCapabilityOfTheItemsOwnAccountDecidesPerKind() {
        val h = hearts()
        assertTrue(h.canHeart(jellyfin, FavKind.ALBUM))
        assertTrue(h.canHeart(jellyfin, FavKind.PLAYLIST))
        assertTrue(h.canHeart(jellyfin, FavKind.ARTIST))
        assertTrue("This device here has albums only", h.canHeart(local, FavKind.ALBUM))
        assertFalse(h.canHeart(local, FavKind.ARTIST))
        assertFalse("Yandex has tracks only until its albums arrive (step 5)", h.canHeart(yandex, FavKind.ALBUM))
    }

    @Test
    fun aPageThatNamesNoAccountIsTheContextsAndAnotherAccountIsNever() {
        val h = hearts(context = jellyfin)
        assertTrue(h.canHeart(null, FavKind.ALBUM))
        assertFalse("an explicit account is not replaced by the context", h.canHeart(yandex, FavKind.ALBUM))
        assertFalse("no context, no account: nothing to write to", hearts(context = null).canHeart(null, FavKind.ALBUM))
    }

    @Test
    fun anAccountWithNoProviderHasNoHeart() {
        assertFalse(hearts().canHeart(AccountId.jellyfin("gone", "bob"), FavKind.ALBUM))
    }

    @Test
    fun theStateIsTheAccountsOwnSetAndNothingWhereItCannot() = runBlocking {
        (providers.getValue(jellyfin) as Provider).favouriteIds(FavKind.ALBUM)
        (providers.getValue(jellyfin) as Provider).ids.getValue(FavKind.ALBUM).value = setOf(album)
        val h = hearts()
        assertEquals(setOf(album), h.favouriteIds(jellyfin, FavKind.ALBUM).first())
        assertEquals("a kind the account cannot favourite is never subscribed", emptyList<Set<MediaRef>>(), h.favouriteIds(yandex, FavKind.ALBUM).let { flow ->
            val seen = mutableListOf<Set<MediaRef>>()
            flow.collect { seen += it }
            seen
        })
    }

    @Test
    fun aFlipGoesToTheNamedAccountOrTheContext() {
        val h = hearts(context = yandex)
        h.toggle(jellyfin, album, FavKind.ALBUM)
        h.toggle(null, MediaRef("yandex", "album", "9"), FavKind.ALBUM)
        assertEquals(listOf(Triple(jellyfin, album, FavKind.ALBUM), Triple(yandex, MediaRef("yandex", "album", "9"), FavKind.ALBUM)), flips)
        hearts(context = null).toggle(null, album, FavKind.ALBUM)
        assertEquals("no account at all: nothing is sent", 2, flips.size)
    }

    @Test
    fun aRemovalGoesToTheNamedAccountOrTheContextAndIsNotAFlip() {
        val h = hearts(context = yandex)
        h.remove(jellyfin, album, FavKind.ALBUM)
        h.remove(null, MediaRef("yandex", "album", "9"), FavKind.ALBUM)
        assertEquals(listOf(Triple(jellyfin, album, FavKind.ALBUM), Triple(yandex, MediaRef("yandex", "album", "9"), FavKind.ALBUM)), removes)
        hearts(context = null).remove(null, album, FavKind.ALBUM)
        assertEquals("no account at all: nothing is sent", 2, removes.size)
        assertTrue("a removal is not a flip", flips.isEmpty())
    }
}
