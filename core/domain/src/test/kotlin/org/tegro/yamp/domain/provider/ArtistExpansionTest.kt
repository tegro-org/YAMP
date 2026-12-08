package org.tegro.yamp.domain.provider

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumKind
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/** "All of an artist": from every release only the tracks crediting them. */
class ArtistExpansionTest {
    private fun artistRef(id: String) = MediaRef(MediaRef.PROVIDER_YANDEX, "artist", id)
    private val me = artistRef("9")

    private fun release(id: String, year: Int?, kind: AlbumKind = AlbumKind.ALBUM) =
        Album(MediaRef(MediaRef.PROVIDER_YANDEX, "album", id), id, emptyList(), null, year, 3, kind = kind)

    /** [credits] are artist ids; the names are all the same, so only the id can tell them apart. */
    private fun track(id: String, vararg credits: String) =
        Track(TrackRef.yandex(id), id, credits.map { ArtistBrief(artistRef(it), "Same name") }, null, null, null, explicit = false)

    private val tracks = mapOf(
        "own" to listOf(track("o1", "9"), track("o2", "7"), track("o3", "9", "7")),
        "single" to listOf(track("s1", "9")),
        "mixed" to listOf(track("m1", "7"), track("m2", "9"), track("m3", "8"), track("m4", "7", "9")),
        "none" to listOf(track("n1", "7"), track("n2", "8"))
    )

    private val page = ArtistPage(
        artist = Artist(me, "Same name", null),
        popularTracks = emptyList(),
        albums = listOf(release("single", 2020, AlbumKind.SINGLE), release("own", 2010)),
        alsoAlbums = listOf(release("mixed", 2015), release("none", 2001, AlbumKind.COMPILATION))
    )

    private fun expand(page: ArtistPage, withExtras: Boolean, fail: String? = null) = runBlocking {
        artistTracks(page, withExtras) { ref -> if (ref.id == fail) null else tracks.getValue(ref.id) }.map { it.title }
    }

    @Test
    fun `own releases and appearances alike give the tracks of the artist's id only, in release order`() {
        // "none" (2001) gives nothing; o2 on the own album doesn't credit the artist; solos and features stay
        assertEquals(listOf("o1", "o3", "m2", "m4", "s1"), expand(page, withExtras = true))
    }

    @Test
    fun `without extras only the proper albums`() {
        assertEquals(listOf("o1", "o3"), expand(page, withExtras = false))
    }

    @Test
    fun `a release both own and listed as an appearance is own`() {
        val both = page.copy(alsoAlbums = page.alsoAlbums + release("own", 2010))
        assertEquals(listOf("mixed", "none"), artistAppearances(both).map { it.ref.id })
        assertEquals(listOf("o1", "o3", "m2", "m4", "s1"), expand(both, withExtras = true))
    }

    private fun uncredited(unknown: MediaRef?): Map<String, List<Track>> {
        val nobody = if (unknown == null) emptyList() else listOf(ArtistBrief(unknown, "Unknown artist"))
        val bare = Track(TrackRef.yandex("bare"), "bare", nobody, null, null, null, explicit = false)
        return mapOf("own" to listOf(bare), "mixed" to listOf(bare.copy(title = "bare guest")))
    }

    @Test
    fun `a track naming nobody stays on an own release only, a placeholder credit counting as nobody`() {
        for (unknown in listOf(null, artistRef("unknown"))) {
            val given = uncredited(unknown)
            val listed = ArtistPage(
                artist = page.artist,
                popularTracks = emptyList(),
                albums = listOf(release("own", 2010), release("mixed", 2015)),
                guestAlbums = setOf(release("mixed", 2015).ref),
                unknownArtist = unknown
            )
            val appearance = listed.copy(albums = listOf(release("own", 2010)), alsoAlbums = listOf(release("mixed", 2015)), guestAlbums = emptySet())
            for (one in listOf(listed, appearance)) {
                assertEquals(listOf("bare"), runBlocking { artistTracks(one, withExtras = true) { given.getValue(it.id) } }.map { it.title })
            }
        }
    }

    @Test
    fun `a credit with another id counts by name only where ids come from tags`() {
        fun named(title: String, credit: String) =
            Track(TrackRef.yandex(title), title, listOf(ArtistBrief(artistRef(title), credit)), null, null, null, explicit = false)

        val credits = listOf(
            named("same", "simon &  garfunkel"),
            named("shared", "Simon & Garfunkel, Friend"),
            named("featured", "Friend (feat. Simon & Garfunkel)"),
            named("versus", "Friend vs. Simon & Garfunkel"),
            named("part", "Simon"),
            named("inside", "Simon & Garfunkels"),
            named("other", "Friend")
        )
        val duo = ArtistPage(Artist(me, "Simon & Garfunkel", null), emptyList(), listOf(release("own", 2010)))
        fun taken(page: ArtistPage) = runBlocking { artistTracks(page, withExtras = false) { credits } }.map { it.title }
        assertEquals(emptyList<String>(), taken(duo))
        assertEquals(listOf("same", "shared", "featured", "versus"), taken(duo.copy(matchNames = true)))
    }

    @Test
    fun `a release that fails is left out, and a slow one keeps its place`() {
        assertEquals(listOf("m2", "m4", "s1"), expand(page, withExtras = true, fail = "own"))
        val slowFirst = runBlocking {
            artistTracks(page, withExtras = true) { ref ->
                if (ref.id == "own") delay(50)
                tracks.getValue(ref.id)
            }
        }
        assertEquals(listOf("o1", "o3", "m2", "m4", "s1"), slowFirst.map { it.title })
    }
}
