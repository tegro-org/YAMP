package org.tegro.yamp.data.provider.yandex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.tegro.yamp.data.dto.AlbumDto
import org.tegro.yamp.data.dto.ArtistAlbumsDto
import org.tegro.yamp.data.dto.ArtistBriefDto
import org.tegro.yamp.data.dto.ArtistCountsDto
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.PagerDto
import org.tegro.yamp.data.provider.yandex.repository.ARTIST_MAX_PAGES
import org.tegro.yamp.data.provider.yandex.repository.allArtistAlbums
import org.tegro.yamp.data.provider.yandex.repository.withAllReleases
import org.tegro.yamp.data.provider.yandex.repository.withAllReleasesStrict
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/** `brief-info` lists only a few releases: the whole discography is read page by page. */
class ArtistReleasesTest {
    private fun albums(vararg ids: Int) = ids.map { AlbumDto(id = JsonPrimitive(it)) }
    private fun answer(total: Int?, vararg ids: Int) = ArtistAlbumsDto(albums(*ids), total?.let { PagerDto(it) })
    private val asked = mutableListOf<String>()

    private fun pages(name: String, vararg pages: ArtistAlbumsDto): suspend (Int) -> ArtistAlbumsDto = { page ->
        asked += "$name$page"
        pages.getOrElse(page) { ArtistAlbumsDto() }
    }

    private fun ids(list: List<AlbumDto>) = list.map { it.idString!!.toInt() }

    @Test
    fun `every page is read until the total, each release once`() = runBlocking {
        val all = allArtistAlbums(pages("d", answer(5, 1, 2), answer(5, 2, 3), answer(5, 4, 5), answer(5, 6)))
        assertEquals(listOf(1, 2, 3, 4, 5), ids(all))
        assertEquals(listOf("d0", "d1", "d2"), asked)
    }

    @Test
    fun `without a total it reads until a page brings nothing new`() = runBlocking {
        assertEquals(listOf(1, 2, 3), ids(allArtistAlbums(pages("d", answer(null, 1, 2), answer(null, 3)))))
        assertEquals(listOf("d0", "d1", "d2"), asked)
    }

    @Test
    fun `a list without an end stops at the cap`() = runBlocking {
        var calls = 0
        val all = allArtistAlbums { page -> calls++; answer(100_000, page) }
        assertEquals(ARTIST_MAX_PAGES, calls)
        assertEquals(ARTIST_MAX_PAGES, all.size)
    }

    private fun brief(own: Int?, also: Int?) = ArtistBriefDto(
        artist = ArtistDto(id = JsonPrimitive(9), counts = ArtistCountsDto(own, also)),
        albums = albums(1, 2),
        alsoAlbums = albums(8)
    )

    @Test
    fun `only the lists the counts call short are read`() = runBlocking {
        val full = brief(own = 3, also = 1).withAllReleases(pages("d", answer(3, 3, 2, 1)), pages("a"))
        assertEquals(listOf(3, 2, 1), ids(full.albums))
        assertEquals(listOf(8), ids(full.alsoAlbums))
        assertEquals(listOf("d0"), asked)
    }

    @Test
    fun `without counts both are read, and an empty answer keeps what was listed`() = runBlocking {
        val full = brief(own = null, also = null).withAllReleases(pages("d"), pages("a", answer(2, 8, 7)))
        assertEquals(listOf(1, 2), ids(full.albums))
        assertEquals(listOf(8, 7), ids(full.alsoAlbums))
        assertEquals(listOf("d0", "a0"), asked)
    }

    @Test
    fun `the service's counts and pager are understood`() {
        val json = Json { ignoreUnknownKeys = true }
        val brief = json.decodeFromString<ArtistBriefDto>(
            """{"artist":{"id":9,"counts":{"tracks":347,"directAlbums":56,"alsoAlbums":9,"alsoTracks":9}},"albums":[{"id":1}]}"""
        )
        assertEquals(ArtistCountsDto(56, 9), brief.artist?.counts)
        val page = json.decodeFromString<ArtistAlbumsDto>("""{"pager":{"page":0,"perPage":56,"total":56},"albums":[{"id":2806}]}""")
        assertEquals(56, page.pager?.total)
        assertEquals(listOf(2806), ids(page.albums))
    }

    // --- a refresh must not read a cut-short list as the whole discography (docs/downloads.md, all-or-nothing) ---

    @Test
    fun `a list the counts call short and the paging cannot fill is not whole, and the listing stays`() = runBlocking {
        // The service counts 56 releases, brief-info lists 2, the pages come back empty: the old read kept the 2 as the answer
        val (full, whole) = brief(own = 56, also = 1).withAllReleasesStrict(pages("d"), pages("a"))
        assertEquals(listOf(1, 2), ids(full.albums))
        assertFalse(whole)
    }

    @Test
    fun `a list that stops short of its count is not whole even when the paging ended`() = runBlocking {
        val (full, whole) = brief(own = 5, also = 1).withAllReleasesStrict(pages("d", answer(5, 3, 2, 1)), pages("a"))
        assertEquals(listOf(3, 2, 1), ids(full.albums))
        assertFalse(whole)
    }

    @Test
    fun `a list read to its count is whole`() = runBlocking {
        val (full, whole) = brief(own = 3, also = 1).withAllReleasesStrict(pages("d", answer(3, 3, 2, 1)), pages("a"))
        assertEquals(listOf(3, 2, 1), ids(full.albums))
        assertTrue(whole)
    }

    @Test
    fun `a list that hits the page cap is not whole`() = runBlocking {
        val (_, whole) = brief(own = null, also = 1).withAllReleasesStrict({ page -> answer(100_000, page) }, pages("a"))
        assertFalse(whole)
    }

    @Test
    fun `any page that fails fails the whole read`() = runBlocking {
        try {
            brief(own = 56, also = 1).withAllReleasesStrict({ page -> if (page == 1) throw java.io.IOException("cut") else answer(56, 5 + page) }, pages("a"))
            fail("a failed page must not give a shorter list")
        } catch (e: java.io.IOException) {
            assertEquals("cut", e.message)
        }
    }
}
