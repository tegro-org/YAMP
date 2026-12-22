package org.tegro.yamp.data.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/** A search result keeps only the rows of accounts that are still signed in, and its badges follow (Phase 11 B6). */
class OnlySignedInTest {
    private val yandex = AccountId.yandex("301")
    private val jellyfin = AccountId.jellyfin("srv", "u1")
    private val removed = AccountId.jellyfin("srv", "u2")
    private val local = AccountId.local()

    private fun track(id: String) = Track(TrackRef.of("test", id), "Track $id", emptyList(), null, null, null, false)
    private fun artist(id: String) = Artist(MediaRef("test", "artist", id), "Artist $id", null)
    private fun album(id: String) = Album(MediaRef("test", "album", id), "Album $id", emptyList(), null, null, 0)

    private val everyone = ComposedSearch(
        tracks = listOf(Sourced(track("y"), yandex), Sourced(track("j"), jellyfin), Sourced(track("r"), removed), Sourced(track("l"), local)),
        artists = listOf(Sourced(artist("y"), yandex), Sourced(artist("r"), removed)),
        albums = listOf(Sourced(album("r"), removed), Sourced(album("j"), jellyfin)),
        showBadges = true
    )

    @Test
    fun theRowsOfARemovedAccountDisappearInEveryList() {
        val kept = everyone.onlySignedIn(setOf(yandex, jellyfin, local))

        assertEquals(listOf("y", "j", "l"), kept.tracks.map { it.item.ref.id })
        assertEquals(listOf("y"), kept.artists.map { it.item.ref.id })
        assertEquals(listOf("j"), kept.albums.map { it.item.ref.id })
        assertTrue(kept.tracks.none { it.account == removed } && kept.artists.none { it.account == removed } && kept.albums.none { it.account == removed })
    }

    @Test
    fun theRowsOfTheOtherAccountsStayInTheirOrderIncludingThisDeviceAndJellyfin() {
        val kept = everyone.onlySignedIn(setOf(local, jellyfin))

        assertEquals(listOf(jellyfin, local), kept.tracks.map { it.account })
        assertEquals(emptyList<Sourced<Artist>>(), kept.artists)
        assertEquals(listOf(jellyfin), kept.albums.map { it.account })
    }

    @Test
    fun theBadgesAreRecomputedFromWhatStays() {
        assertTrue("two accounts left: still mixed", everyone.onlySignedIn(setOf(yandex, jellyfin)).showBadges)
        assertFalse("one account left: the list looks as with one provider", everyone.onlySignedIn(setOf(yandex)).showBadges)
        assertFalse("every row dropped", everyone.onlySignedIn(emptySet()).showBadges)
    }

    @Test
    fun aResultWithNothingToDropIsReturnedAsItIs() {
        assertSame(everyone, everyone.onlySignedIn(setOf(yandex, jellyfin, removed, local)))
        val empty = ComposedSearch()
        assertSame(empty, empty.onlySignedIn(emptySet()))
    }
}
