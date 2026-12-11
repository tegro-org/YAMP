package org.tegro.yamp.presentation.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.AccountDownloads
import org.tegro.yamp.data.download.DownloadedGroup
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef

/** The Downloaded page's sections (docs/downloads.md, "Downloaded page"): order, what is listed once, the preview size, the row's tap. */
class DownloadedSectionsTest {
    private val anna = AccountId.yandex("301")

    private fun track(id: String) = Track(TrackRef.of("yandex", id), "T$id", emptyList(), null, 1000L, null, explicit = false)

    private fun group(id: Long, type: String, title: String, vararg tracks: String) = DownloadedGroup(
        DownloadOriginEntity(id, anna.value, type, "yandex:$type:$id", null, title, null, null, 0L), null, tracks.map(::track)
    )

    @Test
    fun theSectionsStandInTheBoardsOrderAndAnEmptyOneIsLeftOut() {
        val all = AccountDownloads(
            songs = listOf(track("s1")),
            groups = listOf(
                group(1, Downloads.PLAYLIST, "Road trip", "p1"),
                group(2, Downloads.ALBUM, "Zeta", "a1"),
                group(3, Downloads.ALBUM, "Alpha", "a2"),
                group(4, Downloads.FOLDER, "Pink Floyd", "f1")
            )
        )

        val sections = downloadedSections(listOf(track("l1")), all)

        assertEquals(listOf(Downloads.FOLDER, Downloads.ALBUM, Downloads.PLAYLIST), sections.groups.map { it.first })
        assertEquals("by name inside a type", listOf("Alpha", "Zeta"), sections.groups[1].second.map { it.origin.title })
        assertEquals(listOf("l1"), sections.likes.map { it.ref.id })
    }

    @Test
    fun aSongAlreadyUnderLikesIsNotListedTwiceAndPlayAllHasEveryTrackOnceInThePagesOrder() {
        val all = AccountDownloads(
            songs = listOf(track("1"), track("2")),
            groups = listOf(group(1, Downloads.ALBUM, "A", "2", "3"), group(2, Downloads.PLAYLIST, "P", "3", "4"))
        )

        val sections = downloadedSections(listOf(track("1")), all)

        assertEquals(listOf("2"), sections.songs.map { it.ref.id })
        assertEquals(listOf("1", "2", "3", "4"), sections.everything().map { it.ref.id })
    }

    @Test
    fun nothingDownloadedIsEmptyAndANullIndexAnswerIsToo() {
        assertEquals(true, downloadedSections(emptyList(), null).isEmpty)
        assertEquals(false, downloadedSections(listOf(track("1")), null).isEmpty)
    }

    @Test
    fun thePreviewIsFourInOneColumnAndTwoRowsOfTheGridBeyond() {
        assertEquals(4, likesPreviewCount(1))
        assertEquals(4, likesPreviewCount(2))
        assertEquals(6, likesPreviewCount(3))
    }

    @Test
    fun aRowOpensTheNormalPageOfItsItem() {
        fun origin(type: String, ref: String) = DownloadOriginEntity(1, anna.value, type, ref, null, "X", null, null, 0L)

        assertEquals(CatalogPage.Album("77", "X", anna), pageOfItem(origin(Downloads.ALBUM, "yandex:album:77"), anna))
        assertEquals(CatalogPage.Artist("5", "X", anna), pageOfItem(origin(Downloads.ARTIST, "yandex:artist:5"), anna))
        assertEquals(CatalogPage.Playlist("9", "X", anna), pageOfItem(origin(Downloads.PLAYLIST, "yandex:playlist:9"), anna))
        assertEquals(FolderPage("f1", "X", anna), pageOfItem(origin(Downloads.FOLDER, "yandex:folder:f1"), anna))
        assertNull(pageOfItem(origin(Downloads.SONG, "yandex:track:1"), anna))
    }
}
