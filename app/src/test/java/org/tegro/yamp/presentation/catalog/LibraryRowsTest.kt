package org.tegro.yamp.presentation.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.Provider

/** The Playlists row of an account's library (docs/playlist-editing.md): it stays at 0 where the account can create. */
class LibraryRowsTest {
    private fun playlists(provider: Provider, counts: Map<LibraryRow, Int>, canCreate: Boolean) =
        LibraryRow.PLAYLISTS in libraryRows(provider, counts, canCreate)

    @Test
    fun `an account that can create keeps its Playlists row at zero`() {
        val zero = mapOf(LibraryRow.PLAYLISTS to 0)
        assertTrue(playlists(Provider.LOCAL, zero, canCreate = true))
        assertTrue(playlists(Provider.JELLYFIN, zero, canCreate = true))
        assertTrue(playlists(Provider.YANDEX, zero, canCreate = true))
    }

    @Test
    fun `an account that cannot create hides the row only while it has no playlists`() {
        val zero = mapOf(LibraryRow.PLAYLISTS to 0)
        assertFalse(playlists(Provider.LOCAL, zero, canCreate = false))
        assertFalse("a read-only Jellyfin server with none", playlists(Provider.JELLYFIN, zero, canCreate = false))
        assertTrue(playlists(Provider.LOCAL, mapOf(LibraryRow.PLAYLISTS to 2), canCreate = false))
        assertTrue(playlists(Provider.JELLYFIN, mapOf(LibraryRow.PLAYLISTS to 2), canCreate = false))
    }

    @Test
    fun `a count not known yet shows the Jellyfin row as before, and This device waits for its capability`() {
        assertTrue(playlists(Provider.JELLYFIN, emptyMap(), canCreate = false))
        assertFalse(playlists(Provider.LOCAL, emptyMap(), canCreate = false))
    }

    @Test
    fun `Liked and Genres keep their rules`() {
        val local = libraryRows(Provider.LOCAL, mapOf(LibraryRow.PLAYLISTS to 0), canCreatePlaylist = true)
        assertEquals(listOf(LibraryRow.PLAYLISTS, LibraryRow.ALBUMS, LibraryRow.ARTISTS, LibraryRow.FOLDERS), local)
        val jellyfin = libraryRows(Provider.JELLYFIN, mapOf(LibraryRow.PLAYLISTS to 0), canCreatePlaylist = true)
        assertFalse(LibraryRow.GENRES in jellyfin)
        assertTrue(LibraryRow.LIKED in jellyfin)
    }
}
