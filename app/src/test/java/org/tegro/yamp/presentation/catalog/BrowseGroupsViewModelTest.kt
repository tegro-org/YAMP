package org.tegro.yamp.presentation.catalog

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.folders.FolderPins
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Browse
import org.tegro.yamp.domain.provider.BrowseCounts
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.Page
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.likes.FakeCatalogDownloads
import org.tegro.yamp.presentation.likes.RecordingCatalogPlayer

/**
 * The Albums page of Jellyfin with «Favourites» above «All» (5b step 6a) over fake providers (This device: [LocalBrowseGroupsTest], a real index): the favourites skipped
 * in «All», paging that reaches the end even when a whole page is skipped, a favourites list that cannot be read, the count rule,
 * the live move between the groups, and Yandex left alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BrowseGroupsViewModelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("groups")
    private val jf = f.alex.id

    @Before
    fun setUp() {
        runBlocking {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            f.clean()
            f.jellyfin.add(f.alex)
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            Dispatchers.resetMain()
            f.clean()
        }
    }

    private fun album(n: Int) = Album(MediaRef("p", "album", "al%02d".format(n)), "Album %02d".format(n), emptyList(), cover = null, year = null, trackCount = 1)

    /** [count] albums in pages of [pageSize]; [favourites] are the ids the account has hearted (the server's list, the live set). */
    private inner class Library(val count: Int, val pageSize: Int, favourites: Set<Int>, var listFails: Boolean = false) {
        val all = (1..count).map(::album)
        val ids = MutableStateFlow(favourites.map { album(it).ref }.toSet())
        var pagesAsked = 0
        var favouriteReads = 0
        var withTotal = true

        val favorites = object : Favorites {
            override val supports = FavKind.entries.toSet()
            override val likedIds = MutableStateFlow(emptySet<TrackRef>())
            override val likedTracks = MutableStateFlow(emptyList<Track>())
            override suspend fun isLoaded() = true
            override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
            override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
            override fun favouriteIds(kind: FavKind) = ids
        }

        val browse = object : Browse {
            override suspend fun counts(): Outcome<BrowseCounts> = Outcome.Ok(BrowseCounts(count, 0, 0, 0))
            override suspend fun albums(cursor: Page.Cursor?): Outcome<Page<Album>> {
                pagesAsked++
                val start = cursor?.value?.toInt() ?: 0
                val end = minOf(start + pageSize, count)
                return Outcome.Ok(Page(all.subList(start, end), if (end < count) Page.Cursor(end.toString()) else null, if (withTotal) count else null))
            }
            override suspend fun artists(cursor: Page.Cursor?): Outcome<Page<Artist>> = Outcome.Ok(Page(emptyList()))
            override suspend fun genres(cursor: Page.Cursor?): Outcome<Page<Genre>> = Outcome.Ok(Page(emptyList()))
            override suspend fun playlists(cursor: Page.Cursor?): Outcome<Page<Playlist>> = Outcome.Ok(Page(emptyList()))
            override suspend fun genreAlbums(genre: MediaRef, cursor: Page.Cursor?): Outcome<Page<Album>> = Outcome.Ok(Page(emptyList()))
            override suspend fun favouriteAlbums(): Outcome<List<Album>> {
                favouriteReads++
                return if (listFails) Outcome.Err(ProviderError.Network)
                else Outcome.Ok(ids.value.mapNotNull { ref -> all.firstOrNull { it.ref == ref } }.sortedBy { it.title })
            }
        }

        fun provider(account: AccountId, withFavourites: Boolean = true) = object : MusicProvider {
            override val account = account
            override val streams = object : StreamResolver {
                override fun cached(track: TrackRef): ResolvedStream? = null
                override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
                override fun invalidate(track: TrackRef) = Unit
            }
            override val browse: Browse = this@Library.browse
            override val favorites: Favorites? = if (withFavourites) this@Library.favorites else null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun serve(account: AccountId, provider: MusicProvider) {
        val field = ProviderRegistry::class.java.getDeclaredField("providers").apply { isAccessible = true }
        (field.get(f.registry) as MutableMap<String, MusicProvider>)[account.value] = provider
    }

    private fun catalog() = CatalogViewModel(
        f.catalog, RecordingCatalogPlayer(mutableListOf()), PlayRequests(), f.registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("groups_pins", Context.MODE_PRIVATE) },
        FakeCatalogDownloads(), f.accountContext, MutableStateFlow(true), MutableStateFlow(emptySet()), SavedStateHandle()
    )

    private fun CatalogViewModel.browse() = stack.value.last().browse
    private fun BrowseList.ids() = items.map { it.key.substringAfterLast(':').removePrefix("al").toInt() }

    private fun CatalogViewModel.openAlbums(account: AccountId) {
        open(CatalogPage.Browse(BrowseKind.ALBUMS, "Albums", account))
        f.await("the page") { browse() != null }
    }

    private fun CatalogViewModel.loadToTheEnd() {
        while (browse()!!.next != null) {
            val before = browse()!!.items.size
            loadMore()
            f.await("a page") { browse()!!.items.size > before || browse()!!.next == null }
        }
    }

    @Test
    fun jellyfinShowsTheFavouritesFirstAndSkipsThemInAll() {
        val lib = Library(count = 10, pageSize = 4, favourites = setOf(7, 2))
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)

        val first = vm.browse()!!
        assertEquals(listOf(2, 7, 1, 3, 4), first.ids())
        assertEquals(BrowseGroups(favourites = 2, all = 8), first.groups)

        vm.loadToTheEnd()
        val all = vm.browse()!!
        assertEquals(listOf(2, 7, 1, 3, 4, 5, 6, 8, 9, 10), all.ids())
        // The whole list minus the favourites, with the server's total, from the first page to the last
        assertEquals(BrowseGroups(favourites = 2, all = 8), all.groups)
        assertEquals(10, all.items.size)
        assertEquals(1, lib.favouriteReads)
    }

    @Test
    fun aPageWhoseItemsAreAllFavouritesDoesNotStallThePaging() {
        // Page 2 (items 3 and 4) is all favourites: nothing new for «All», yet one loadMore must go on to the end
        val lib = Library(count = 8, pageSize = 2, favourites = setOf(3, 4))
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        assertEquals(listOf(3, 4, 1, 2), vm.browse()!!.ids())

        vm.loadMore()
        f.await("past the skipped page") { vm.browse()!!.ids().size > 4 }
        assertEquals(listOf(3, 4, 1, 2, 5, 6), vm.browse()!!.ids())
        vm.loadToTheEnd()
        assertEquals(listOf(3, 4, 1, 2, 5, 6, 7, 8), vm.browse()!!.ids())
        assertNull(vm.browse()!!.next)
        assertEquals("every page asked once", 4, lib.pagesAsked)
    }

    @Test
    fun theLastPageBeingAllFavouritesEndsThePagingToo() {
        val lib = Library(count = 6, pageSize = 3, favourites = setOf(4, 5, 6))
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        vm.loadMore()
        f.await("the end") { vm.browse()!!.next == null }
        assertEquals(listOf(4, 5, 6, 1, 2, 3), vm.browse()!!.ids())
        assertEquals(BrowseGroups(3, 3), vm.browse()!!.groups)
        assertFalse(vm.browse()!!.loadingMore)
    }

    @Test
    fun aFavouritesListThatCannotBeReadLeavesAllAlone() {
        val lib = Library(count = 6, pageSize = 3, favourites = setOf(2), listFails = true)
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        val state = vm.stack.value.last()
        assertFalse("the page is not broken", state.failed)
        assertNull("no group headers", state.browse!!.groups)
        assertEquals(listOf(1, 2, 3), state.browse!!.ids())

        // The next load asks again and the groups come
        lib.listFails = false
        vm.retry()
        f.await("the groups") { vm.browse()!!.groups != null }
        assertEquals(listOf(2, 1, 3), vm.browse()!!.ids())
    }

    @Test
    fun noFavouritesMeansNoGroupsAtAll() {
        val lib = Library(count = 5, pageSize = 5, favourites = emptySet())
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        assertNull(vm.browse()!!.groups)
        assertEquals(listOf(1, 2, 3, 4, 5), vm.browse()!!.ids())
    }

    @Test
    fun withoutTheServersTotalAllCountsWhatIsLoaded() {
        val lib = Library(count = 6, pageSize = 3, favourites = setOf(1)).apply { withTotal = false }
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        assertEquals(BrowseGroups(1, 2), vm.browse()!!.groups)
        vm.loadToTheEnd()
        assertEquals(BrowseGroups(1, 5), vm.browse()!!.groups)
    }

    @Test
    fun aHeartMovesTheItemBetweenTheGroupsWithoutAReload() {
        val lib = Library(count = 6, pageSize = 6, favourites = setOf(5))
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        assertEquals(listOf(5, 1, 2, 3, 4, 6), vm.browse()!!.ids())
        val reads = lib.favouriteReads
        val asked = lib.pagesAsked

        // Hearted from a menu: it joins the favourites, by name
        lib.ids.value = lib.ids.value + album(2).ref
        f.await("album 2 is a favourite") { vm.browse()!!.groups?.favourites == 2 }
        assertEquals(listOf(2, 5, 1, 3, 4, 6), vm.browse()!!.ids())
        assertEquals(BrowseGroups(2, 4), vm.browse()!!.groups)

        // Un-hearted: back in its place in All, the other stays
        lib.ids.value = lib.ids.value - album(5).ref
        f.await("album 5 left") { vm.browse()!!.groups?.favourites == 1 }
        assertEquals(listOf(2, 1, 3, 4, 5, 6), vm.browse()!!.ids())

        // The last favourite goes: the headers go with it
        lib.ids.value = emptySet()
        f.await("no groups") { vm.browse()!!.groups == null }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), vm.browse()!!.ids())
        assertEquals("no request for a heart", reads, lib.favouriteReads)
        assertEquals(asked, lib.pagesAsked)
    }

    @Test
    fun aFavouriteMovedWhileThePageWasPagedGoesBackToItsPlace() {
        // Un-hearted while its page is not loaded yet: it simply arrives with its page
        val lib = Library(count = 6, pageSize = 2, favourites = setOf(5, 1))
        serve(jf, lib.provider(jf))
        val vm = catalog()
        vm.openAlbums(jf)
        assertEquals(listOf(1, 5, 2), vm.browse()!!.ids())
        lib.ids.value = lib.ids.value - album(5).ref
        f.await("5 left the favourites") { vm.browse()!!.groups?.favourites == 1 }
        assertEquals(listOf(1, 2), vm.browse()!!.ids())
        vm.loadToTheEnd()
        assertEquals(listOf(1, 2, 3, 4, 5, 6), vm.browse()!!.ids())
    }

    @Test
    fun aYandexPageStaysTheLikedListWithNoGroups() {
        val lib = Library(count = 4, pageSize = 100, favourites = setOf(1, 2, 3, 4))
        serve(f.idA, lib.provider(f.idA))
        val vm = catalog()
        vm.openAlbums(f.idA)
        assertNull("liked only, no header", vm.browse()!!.groups)
        assertEquals(listOf(1, 2, 3, 4), vm.browse()!!.ids())
        assertEquals(0, lib.favouriteReads)
    }

    @Test
    fun anAccountWithoutFavouritesIsThePlainList() {
        val lib = Library(count = 4, pageSize = 100, favourites = setOf(1))
        serve(jf, lib.provider(jf, withFavourites = false))
        val vm = catalog()
        vm.openAlbums(jf)
        assertNull(vm.browse()!!.groups)
        assertTrue(vm.browse()!!.items.size == 4)
    }
}
