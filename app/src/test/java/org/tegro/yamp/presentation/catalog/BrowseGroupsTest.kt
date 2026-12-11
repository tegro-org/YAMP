package org.tegro.yamp.presentation.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.queue.MediaRef

/** The grouping of an Albums / Artists page (5b step 6a): who is a favourite, the order, the numbers the headers say. Pure. */
class BrowseGroupsTest {
    private fun item(id: String, title: String = id) = BrowseItem.OfAlbum(
        Album(MediaRef("jellyfin@srv", "album", id), title, emptyList(), cover = null, year = null, trackCount = 1)
    )

    private fun BrowseItem.id() = key.substringAfterLast(':')
    private fun GroupedItems.ids() = items.map { it.id() }
    private fun key(id: String) = item(id).key

    private val loaded = listOf(item("a", "Alpha"), item("b", "Bravo"), item("c", "Charlie"), item("d", "Delta"))

    @Test
    fun theFavouritesComeFirstAndAreSkippedInAll() {
        val g = groupBrowse(loaded, read = listOf(item("c", "Charlie")), members = setOf(key("c")), total = null, byName = true)
        assertEquals(listOf("c", "a", "b", "d"), g.ids())
        assertEquals(BrowseGroups(favourites = 1, all = 3), g.groups)
    }

    @Test
    fun noFavouritesMeansNoGroupsAndTheListAsItWas() {
        val g = groupBrowse(loaded, read = emptyList(), members = emptySet(), total = 4, byName = true)
        assertNull(g.groups)
        assertEquals(loaded, g.items)
    }

    @Test
    fun allCountsTheServersTotalMinusTheFavouritesBeforeTheLastPageIsIn() {
        // 486 albums on the server, 2 favourites, only the first page of three is loaded: «All · 484», as the board draws it
        val g = groupBrowse(loaded.take(3), read = listOf(item("a"), item("b")), members = setOf(key("a"), key("b")), total = 486, byName = true)
        assertEquals(BrowseGroups(favourites = 2, all = 484), g.groups)
        assertEquals(listOf("a", "b", "c"), g.ids())
    }

    @Test
    fun allNeverSaysFewerThanItShows() {
        val g = groupBrowse(loaded, read = listOf(item("a")), members = setOf(key("a")), total = 2, byName = true)
        assertEquals(3, g.groups!!.all)
    }

    @Test
    fun aFavouriteOnAPageNotReadYetStillShowsOnTop() {
        // The server's favourites are read whole: «Zulu» is on page 9 of the list, not loaded, and is in the group all the same
        val g = groupBrowse(loaded, read = listOf(item("z", "Zulu")), members = setOf(key("z")), total = 40, byName = true)
        assertEquals(listOf("z", "a", "b", "c", "d"), g.ids())
        assertEquals(BrowseGroups(favourites = 1, all = 39), g.groups)
    }

    @Test
    fun anItemHeartedOnThePageJoinsTheFavouritesByName() {
        val g = groupBrowse(loaded, read = listOf(item("a", "Alpha"), item("d", "Delta")), members = setOf(key("a"), key("d"), key("b")), total = null, byName = true)
        assertEquals(listOf("a", "b", "d", "c"), g.ids())
        assertEquals(BrowseGroups(favourites = 3, all = 1), g.groups)
    }

    @Test
    fun anItemNoLongerAFavouriteGoesBackToItsPlaceInAll() {
        // «b» was a favourite when the page was opened (so it was skipped nowhere: the whole loaded list is kept); now it is not
        val g = groupBrowse(loaded, read = listOf(item("a", "Alpha"), item("b", "Bravo")), members = setOf(key("a")), total = null, byName = true)
        assertEquals(listOf("a", "b", "c", "d"), g.ids())
        assertEquals(BrowseGroups(favourites = 1, all = 3), g.groups)
    }

    @Test
    fun theFavouritesAreSortedByNameWhateverOrderTheServerGave() {
        val read = listOf(item("d", "delta"), item("a", "Alpha"))
        val g = groupBrowse(emptyList(), read, members = setOf(key("d"), key("a")), total = null, byName = true)
        assertEquals(listOf("a", "d"), g.ids())
    }

    @Test
    fun thisDeviceKeepsTheOrderOfItsOwnList() {
        // One in-memory list, by name already: the favourites are a stable partition of it, not sorted again
        val local = listOf(item("1", "Ёж"), item("2", "Abba"), item("3", "Beta"), item("4", "Zeta"))
        val g = groupBrowse(local, read = emptyList(), members = setOf(key("4"), key("1")), total = null, byName = false)
        assertEquals(listOf("1", "4", "2", "3"), g.ids())
        assertEquals(BrowseGroups(favourites = 2, all = 2), g.groups)
    }

    @Test
    fun aFavouriteWithNoItemOnThePageIsNotCounted() {
        // The mirror knows an id the list does not have (a gone file): nothing to show, no header for it
        val g = groupBrowse(loaded, read = emptyList(), members = setOf(key("gone")), total = null, byName = false)
        assertNull(g.groups)
    }

    // ── FavouriteMembers: the overlay over what the page was opened with ──────────────────────────

    @Test
    fun theFirstEmissionIsOnlyTheStartingPoint() {
        val members = FavouriteMembers(setOf("a"))
        assertFalse(members.update(setOf("x", "y")))
        assertEquals(setOf("a"), members.current)
    }

    @Test
    fun whatTheLiveSetGainsOrLosesAfterwardsMovesTheItem() {
        val members = FavouriteMembers(setOf("a", "b"))
        members.update(setOf("a", "b"))
        assertTrue(members.update(setOf("a", "b", "c")))
        assertEquals(setOf("a", "b", "c"), members.current)
        assertTrue(members.update(setOf("a", "c")))
        assertEquals(setOf("a", "c"), members.current)
        assertFalse(members.update(setOf("a", "c")))
    }

    @Test
    fun aMirrorNotReadYetCannotWipeThePagesFavourites() {
        // Offline start: the live set is empty first; the page's cached favourites stay. When the mirror is read it only adds
        val members = FavouriteMembers(setOf("a", "b"))
        members.update(emptySet())
        assertEquals(setOf("a", "b"), members.current)
        members.update(setOf("a", "b", "c"))
        assertEquals(setOf("a", "b", "c"), members.current)
    }

    @Test
    fun aHeartRefusedBringsTheItemBack() {
        val members = FavouriteMembers(setOf("a"))
        members.update(setOf("a"))
        members.update(setOf("a", "b"))
        members.update(setOf("a"))
        assertEquals(setOf("a"), members.current)
    }

    // ── Playlists of Yandex (5b step 6b): the favourites are other users' playlists, apart from the account's own list ──

    private fun playlist(owner: String, kind: String, title: String) = BrowseItem.OfPlaylist(
        org.tegro.yamp.domain.media.Playlist(MediaRef("yandex", "playlist", "$owner:$kind"), title, 3, cover = null, isPublic = false)
    )

    @Test
    fun otherUsersPlaylistsAreTheFavouritesAboveTheOwnListAndKeepTheServicesOrder() {
        val own = listOf(playlist("301", "1", "Road trip"), playlist("301", "2", "Evening"))
        val liked = listOf(playlist("999", "7", "Indie mix"), playlist("888", "3", "Chill"))
        val g = groupBrowse(own, read = liked, members = liked.map { it.key }.toSet(), total = null, byName = false, separate = true)
        assertEquals(listOf("Indie mix", "Chill", "Road trip", "Evening"), g.items.map { (it as BrowseItem.OfPlaylist).playlist.title })
        assertEquals("the second group is the account's own: «My playlists»", BrowseGroups(favourites = 2, all = 2, own = true), g.groups)
    }

    @Test
    fun anOwnPlaylistWithTheSameKindIsNotTakenForTheLikedOne() {
        val own = listOf(playlist("301", "1003", "Mine"))
        val liked = listOf(playlist("999", "1003", "Theirs"))
        val g = groupBrowse(own, read = liked, members = setOf(liked.single().key), total = null, byName = false, separate = true)
        assertEquals(listOf("Theirs", "Mine"), g.items.map { (it as BrowseItem.OfPlaylist).playlist.title })
        assertEquals(BrowseGroups(1, 1, own = true), g.groups)
    }

    @Test
    fun noLikedPlaylistsMeansTheOwnListAsItWasWithNoHeaders() {
        val own = listOf(playlist("301", "1", "Road trip"))
        val g = groupBrowse(own, read = emptyList(), members = emptySet(), total = null, byName = false, separate = true)
        assertNull(g.groups)
        assertEquals(own, g.items)
    }

    @Test
    fun aLikedPlaylistUnlikedLeavesTheGroupAndComesBackWhenLikedAgain() {
        val own = listOf(playlist("301", "1", "Road trip"))
        val a = playlist("999", "7", "Indie mix")
        val b = playlist("888", "3", "Chill")
        val unliked = groupBrowse(own, read = listOf(a, b), members = setOf(b.key), total = null, byName = false, separate = true)
        assertEquals(listOf("Chill", "Road trip"), unliked.items.map { (it as BrowseItem.OfPlaylist).playlist.title })
        val again = groupBrowse(own, read = listOf(a, b), members = setOf(a.key, b.key), total = null, byName = false, separate = true)
        assertEquals(listOf("Indie mix", "Chill", "Road trip"), again.items.map { (it as BrowseItem.OfPlaylist).playlist.title })
        val none = groupBrowse(own, read = listOf(a, b), members = emptySet(), total = null, byName = false, separate = true)
        assertNull("the last favourite gone: no headers", none.groups)
    }

    @Test
    fun aSeparateSourceWantsAReadOnlyForAFavouriteItHasNotRead() {
        val a = playlist("999", "7", "Indie mix")
        val source = GroupSource(org.tegro.yamp.domain.provider.FavKind.PLAYLIST, byName = false, read = listOf(a), FavouriteMembers(setOf(a.key)), separate = true)
        source.members.update(setOf(a.key))
        assertFalse(source.needsRead())
        val c = playlist("777", "1", "New")
        source.members.update(setOf(a.key, c.key))
        assertTrue("liked from elsewhere: not among the own items nor the read ones", source.needsRead())
        source.reread(listOf(a, c))
        assertFalse(source.needsRead())
        assertEquals(setOf(a.key, c.key), source.members.current)
    }
}
