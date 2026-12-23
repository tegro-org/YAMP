package org.tegro.yamp.presentation.common

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.provider.yandex.toPlaylist
import org.tegro.yamp.data.provider.yandex.toTrack

/** The screens read the same values off a neutral track as they did off the service's track (phase 3 steps 12–13). */
class TrackUiTest {

    private fun dto(id: String, isRadio: Boolean = false, cover: String? = "avatars.yandex.net/get-music-content/1/%%") = TrackDetailsDto(
        id = JsonPrimitive(id), title = "Song", artists = listOf(ArtistDto(name = "A"), ArtistDto(name = "B")),
        coverUri = cover, durationMs = 1000, isRadio = isRadio
    )

    @Test
    fun aTrackReadsAsTheServiceTrackDid() {
        val service = dto("12345:678")
        val track = service.toTrack()
        assertEquals(service.idString, track.id)
        assertEquals(service.coverUri, track.coverUri)
        assertEquals(service.artists.joinToString { it.name.orEmpty() }, track.artistNames)
        assertFalse(track.isRadio)
    }

    @Test
    fun anFmStationIsRadioWithItsStationId() {
        val track = dto("station-7", isRadio = true).toTrack()
        assertTrue(track.isRadio)
        assertEquals("station-7", track.id)
    }

    @Test
    fun aTrackWithoutAnIdOrCoverDoesNotFail() {
        val track = dto("", cover = null).toTrack()
        assertEquals("", track.id)
        assertNull(track.coverUri)
    }

    @Test
    fun aPlaylistKeepsTheServiceCover() {
        val service = UserPlaylistDto(kind = JsonPrimitive(1003), title = "В дорогу", trackCount = 2, ogImage = "avatars.yandex.net/x/%%")
        assertEquals(service.coverUri, service.toPlaylist()?.coverUri)
    }

    @Test
    fun likesExistOnlyForYandexTracks() {
        assertTrue(dto("1").toTrack().supportsLikes)
        assertFalse(dto("station-7", isRadio = true).toTrack().supportsLikes)
        val jellyfin = org.tegro.yamp.domain.media.Track(
            ref = org.tegro.yamp.domain.queue.TrackRef.of("jellyfin@srv1", "j1"),
            title = "Song", artists = emptyList(), album = null, durationMs = 1000, cover = null, explicit = false
        )
        assertFalse(jellyfin.supportsLikes)
    }

    @Test
    fun theLineUnderATitleIsArtistAndAlbumWhicheverAreKnown() {
        fun track(artists: List<String>, album: String?) = org.tegro.yamp.domain.media.Track(
            ref = org.tegro.yamp.domain.queue.TrackRef.of("jellyfin@srv1", "j1"), title = "Song",
            artists = artists.map { org.tegro.yamp.domain.media.ArtistBrief(null, it) },
            album = album?.let { org.tegro.yamp.domain.media.AlbumBrief(null, it) },
            durationMs = 1000, cover = null, explicit = false
        )
        assertEquals("A, B · Album", track(listOf("A", "B"), "Album").artistAlbumLine)
        assertEquals("A", track(listOf("A"), null).artistAlbumLine)
        assertEquals("A", track(listOf("A"), "  ").artistAlbumLine)
        assertEquals("Album", track(emptyList(), "Album").artistAlbumLine)
        assertEquals("", track(emptyList(), null).artistAlbumLine)
    }

    @Test
    fun theDefaultDislikeRuleOfAScreenWithoutTheAppsProvidersIsYandexOnly() {
        // The app asks TrackReactions.dislikeOffered with the playing entry's account (Phase 11-a, D119); this is the default of a preview
        assertTrue(dto("1").toTrack().supportsDislikes)
        assertFalse(dto("station-7", isRadio = true).toTrack().supportsDislikes)
        for (provider in listOf("jellyfin@srv1", "local")) {
            val other = org.tegro.yamp.domain.media.Track(
                ref = org.tegro.yamp.domain.queue.TrackRef.of(provider, "x"),
                title = "Song", artists = emptyList(), album = null, durationMs = 1000, cover = null, explicit = false
            )
            assertFalse(provider, other.supportsDislikes)
        }
    }

    @Test
    fun startRadioAndTheWaveStayWithYandexTracksWhateverGetsADislike() {
        // Phase 11-a B-1: "Start radio" (canStartRadio) reads its own gate, not the dislike's, so widening the dislike cannot enable it (D54 / D65)
        assertTrue(dto("1").toTrack().supportsWaveControl)
        assertFalse(dto("station-7", isRadio = true).toTrack().supportsWaveControl)
        for (provider in listOf("jellyfin@srv1", "local")) {
            val other = org.tegro.yamp.domain.media.Track(
                ref = org.tegro.yamp.domain.queue.TrackRef.of(provider, "x"),
                title = "Song", artists = emptyList(), album = null, durationMs = 1000, cover = null, explicit = false
            )
            assertFalse(provider, other.supportsWaveControl)
        }
    }
}
