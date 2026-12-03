package org.tegro.yamp.data.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef

/** The offline mix's tracks from the Playback cache (5a-1, step 3): the order, one entry per track, and the snapshot both ways. */
class OfflineMixTest {
    private fun snapshot(id: String) = TrackSnapshot("yandex:track:$id", "Song $id", "Artist $id")

    private fun entry(account: String, id: String, added: Long = 0, played: Long? = null, named: Boolean = true) = CachedTrack(
        account = account, trackId = id, key = "$account|$id|mp3-192", bytes = 5, added = added, played = played,
        snapshot = snapshot(id).takeIf { named }
    )

    @Test
    fun whatHasNotBeenHeardGoesFirstThenWhatWasHeardLongestAgo() {
        val entries = listOf(
            entry("a", "late", played = 30), entry("a", "early", played = 10), entry("a", "new", added = 5),
            entry("a", "older", added = 1), entry("a", "recent", added = 0)
        )

        val order = OfflineMix.playOrder(entries) { it == "recent" }.map { it.trackId }

        assertEquals(listOf("older", "new", "recent", "early", "late"), order)
    }

    @Test
    fun aTrackCachedUnderTwoAccountsIsListedOnceAndOneNoSnapshotNamesIsLeftOut() {
        val entries = listOf(entry("a", "1", added = 1), entry("b", "1", added = 2), entry("b", "2", added = 3, named = false))

        val order = OfflineMix.playOrder(entries) { false }

        assertEquals(listOf("1"), order.map { it.trackId })
    }

    @Test
    fun aSnapshotMakesTheTrackBackAndTheTrackMakesTheSnapshot() {
        val track = Track(
            ref = TrackRef("jellyfin@srv:track:j1"), title = "Song", artists = listOf(ArtistBrief(null, "A"), ArtistBrief(null, "B")),
            album = AlbumBrief(null, "Album"), durationMs = 180_000L,
            cover = OfflineMix.trackOf(TrackSnapshot("r", "t", "a", coverUrl = "https://srv.example/Items/j1/Images/Primary?fillWidth={px}")).cover,
            explicit = false
        )

        val snapshot = OfflineMix.snapshotOf(track)
        val back = OfflineMix.trackOf(snapshot)

        assertEquals("jellyfin@srv:track:j1", snapshot.ref)
        assertEquals("A, B", snapshot.artist)
        assertEquals(track.ref, back.ref)
        assertEquals("Song", back.title)
        assertEquals("A, B", back.artists.single().name)
        assertEquals("Album", back.album?.title)
        assertEquals(180_000L, back.durationMs)
        assertEquals("https://srv.example/Items/j1/Images/Primary?fillWidth=300", back.cover?.url(300))
    }

    @Test
    fun aYandexCoverTemplateGetsItsSizeAndATrackWithNoCoverOrArtistStaysBare() {
        val track = OfflineMix.trackOf(TrackSnapshot("yandex:track:1", "Song", "", coverUrl = "avatars.example/get/%%"))
        assertEquals("https://avatars.example/get/200x200", track.cover?.url(200))
        assertTrue(track.artists.isEmpty())
        assertNull(OfflineMix.trackOf(TrackSnapshot("yandex:track:1", "Song", "A")).cover)
    }
}
