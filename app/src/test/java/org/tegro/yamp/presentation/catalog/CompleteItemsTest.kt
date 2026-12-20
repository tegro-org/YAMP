package org.tegro.yamp.presentation.catalog

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.ItemPhase
import org.tegro.yamp.data.download.ItemState
import org.tegro.yamp.presentation.likes.FakeCatalogDownloads

/** The item badge's mapping (5c-1, docs/phase-5c-download-covers-and-badges.md "Item badge"): complete items only, by account / type / ref. */
class CompleteItemsTest {
    private val jf = "jellyfin:srv1:u1"
    private val jf2 = "jellyfin:srv1:u2"

    private fun item(
        type: String, ref: String, total: Int, done: Int, pending: Int = 0, failed: Int = 0, account: String = jf,
        phase: ItemPhase = if (pending > 0) ItemPhase.WAITING else ItemPhase.IDLE
    ) = ItemState(
        DownloadOriginEntity(1, account, type, ref, null, "title", null, null, 0L), total, done, pending, failed, 0, phase, firstRunEnded = true
    )

    @Test
    fun aWholeItemIsComplete() {
        val keys = completeItemKeys(
            listOf(
                item(Downloads.FOLDER, "jellyfin@srv1:folder:f1", 10, 10),
                item(Downloads.ALBUM, "jellyfin@srv1:album:a1", 12, 12),
                item(Downloads.ARTIST, "jellyfin@srv1:artist:r1", 30, 30),
                item(Downloads.PLAYLIST, "jellyfin@srv1:playlist:p1", 5, 5)
            )
        )
        assertEquals(
            setOf(
                "$jf|FOLDER|jellyfin@srv1:folder:f1", "$jf|ALBUM|jellyfin@srv1:album:a1",
                "$jf|ARTIST|jellyfin@srv1:artist:r1", "$jf|PLAYLIST|jellyfin@srv1:playlist:p1"
            ),
            keys
        )
    }

    @Test
    fun aPartialWaitingOrFailedItemHasNoBadge() {
        val keys = completeItemKeys(
            listOf(
                item(Downloads.ALBUM, "a:partial", total = 12, done = 7),
                item(Downloads.ALBUM, "a:waiting", total = 12, done = 7, pending = 5),
                item(Downloads.ALBUM, "a:running", total = 12, done = 11, pending = 1, phase = ItemPhase.RUNNING),
                item(Downloads.ALBUM, "a:failed", total = 12, done = 11, failed = 1),
                item(Downloads.ALBUM, "a:empty", total = 0, done = 0)
            )
        )
        assertTrue(keys.toString(), keys.isEmpty())
    }

    @Test
    fun theLikesAndASongAreNotListItems() {
        val keys = completeItemKeys(
            listOf(
                item(Downloads.LIKES, "", 40, 40, account = "yandex:301"),
                item(Downloads.FAVOURITES, "", 40, 40),
                item(Downloads.SONG, "jellyfin@srv1:track:t1", 1, 1)
            )
        )
        assertTrue(keys.toString(), keys.isEmpty())
    }

    @Test
    fun theKeyIsTheAccountTheTypeAndTheRef() {
        val keys = completeItemKeys(
            listOf(
                item(Downloads.ALBUM, "jellyfin@srv1:album:a1", 3, 3, account = jf),
                item(Downloads.PLAYLIST, "jellyfin@srv1:album:a1", 3, 3, account = jf)
            )
        )
        // The same ref downloaded by another account, or as another type, is another item
        assertEquals(setOf("$jf|ALBUM|jellyfin@srv1:album:a1", "$jf|PLAYLIST|jellyfin@srv1:album:a1"), keys)
        assertTrue(completeItemKey(jf2, Downloads.ALBUM, "jellyfin@srv1:album:a1") !in keys)
        assertTrue(completeItemKey(jf, Downloads.ALBUM, "jellyfin@srv1:album:a2") !in keys)
    }

    @Test
    fun thisDeviceHasNoOriginsSoNoBadges() {
        assertTrue(completeItemKeys(emptyList()).isEmpty())
    }

    @Test
    fun aFakeThatDoesNotKnowTheBadgesStillCompilesAndHasNone() = runBlocking {
        assertTrue(FakeCatalogDownloads().completeItems.first().isEmpty())
    }
}
