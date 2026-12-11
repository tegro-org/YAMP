package org.tegro.yamp.data.provider.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.data.provider.local.db.FavouriteAlbumEntity
import org.tegro.yamp.data.provider.local.db.FavouriteArtistEntity
import org.tegro.yamp.data.provider.local.db.FavouriteEntity
import org.tegro.yamp.data.provider.local.db.LibraryTrackRow
import org.tegro.yamp.provider.local.AlbumGrouping
import org.tegro.yamp.provider.local.LocalPath
import org.tegro.yamp.provider.local.LocalRefs
import org.tegro.yamp.provider.local.TrackTags

/**
 * What a stored favourite names in an [IndexSnapshot] (docs/favourites.md §6): `tag|…` album keys are stable, a `dir|…` key goes with
 * its folder and is found again by title and album artist on the same volume when exactly one album matches; an artist is its
 * normalised name; a track is its ref after the move aliases. Pure: rows are built here, no database.
 */
class IndexSnapshotFavouritesTest {
    private var fileId = 0L

    /** A scanned track: the key is the scanner's own ([AlbumGrouping.albumKey]) for [relPath] and the tags. */
    private fun row(volume: String, relPath: String, album: String?, albumArtist: String? = null, artist: String? = "Hollow Pines"): LibraryTrackRow {
        val tags = TrackTags(title = relPath.substringAfterLast('/'), artist = artist, albumArtist = albumArtist, album = album)
        return LibraryTrackRow(
            ref = LocalRefs.track(volume, relPath).value, title = tags.title.orEmpty(), artists = artist, albumArtist = albumArtist, album = album,
            albumKey = AlbumGrouping.albumKey(LocalPath(volume, relPath), tags), disc = null, trackNo = null, year = null, genre = null,
            durationMs = 1000, art = "none", firstSeenAt = 0, fileId = ++fileId, dirId = 1, volumeId = volume, relPath = relPath, mtime = 1,
            format = "mp3", searchText = ""
        )
    }

    private fun snapshot(vararg tracks: LibraryTrackRow, moves: Map<String, String> = emptyMap()) =
        IndexSnapshot(tracks.toList(), emptyList(), emptyList(), emptyMap(), moves)

    private fun stored(s: IndexSnapshot, track: LibraryTrackRow) = s.albumsByKey.getValue(track.albumKey).let {
        FavouriteAlbumEntity(it.key, it.title, IndexSnapshot.artistsText(it), 5)
    }

    @Test
    fun aTagKeyStaysTheAlbumWhereverItsFolderIs() {
        val before = row("sd", "Music/Old/01.mp3", "Copper Sky", "Hollow Pines")
        val favourite = stored(snapshot(before), before)
        assertEquals("tag key", "tag", favourite.albumKey.substringBefore('\u0000'))
        val moved = row("sd", "Music/Elsewhere/Deeper/01.mp3", "Copper Sky", "Hollow Pines")
        assertEquals(favourite.albumKey, moved.albumKey)
        assertEquals(favourite.albumKey, snapshot(moved).followAlbum(favourite))
    }

    @Test
    fun aTagAlbumThatIsGoneOrRetaggedIsHiddenNotRematched() {
        val before = row("sd", "Music/a/01.mp3", "Copper Sky", "Hollow Pines")
        val favourite = stored(snapshot(before), before)
        // The same title and artist, but another album key (another volume): not the same album
        val elsewhere = row("usb", "Music/a/01.mp3", "Copper Sky", "Hollow Pines")
        assertNull(snapshot(elsewhere).followAlbum(favourite))
        assertNull("deleted", snapshot().followAlbum(favourite))
        assertEquals(emptyList<Any>(), snapshot(elsewhere).likedAlbums(listOf(favourite)))
    }

    @Test
    fun aMovedFolderKeyIsFoundAgainByTitleAndAlbumArtistOnTheSameVolume() {
        // No album artist: the key is the folder and the title
        val before = row("sd", "Music/Mix/01.mp3", "Mix", artist = "Third Band")
        val favourite = stored(snapshot(before), before)
        assertEquals("dir", favourite.albumKey.substringBefore('\u0000'))
        val moved = row("sd", "Music/Moved/Mix/01.mp3", "Mix", artist = "Third Band")
        val s = snapshot(moved)
        assertEquals(moved.albumKey, s.followAlbum(favourite))
        assertEquals(listOf(moved.albumKey), s.likedAlbums(listOf(favourite)).map { it.key })
    }

    @Test
    fun theRematchFoldsCaseSpacesAndYoLikeTheKeysDo() {
        val before = row("sd", "Music/Ёлка/01.mp3", "Ёлка  Новая", artist = "Северный Ветер")
        val favourite = stored(snapshot(before), before)
        val moved = row("sd", "Music/Новое/01.mp3", "елка новая", artist = "северный ветер")
        assertEquals(moved.albumKey, snapshot(moved).followAlbum(favourite))
    }

    @Test
    fun aMatchOnAnotherVolumeOrWithAnotherAlbumArtistDoesNotCount() {
        val before = row("sd", "Music/Mix/01.mp3", "Mix", artist = "Third Band")
        val favourite = stored(snapshot(before), before)
        assertNull("the album is per volume", snapshot(row("usb", "Music/Mix/01.mp3", "Mix", artist = "Third Band")).followAlbum(favourite))
        assertNull("another artist", snapshot(row("sd", "Music/Other/01.mp3", "Mix", artist = "Somebody")).followAlbum(favourite))
        assertNull("another title", snapshot(row("sd", "Music/Other/01.mp3", "Remix", artist = "Third Band")).followAlbum(favourite))
    }

    @Test
    fun anAmbiguousMatchHidesTheRowAndAnExistingKeyWinsOverAnyMatch() {
        val before = row("sd", "Music/Live/01.mp3", "Live", artist = "X")
        val favourite = stored(snapshot(before), before)
        val a = row("sd", "Music/A/Live/01.mp3", "Live", artist = "X")
        val b = row("sd", "Music/B/Live/01.mp3", "Live", artist = "X")
        assertNull("two albums fit: never a guess", snapshot(a, b).followAlbum(favourite))
        assertEquals("the album is itself found by its own key, however many look like it", before.albumKey, snapshot(before, a, b).followAlbum(favourite))
        assertEquals("one of the two is gone: it shows again", a.albumKey, snapshot(a).followAlbum(favourite))
    }

    @Test
    fun anArtistIsItsNormalisedNameAndTheSameArtistWhateverTheSpelling() {
        val track = row("sd", "Music/a/01.mp3", "Album", artist = "Северный Ветер")
        val s = snapshot(track)
        val favourites = listOf(FavouriteArtistEntity(AlbumGrouping.normalize("СЕВЕРНЫЙ  ВЕТЕР"), "СЕВЕРНЫЙ ВЕТЕР", 1), FavouriteArtistEntity("nobody", "Nobody", 2))
        assertEquals(listOf("Северный Ветер"), s.likedArtists(favourites).map { it.name })
        assertEquals(LocalRefs.artist("северный ветер"), s.likedArtists(favourites).single().ref)
    }

    @Test
    fun aFavouriteTrackIsFoundAfterItsSameVolumeMoveAndAGoneFileIsHidden() {
        val now = row("sd", "Music/new.mp3", "Album", "Hollow Pines")
        val old = LocalRefs.track("sd", "Music/old.mp3").value
        val s = snapshot(now, moves = mapOf(old to now.ref))
        val rows = listOf(FavouriteEntity(old, 3), FavouriteEntity(now.ref, 2), FavouriteEntity(LocalRefs.track("sd", "Music/gone.mp3").value, 1))
        assertEquals("the alias and the file itself are one track, the gone one is not shown", listOf(now.ref), s.likedTracks(rows).map { it.ref })
    }
}
