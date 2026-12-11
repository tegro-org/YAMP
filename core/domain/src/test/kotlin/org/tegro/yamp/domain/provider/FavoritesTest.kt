package org.tegro.yamp.domain.provider

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

class FavoritesTest {
    private fun track(id: String) = Track(TrackRef.of("fake", id), id, emptyList(), null, null, null, false)
    private fun err(outcome: Outcome<*>): ProviderError = (outcome as Outcome.Err).error

    /** An implementer of 5a: tracks only, none of the 5b members overridden. */
    private class TracksOnly(liked: Set<TrackRef> = emptySet()) : Favorites {
        override val likedIds = MutableStateFlow(liked)
        override val likedTracks = MutableStateFlow<List<Track>>(emptyList())
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
    }

    /** A provider that lists albums as well and takes writes only for what it lists. */
    private class WithAlbums(override val supports: Set<FavKind>) : Favorites by TracksOnly() {
        val written = mutableListOf<String>()
        override suspend fun set(item: MediaRef, kind: FavKind, on: Boolean): Outcome<Unit> = gated(kind) {
            written += "$kind ${item.id} $on"
            Outcome.Ok(Unit)
        }
    }

    @Test
    fun `an implementer of 5a holds tracks only and no reason`() {
        val favourites = TracksOnly()
        assertEquals(setOf(FavKind.TRACK), favourites.supports)
        assertTrue(favourites.can(FavKind.TRACK))
        assertFalse(favourites.can(FavKind.ALBUM))
        assertEquals(null, favourites.unavailableReason)
        assertEquals(4, FavKind.entries.size)
    }

    @Test
    fun `the heart ids of tracks are the liked ones and any other kind is empty`() = runBlocking {
        val favourites = TracksOnly(setOf(TrackRef.of("fake", "a"), TrackRef.of("fake", "b")))
        assertEquals(setOf(TrackRef.of("fake", "a").ref, TrackRef.of("fake", "b").ref), favourites.favouriteIds(FavKind.TRACK).first())
        assertEquals(emptySet<MediaRef>(), favourites.favouriteIds(FavKind.ALBUM).first())
    }

    @Test
    fun `a kind outside supports is Unsupported with that kind and nothing is written`() = runBlocking {
        val favourites = WithAlbums(setOf(FavKind.TRACK, FavKind.ALBUM))
        val artist = MediaRef("fake", "artist", "x")
        assertEquals(ProviderError.Unsupported(FavKind.ARTIST), err(favourites.set(artist, FavKind.ARTIST, true)))
        assertEquals(Outcome.Ok(Unit), favourites.set(MediaRef("fake", "album", "y"), FavKind.ALBUM, true))
        assertEquals(listOf("ALBUM y true"), favourites.written)
    }

    @Test
    fun `the default list and write of an implementer without the kind are Unsupported`() = runBlocking {
        val favourites = TracksOnly()
        assertEquals(ProviderError.Unsupported(FavKind.PLAYLIST), err(favourites.favourites(FavKind.PLAYLIST)))
        assertEquals(ProviderError.Unsupported(FavKind.ALBUM), err(favourites.set(MediaRef("fake", "album", "y"), FavKind.ALBUM, true)))
        assertEquals(Outcome.Ok(emptyList<MediaRef>()), favourites.favourites(FavKind.TRACK))
    }

    @Test
    fun `Unsupported of a playlist op and of a kind are different errors`() {
        assertNotEquals(ProviderError.Unsupported(PlaylistOp.ADD), ProviderError.Unsupported(FavKind.TRACK))
        assertEquals(ProviderError.Unsupported(PlaylistOp.ADD), ProviderError.Unsupported(PlaylistOp.ADD))
    }
}
