package org.tegro.yamp.data.favourites

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/**
 * docs/favourites.md §7, step 2: a heart is decided by the track's own account's provider (`Favorites.can(TRACK)`), never
 * by a hard-coded service. Hidden, not disabled, for a provider with no favourites or none for tracks.
 */
class TrackHeartsTest {
    private val yandexA = AccountId.yandex("301")
    private val yandexB = AccountId.yandex("302")
    private val jellyfin = AccountId.jellyfin("srv", "alex")
    private val device = AccountId.local()

    private class Fav(override val supports: Set<FavKind>) : Favorites {
        override val likedIds = MutableStateFlow(emptySet<TrackRef>())
        override val likedTracks = MutableStateFlow(emptyList<Track>())
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
    }

    private fun track(provider: String, id: String = "1") = Track(TrackRef.of(provider, id), id, emptyList(), null, null, null, false)
    private val yandexTrack = track("yandex")
    private val jellyfinTrack = track("jellyfin@srv")
    private val localTrack = track("local")

    private val tracks = setOf(FavKind.TRACK)

    /** The accounts that have favourites, the account in context, and the accounts the refs of other providers name. */
    private fun hearts(favourites: Map<AccountId, Favorites?>, context: AccountId? = yandexA) = ProviderTrackHearts(
        favoritesOf = { favourites[it] },
        contextAccount = { context },
        accountOfRef = { ref ->
            when (ref.providerType) {
                "jellyfin" -> jellyfin
                "local" -> device
                else -> null
            }
        }
    )

    @Test
    fun `a Yandex track without an account asks the account in context`() {
        assertTrue(hearts(mapOf(yandexA to Fav(tracks))).canHeart(yandexTrack))
        assertFalse("its provider has no favourites", hearts(mapOf(yandexA to null)).canHeart(yandexTrack))
        assertFalse("none for tracks", hearts(mapOf(yandexA to Fav(setOf(FavKind.ALBUM)))).canHeart(yandexTrack))
        assertFalse("no account in context", hearts(mapOf(yandexA to Fav(tracks)), context = null).canHeart(yandexTrack))
    }

    @Test
    fun `the row's own account wins over the context`() {
        val byAccount = mapOf(yandexA to Fav(tracks), yandexB to null)
        assertTrue(hearts(byAccount).canHeart(yandexTrack, yandexA))
        assertFalse("B's provider has no favourites: none on its rows", hearts(byAccount).canHeart(yandexTrack, yandexB))
        assertFalse("an account that is not signed in", hearts(byAccount).canHeart(yandexTrack, AccountId.yandex("999")))
    }

    @Test
    fun `a Jellyfin track is decided by the account its ref names`() {
        assertTrue(hearts(mapOf(jellyfin to Fav(tracks))).canHeart(jellyfinTrack))
        assertFalse("an old server: favourites that cannot take tracks", hearts(mapOf(jellyfin to Fav(emptySet()))).canHeart(jellyfinTrack))
        assertFalse("no favourites yet", hearts(mapOf(jellyfin to null, yandexA to Fav(tracks))).canHeart(jellyfinTrack))
        assertFalse("the context's capability is not the track's", hearts(mapOf(yandexA to Fav(tracks))).canHeart(jellyfinTrack))
        assertTrue("a page names its account", hearts(mapOf(jellyfin to Fav(tracks))).canHeart(jellyfinTrack, jellyfin))
    }

    @Test
    fun `a This device track gets a heart as soon as its provider has favourites`() {
        assertFalse(hearts(mapOf(device to null)).canHeart(localTrack))
        assertTrue(hearts(mapOf(device to Fav(tracks))).canHeart(localTrack))
    }

    @Test
    fun `a track of an account that is not signed in has no heart and a radio station neither`() {
        val noAccountForRefs = ProviderTrackHearts({ Fav(tracks) }, { yandexA }, { null })
        assertFalse(noAccountForRefs.canHeart(jellyfinTrack))
        assertFalse(noAccountForRefs.canHeart(track("radio", "station")))
    }

    @Test
    fun `the hearts of a page of one account`() {
        val byAccount = mapOf(yandexA to Fav(tracks), jellyfin to Fav(emptySet()), device to Fav(tracks))
        assertTrue(hearts(byAccount).canHeartIn(yandexA))
        assertFalse(hearts(byAccount).canHeartIn(jellyfin))
        assertTrue(hearts(byAccount).canHeartIn(device))
        assertTrue("no account: the context's", hearts(byAccount).canHeartIn(null))
        assertFalse(hearts(byAccount, context = null).canHeartIn(null))
    }

    @Test
    fun `a menu opened from the player finds the account of another provider's track`() {
        val h = hearts(emptyMap())
        assertEquals(jellyfin, h.otherAccountOf(jellyfinTrack))
        assertEquals(device, h.otherAccountOf(localTrack))
        assertNull("a Yandex track is the context's", h.otherAccountOf(yandexTrack))
    }

    @Test
    fun `the account a heart writes to`() {
        val context = { yandexA }
        val ofRef = { ref: MediaRef -> if (ref.providerType == "jellyfin") jellyfin else null }
        assertEquals(yandexB, heartAccountOf(yandexTrack.ref.ref, yandexB, context, ofRef))
        assertEquals(yandexA, heartAccountOf(yandexTrack.ref.ref, null, context, ofRef))
        assertEquals(jellyfin, heartAccountOf(jellyfinTrack.ref.ref, null, context, ofRef))
        assertNull(heartAccountOf(localTrack.ref.ref, null, context, ofRef))
        assertNull(heartAccountOf(null, null, context, ofRef))
    }

    @Test
    fun `the one rule is tracks supported`() {
        assertFalse((null as Favorites?).heartsTracks())
        assertFalse(Fav(emptySet()).heartsTracks())
        assertFalse(Fav(setOf(FavKind.ALBUM, FavKind.ARTIST)).heartsTracks())
        assertTrue(Fav(tracks).heartsTracks())
    }
}
