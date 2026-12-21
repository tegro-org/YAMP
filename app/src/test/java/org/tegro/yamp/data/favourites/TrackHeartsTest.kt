package org.tegro.yamp.data.favourites

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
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

    private fun hearts(favourites: Map<AccountId, Favorites?>) = ProviderTrackHearts { favourites[it] }

    @Test
    fun `a Yandex track requires a named provider with track favourites`() {
        assertTrue(hearts(mapOf(yandexA to Fav(tracks))).canHeart(yandexTrack, yandexA))
        assertFalse("its provider has no favourites", hearts(mapOf(yandexA to null)).canHeart(yandexTrack, yandexA))
        assertFalse("none for tracks", hearts(mapOf(yandexA to Fav(setOf(FavKind.ALBUM)))).canHeart(yandexTrack, yandexA))
        assertFalse("no account in context", hearts(mapOf(yandexA to Fav(tracks))).canHeart(yandexTrack, null))
    }

    @Test
    fun `the row's own account wins over the context`() {
        val byAccount = mapOf(yandexA to Fav(tracks), yandexB to null)
        assertTrue(hearts(byAccount).canHeart(yandexTrack, yandexA))
        assertFalse("B's provider has no favourites: none on its rows", hearts(byAccount).canHeart(yandexTrack, yandexB))
        assertFalse("an account that is not signed in", hearts(byAccount).canHeart(yandexTrack, AccountId.yandex("999")))
    }

    @Test
    fun `a Jellyfin track is decided by the named user, not the shared server`() {
        assertTrue(hearts(mapOf(jellyfin to Fav(tracks))).canHeart(jellyfinTrack, jellyfin))
        assertFalse("an old server: favourites that cannot take tracks", hearts(mapOf(jellyfin to Fav(emptySet()))).canHeart(jellyfinTrack, jellyfin))
        assertFalse("no favourites yet", hearts(mapOf(jellyfin to null, yandexA to Fav(tracks))).canHeart(jellyfinTrack, jellyfin))
        assertFalse("the context's capability is not the track's", hearts(mapOf(yandexA to Fav(tracks))).canHeart(jellyfinTrack, jellyfin))
        assertTrue("a page names its account", hearts(mapOf(jellyfin to Fav(tracks))).canHeart(jellyfinTrack, jellyfin))
    }

    @Test
    fun `a This device track gets a heart as soon as its provider has favourites`() {
        assertFalse(hearts(mapOf(device to null)).canHeart(localTrack, device))
        assertTrue(hearts(mapOf(device to Fav(tracks))).canHeart(localTrack, device))
    }

    @Test
    fun `a track of an account that is not signed in has no heart and a radio station neither`() {
        val h = hearts(mapOf(jellyfin to Fav(tracks)))
        assertFalse(h.canHeart(jellyfinTrack, null))
        assertFalse(h.canHeart(jellyfinTrack, AccountId.jellyfin("srv", "sam")))
        assertFalse(h.canHeart(track("radio", "station"), jellyfin))
    }

    @Test
    fun `the hearts of a page of one account`() {
        val byAccount = mapOf(yandexA to Fav(tracks), jellyfin to Fav(emptySet()), device to Fav(tracks))
        assertTrue(hearts(byAccount).canHeartIn(yandexA))
        assertFalse(hearts(byAccount).canHeartIn(jellyfin))
        assertTrue(hearts(byAccount).canHeartIn(device))
        assertFalse(hearts(byAccount).canHeartIn(null))
    }

    @Test
    fun `the one rule is tracks supported`() {
        assertFalse((null as Favorites?).heartsTracks())
        assertFalse(Fav(emptySet()).heartsTracks())
        assertFalse(Fav(setOf(FavKind.ALBUM, FavKind.ARTIST)).heartsTracks())
        assertTrue(Fav(tracks).heartsTracks())
    }
}
