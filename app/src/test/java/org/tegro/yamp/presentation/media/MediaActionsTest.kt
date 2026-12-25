package org.tegro.yamp.presentation.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumKind
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.artistReleases
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest

class MediaActionsTest {
    private val yandexAlbum = MediaTarget(MediaRef(MediaRef.PROVIDER_YANDEX, "album", "1"), "Дикие травы", "Album", null, isArtist = false, account = AccountId.yandex("301"))
    private val jellyfinAlbum = MediaTarget(MediaRef("jellyfin@srv", "album", "a1"), "Test", "Album", null, isArtist = false, account = AccountId.jellyfin("srv", "u"))

    private fun album(id: String, year: Int?, tracks: Int, kind: AlbumKind = AlbumKind.ALBUM) =
        Album(MediaRef(MediaRef.PROVIDER_YANDEX, "album", id), "A$id", emptyList(), null, year, tracks, kind = kind)

    private fun track(id: String) = Track(TrackRef.yandex(id), id, emptyList(), null, null, null, explicit = false)

    private val page = ArtistPage(
        artist = Artist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9"), "Мельница", null),
        popularTracks = List(20) { track("p$it") },
        albums = listOf(
            album("3", 2012, 13),
            album("1", 2005, 12),
            album("s", 2010, 1, AlbumKind.SINGLE),
            album("x", null, 9),
            album("2", 2009, 12)
        ),
        alsoAlbums = listOf(album("c", 2014, 20, AlbumKind.COMPILATION))
    )

    @Test
    fun `the playlist picker takes only what its own request loaded`() {
        val picker = PickerTracks()
        val first = picker.request()
        first.deliver(listOf(track("popular")))
        picker.drop() // Back to the menu
        assertEquals("what was loaded is dropped", null, picker.tracks)

        val second = picker.request()
        first.deliver(listOf(track("popular"))) // the first answer arrives late
        assertEquals(null, picker.tracks)
        assertFalse("and its failure must not close the new choice", first.isCurrent())

        second.deliver(listOf(track("albums")))
        first.deliver(listOf(track("popular"))) // or after the second one
        assertEquals(listOf("albums"), picker.tracks?.map { it.ref.id })
        assertTrue(second.isCurrent())
    }

    @Test
    fun `a Yandex item gets every row, a Jellyfin one no radio`() {
        assertEquals(
            listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.START_RADIO),
            mediaMenuRows(yandexAlbum, fitsActiveQueue = true)
        )
        assertEquals(
            listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST),
            mediaMenuRows(jellyfinAlbum, fitsActiveQueue = true)
        )
    }

    @Test
    fun `when the active queue can't take the tracks only play now, add to queue and add to playlist remain (D84)`() {
        assertEquals(listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST), mediaMenuRows(jellyfinAlbum, fitsActiveQueue = false))
    }

    @Test
    fun `the album whose artist has a page lists it first, drawn as the header button`() {
        val artist = MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9")
        val target = yandexAlbum.copy(artistRef = artist, artistName = "Мельница")
        assertEquals(
            listOf(
                MediaMenuRow.OPEN_ARTIST, MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END,
                MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.START_RADIO
            ),
            mediaMenuRows(target, fitsActiveQueue = true)
        )
        // An artist page never offers "Open artist" for itself
        assertFalse(mediaMenuRows(target.copy(isArtist = true), fitsActiveQueue = true).contains(MediaMenuRow.OPEN_ARTIST))
    }

    // 5b: the favourite row, by the item's own account's capability (boards p5-album-menu-heart, p5-artist-menu-heart, p5-playlists-menu-heart)

    @Test
    fun `no favourite capability, no favourite row`() {
        assertFalse(mediaMenuRows(jellyfinAlbum, fitsActiveQueue = true, favourite = null).any { it == MediaMenuRow.FAVOURITE || it == MediaMenuRow.UNFAVOURITE })
    }

    @Test
    fun `an album that is not a favourite offers Add, one that is offers Remove, after Add to playlist and before Download`() {
        val download = ItemDownloadMenu(start = true)
        assertEquals(
            listOf(
                MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST,
                MediaMenuRow.FAVOURITE, MediaMenuRow.DOWNLOAD
            ),
            mediaMenuRows(jellyfinAlbum, fitsActiveQueue = true, download = download, favourite = false)
        )
        assertEquals(
            listOf(
                MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST,
                MediaMenuRow.UNFAVOURITE, MediaMenuRow.DOWNLOAD
            ),
            mediaMenuRows(jellyfinAlbum, fitsActiveQueue = true, download = download, favourite = true)
        )
    }

    @Test
    fun `a Yandex item with the capability has the row before Start radio, all the Add rows together`() {
        assertEquals(
            listOf(
                MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST,
                MediaMenuRow.FAVOURITE, MediaMenuRow.START_RADIO
            ),
            mediaMenuRows(yandexAlbum, fitsActiveQueue = true, favourite = false)
        )
        // The whole order of an album, the artist button first (it is not a row), Download after Start radio
        val artist = MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9")
        assertEquals(
            listOf(
                MediaMenuRow.OPEN_ARTIST, MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE,
                MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.UNFAVOURITE, MediaMenuRow.START_RADIO, MediaMenuRow.DOWNLOAD
            ),
            mediaMenuRows(yandexAlbum.copy(artistRef = artist, artistName = "A"), fitsActiveQueue = true, download = ItemDownloadMenu(start = true), favourite = true)
        )
    }

    @Test
    fun `Pin is the last row of a folder, after Download`() {
        val folder = jellyfinAlbum.copy(ref = MediaRef("jellyfin@srv", MediaTarget.KIND_FOLDER, "f1"))
        assertEquals(
            listOf(
                MediaMenuRow.PLAY_NOW, MediaMenuRow.SHUFFLE, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE,
                MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.DOWNLOAD, MediaMenuRow.PIN
            ),
            mediaMenuRows(folder, fitsActiveQueue = true, download = ItemDownloadMenu(start = true))
        )
    }

    @Test
    fun `an artist and a playlist carry the row too, a playlist after the queue rows and before Rename`() {
        val artist = jellyfinAlbum.copy(isArtist = true)
        assertTrue(MediaMenuRow.FAVOURITE in mediaMenuRows(artist, fitsActiveQueue = true, favourite = false))
        val playlist = MediaTarget.of(
            org.tegro.yamp.domain.media.Playlist(MediaRef("jellyfin@srv", "playlist", "p1"), "Road trip", 3, null, false),
            "Playlist", AccountId.jellyfin("srv", "alex"), setOf(org.tegro.yamp.domain.provider.PlaylistOp.RENAME, org.tegro.yamp.domain.provider.PlaylistOp.DELETE)
        )
        assertEquals(
            listOf(
                MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE,
                MediaMenuRow.UNFAVOURITE, MediaMenuRow.DOWNLOAD, MediaMenuRow.RENAME, MediaMenuRow.DELETE
            ),
            mediaMenuRows(playlist, fitsActiveQueue = true, download = ItemDownloadMenu(start = true), favourite = true)
        )
    }

    @Test
    fun `a folder never has a favourite row`() {
        val folder = jellyfinAlbum.copy(ref = MediaRef("jellyfin@srv", MediaTarget.KIND_FOLDER, "f1"))
        assertFalse(mediaMenuRows(folder, fitsActiveQueue = true, favourite = false).any { it == MediaMenuRow.FAVOURITE })
    }

    @Test
    fun `the row's kind is the target's`() {
        assertEquals(org.tegro.yamp.domain.provider.FavKind.ALBUM, jellyfinAlbum.favKind())
        assertEquals(org.tegro.yamp.domain.provider.FavKind.ARTIST, jellyfinAlbum.copy(isArtist = true).favKind())
        assertEquals(null, jellyfinAlbum.copy(ref = MediaRef("jellyfin@srv", MediaTarget.KIND_FOLDER, "f1")).favKind())
    }

    @Test
    fun `all albums are proper albums oldest first, a release without a year last`() {
        assertEquals(listOf("1", "2", "3", "x"), artistReleases(page, withExtras = false).map { it.ref.id })
    }

    @Test
    fun `singles, compilations and appearances join in release order when asked`() {
        assertEquals(listOf("1", "2", "s", "3", "c", "x"), artistReleases(page, withExtras = true).map { it.ref.id })
    }

    @Test
    fun `the dialog counts albums, own releases and popular tracks, appearances apart`() {
        val counts = artistCounts(page)
        assertEquals(4, counts.albums)
        assertEquals(12 + 12 + 13 + 9, counts.albumTracks)
        assertEquals(5, counts.releases)
        // Upper bounds: only the tracks crediting the artist are taken; the appearance's 20 are not in them
        assertEquals(12 + 12 + 13 + 9 + 1, counts.releaseTracks)
        assertEquals(1, counts.appearances)
        assertEquals(20, counts.popular)
        assertTrue(counts.hasExtras)
        assertFalse(artistCounts(page.copy(alsoAlbums = emptyList(), albums = page.albums.filter { it.kind == AlbumKind.ALBUM })).hasExtras)
    }

    @Test
    fun `the queue picker offers only queues of the album's account (D84)`() {
        val jellyfinTracks = listOf(Track(TrackRef.of("jellyfin@srv", "t1"), "t1", emptyList(), null, null, null, explicit = false))
        val request = QueueSwitcherRequest.AddTo(jellyfinTracks, "Test", AccountId.jellyfin("srv", "u1"))
        assertTrue(request.fits(AccountId.jellyfin("srv", "u1").value))
        assertFalse(request.fits(AccountId.yandex("1").value))
        assertFalse(request.fits(AccountId.jellyfin("other", "u1").value))
        assertFalse("another user of the same server (D124)", request.fits(AccountId.jellyfin("srv", "u2").value))
    }

    private val folder = MediaTarget(MediaRef("jellyfin@srv", "folder", "f1"), "Мельница", "Folder", null, isArtist = false, account = AccountId.jellyfin("srv", "u"))

    @Test
    fun `a folder adds Shuffle after Play now and Pin or Unpin last`() {
        assertEquals(
            listOf(
                MediaMenuRow.PLAY_NOW, MediaMenuRow.SHUFFLE, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE,
                MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.PIN
            ),
            mediaMenuRows(folder, fitsActiveQueue = true)
        )
        assertEquals(
            listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.SHUFFLE, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.UNPIN),
            mediaMenuRows(folder.copy(pinned = true), fitsActiveQueue = false)
        )
        assertTrue(folder.isFolder)
        assertFalse(jellyfinAlbum.isFolder)
    }


    private val playlist = org.tegro.yamp.domain.media.Playlist(MediaRef("jellyfin@srv", "playlist", "p1"), "Road trip", 42, null, false)
    private val account = AccountId.jellyfin("srv", "u")

    private fun playlistTarget(ops: Set<org.tegro.yamp.domain.provider.PlaylistOp>) = MediaTarget.of(playlist, "Playlist · 42 tracks", account, ops)

    @Test
    fun `a playlist's menu is the queue actions, then Rename and Delete by what its account supports, never Download or radio`() {
        val all = org.tegro.yamp.domain.provider.PlaylistOp.entries.toSet()
        assertEquals(
            listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.RENAME, MediaMenuRow.DELETE),
            mediaMenuRows(playlistTarget(all), fitsActiveQueue = true)
        )
        // Jellyfin 10.8: delete but no rename; a read-only server: the queue actions only
        assertEquals(
            listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.DELETE),
            mediaMenuRows(playlistTarget(all - org.tegro.yamp.domain.provider.PlaylistOp.RENAME), fitsActiveQueue = false)
        )
        assertEquals(
            listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE),
            mediaMenuRows(playlistTarget(emptySet()), fitsActiveQueue = true)
        )
    }

    @Test
    fun `Add to playlist follows the capability, not the provider`() {
        val local = MediaTarget(MediaRef("local", "album", "a"), "Album", "Album", null, isArtist = false, account = AccountId.local())
        assertFalse(MediaMenuRow.ADD_TO_PLAYLIST in mediaMenuRows(local, fitsActiveQueue = true, canAddToPlaylist = false))
        assertTrue(MediaMenuRow.ADD_TO_PLAYLIST in mediaMenuRows(local, fitsActiveQueue = true, canAddToPlaylist = true))
        assertFalse(MediaMenuRow.ADD_TO_PLAYLIST in mediaMenuRows(yandexAlbum, fitsActiveQueue = true, canAddToPlaylist = false))
    }

    // --- downloads (5a-6, docs/downloads.md, the Cancel table) ---

    private val anna = AccountId.yandex("301")

    private fun state(type: String, ref: String, pending: Int, ended: Boolean, phase: org.tegro.yamp.data.download.ItemPhase = org.tegro.yamp.data.download.ItemPhase.RUNNING, account: AccountId = anna) =
        org.tegro.yamp.data.download.ItemState(
            origin = org.tegro.yamp.data.cache.DownloadOriginEntity(id = 1, account = account.value, type = type, itemRef = ref, title = "T", createdAt = 0),
            total = 42, done = 12, pending = pending, failed = 0, bytes = 0, phase = phase, firstRunEnded = ended
        )

    @Test
    fun `the item's download rows follow its state per account`() {
        val ref = yandexAlbum.ref.value
        val none = itemDownloadMenu(yandexAlbum, anna, emptyList())
        assertEquals(listOf(MediaMenuRow.PLAY_NOW, MediaMenuRow.PLAY_NEXT, MediaMenuRow.ADD_TO_END, MediaMenuRow.ADD_TO_QUEUE, MediaMenuRow.ADD_TO_PLAYLIST, MediaMenuRow.START_RADIO, MediaMenuRow.DOWNLOAD),
            mediaMenuRows(yandexAlbum, true, download = none))

        // First run: progress and Cancel only (Cancel asks); after it: progress and «Remove download»; nothing pending: Remove only
        val first = itemDownloadMenu(yandexAlbum, anna, listOf(state("ALBUM", ref, pending = 30, ended = false)))
        assertEquals(listOf(MediaMenuRow.DOWNLOAD_ACTIVE), mediaMenuRows(yandexAlbum, true, download = first).takeLast(1))
        assertFalse(MediaMenuRow.REMOVE_DOWNLOAD in mediaMenuRows(yandexAlbum, true, download = first))
        val later = itemDownloadMenu(yandexAlbum, anna, listOf(state("ALBUM", ref, pending = 2, ended = true)))
        assertEquals(listOf(MediaMenuRow.DOWNLOAD_ACTIVE, MediaMenuRow.REMOVE_DOWNLOAD), mediaMenuRows(yandexAlbum, true, download = later).takeLast(2))
        val idle = itemDownloadMenu(yandexAlbum, anna, listOf(state("ALBUM", ref, pending = 0, ended = true)))
        assertEquals(listOf(MediaMenuRow.REMOVE_DOWNLOAD), mediaMenuRows(yandexAlbum, true, download = idle).takeLast(1))

        // Another account's download of the same album is not this account's
        val other = itemDownloadMenu(yandexAlbum, anna, listOf(state("ALBUM", ref, 0, true, account = AccountId.yandex("302"))))
        assertTrue(other.start)
    }

    @Test
    fun `This device has no download row, and a playlist has its rows before Rename and Delete`() {
        val local = MediaTarget(MediaRef("local", "album", "1"), "Local", "Album", null, isArtist = false, account = AccountId.local())
        assertEquals(ItemDownloadMenu.Hidden, itemDownloadMenu(local, AccountId.local(), emptyList()))
        assertEquals(ItemDownloadMenu.Hidden, itemDownloadMenu(yandexAlbum, AccountId.local(), emptyList()))

        val playlist = MediaTarget.of(
            org.tegro.yamp.domain.media.Playlist(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "k"), "Road", 3, null, false), "Playlist", anna,
            setOf(org.tegro.yamp.domain.provider.PlaylistOp.RENAME, org.tegro.yamp.domain.provider.PlaylistOp.DELETE)
        )
        val rows = mediaMenuRows(playlist, true, download = itemDownloadMenu(playlist, anna, emptyList()))
        assertEquals(listOf(MediaMenuRow.DOWNLOAD, MediaMenuRow.RENAME, MediaMenuRow.DELETE), rows.takeLast(3))
    }
}
