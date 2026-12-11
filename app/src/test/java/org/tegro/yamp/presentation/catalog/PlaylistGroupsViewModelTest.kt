package org.tegro.yamp.presentation.catalog

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.tegro.yamp.domain.provider.Library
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
 * The Playlists page with «Favourites» above the rest (5b step 6b) over fake providers (This device: [LocalPlaylistGroupsTest], a real
 * index): Jellyfin (favourites are part of the paged list: skipped in «All»), Yandex (liked playlists of other users above the account's
 * own, «My playlists»), the live move, the failure fallback, the reload after an edit, and opening a liked Yandex playlist.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaylistGroupsViewModelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("plgroups")
    private val jf = f.alex.id
    private val yandex = f.idA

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

    private fun list(provider: String, owner: String, n: Int) =
        Playlist(MediaRef(provider, "playlist", if (owner.isEmpty()) "pl%02d".format(n) else "$owner:$n"), "List %02d".format(n), 3, cover = null, isPublic = false)

    /**
     * [count] playlists in pages of [pageSize]; [favourites] are the numbers the account has hearted. Jellyfin: the hearts are among them
     * (the server's whole `IsFavorite` list is read apart). Yandex ([yandexLike]): the playlists of the page are the account's own
     * (owner 301), and [liked] are those of another user (owner 999) it liked.
     */
    private inner class Lists(
        val count: Int, val pageSize: Int, favourites: Set<Int> = emptySet(), var listFails: Boolean = false,
        private val yandexLike: Boolean = false, liked: List<Int> = emptyList(), var canHeart: Boolean = true
    ) {
        private val provider = if (yandexLike) "yandex" else "p"
        private val owner = if (yandexLike) "301" else ""
        val all = (1..count).map { list(provider, owner, it) }
        val likedOthers = liked.map { list(provider, "999", it) }.toMutableList()
        val ids = MutableStateFlow((if (yandexLike) likedOthers.map { it.ref } else favourites.map { list(provider, owner, it).ref }).toSet())
        var pagesAsked = 0
        var favouriteReads = 0
        val tick = MutableStateFlow(0)

        val favorites = object : Favorites {
            override val supports get() = if (canHeart) FavKind.entries.toSet() else setOf(FavKind.TRACK)
            override val likedIds = MutableStateFlow(emptySet<TrackRef>())
            override val likedTracks = MutableStateFlow(emptyList<Track>())
            override suspend fun isLoaded() = true
            override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
            override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
            override fun favouriteIds(kind: FavKind) = ids
        }

        val browse = object : Browse {
            override suspend fun counts(): Outcome<BrowseCounts> = Outcome.Ok(BrowseCounts(0, 0, 0, count))
            override suspend fun albums(cursor: Page.Cursor?): Outcome<Page<Album>> = Outcome.Ok(Page(emptyList()))
            override suspend fun artists(cursor: Page.Cursor?): Outcome<Page<Artist>> = Outcome.Ok(Page(emptyList()))
            override suspend fun genres(cursor: Page.Cursor?): Outcome<Page<Genre>> = Outcome.Ok(Page(emptyList()))
            override suspend fun playlists(cursor: Page.Cursor?): Outcome<Page<Playlist>> {
                pagesAsked++
                val start = cursor?.value?.toInt() ?: 0
                val end = minOf(start + pageSize, count)
                val next = if (end < count) Page.Cursor(end.toString()) else null
                return Outcome.Ok(Page(all.subList(start, end), next, if (yandexLike) null else count))
            }
            override suspend fun genreAlbums(genre: MediaRef, cursor: Page.Cursor?): Outcome<Page<Album>> = Outcome.Ok(Page(emptyList()))
            override suspend fun favouritePlaylists(): Outcome<List<Playlist>> {
                favouriteReads++
                if (listFails) return Outcome.Err(ProviderError.Network)
                val known = if (yandexLike) likedOthers else all
                return Outcome.Ok(ids.value.mapNotNull { ref -> known.firstOrNull { it.ref == ref } }.sortedBy { it.title })
            }
        }

        val library = object : Library {
            override suspend fun likedTracks(): Outcome<List<Track>> = Outcome.Ok(emptyList())
            override suspend fun playlists(): Outcome<List<Playlist>> = Outcome.Ok(all)
            override suspend fun playlistTracks(playlist: MediaRef): Outcome<List<Track>> = Outcome.Ok(emptyList())
        }

        fun provider(account: AccountId, withFavourites: Boolean = true) = object : MusicProvider {
            override val account = account
            override val streams = object : StreamResolver {
                override fun cached(track: TrackRef): ResolvedStream? = null
                override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
                override fun invalidate(track: TrackRef) = Unit
            }
            override val browse: Browse = this@Lists.browse
            override val library: Library = this@Lists.library
            override val favorites: Favorites? = if (withFavourites) this@Lists.favorites else null
            override val changes: StateFlow<Int> get() = tick
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun serve(account: AccountId, provider: MusicProvider) {
        val field = ProviderRegistry::class.java.getDeclaredField("providers").apply { isAccessible = true }
        (field.get(f.registry) as MutableMap<String, MusicProvider>)[account.value] = provider
    }

    private fun catalog() = CatalogViewModel(
        f.catalog, RecordingCatalogPlayer(mutableListOf()), PlayRequests(), f.registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("plgroups_pins", Context.MODE_PRIVATE) },
        FakeCatalogDownloads(), f.accountContext, MutableStateFlow(true), MutableStateFlow(emptySet()), SavedStateHandle()
    )

    private fun CatalogViewModel.browse() = stack.value.last().browse
    private fun BrowseList.titles() = items.map { (it as BrowseItem.OfPlaylist).playlist.title.removePrefix("List ").toInt() }

    private fun CatalogViewModel.openPlaylists(account: AccountId) {
        open(CatalogPage.Browse(BrowseKind.PLAYLISTS, "Playlists", account))
        f.await("the page") { browse() != null }
    }

    private fun CatalogViewModel.loadToTheEnd() {
        while (browse()!!.next != null) {
            val before = browse()!!.items.size
            loadMore()
            f.await("a page") { browse()!!.items.size > before || browse()!!.next == null }
        }
    }

    // region Jellyfin

    @Test
    fun jellyfinPlaylistsShowTheFavouritesFirstAndSkipThemInAllThroughThePaging() {
        val lists = Lists(count = 10, pageSize = 4, favourites = setOf(7, 2))
        serve(jf, lists.provider(jf))
        val vm = catalog()
        vm.openPlaylists(jf)

        assertEquals(listOf(2, 7, 1, 3, 4), vm.browse()!!.titles())
        assertEquals(BrowseGroups(favourites = 2, all = 8), vm.browse()!!.groups)
        vm.loadToTheEnd()
        assertEquals("no playlist twice: a favourite is skipped in All", listOf(2, 7, 1, 3, 4, 5, 6, 8, 9, 10), vm.browse()!!.titles())
        assertEquals(BrowseGroups(favourites = 2, all = 8), vm.browse()!!.groups)
        assertEquals(1, lists.favouriteReads)
    }

    @Test
    fun aJellyfinPageWhoseItemsAreAllFavouritesStillReachesTheEnd() {
        val lists = Lists(count = 8, pageSize = 2, favourites = setOf(3, 4))
        serve(jf, lists.provider(jf))
        val vm = catalog()
        vm.openPlaylists(jf)
        vm.loadMore()
        f.await("past the skipped page") { vm.browse()!!.items.size > 4 }
        vm.loadToTheEnd()
        assertEquals(listOf(3, 4, 1, 2, 5, 6, 7, 8), vm.browse()!!.titles())
        assertEquals("every page asked once", 4, lists.pagesAsked)
    }

    @Test
    fun aHeartFromAMenuMovesAPlaylistBetweenTheGroupsWithoutAReload() {
        val lists = Lists(count = 6, pageSize = 6, favourites = setOf(5))
        serve(jf, lists.provider(jf))
        val vm = catalog()
        vm.openPlaylists(jf)
        assertEquals(listOf(5, 1, 2, 3, 4, 6), vm.browse()!!.titles())
        val reads = lists.favouriteReads
        val asked = lists.pagesAsked

        lists.ids.value = lists.ids.value + list("p", "", 2).ref
        f.await("2 is a favourite") { vm.browse()!!.groups?.favourites == 2 }
        assertEquals(listOf(2, 5, 1, 3, 4, 6), vm.browse()!!.titles())
        lists.ids.value = lists.ids.value - list("p", "", 5).ref
        f.await("5 left") { vm.browse()!!.groups?.favourites == 1 }
        assertEquals(listOf(2, 1, 3, 4, 5, 6), vm.browse()!!.titles())
        lists.ids.value = emptySet()
        f.await("no groups") { vm.browse()!!.groups == null }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), vm.browse()!!.titles())
        assertEquals("no request for a heart", reads, lists.favouriteReads)
        assertEquals(asked, lists.pagesAsked)
    }

    @Test
    fun aFavouritesListThatCannotBeReadLeavesThePlainListAndTheNextLoadBringsTheGroups() {
        val lists = Lists(count = 6, pageSize = 3, favourites = setOf(2), listFails = true)
        serve(jf, lists.provider(jf))
        val vm = catalog()
        vm.openPlaylists(jf)
        val state = vm.stack.value.last()
        assertFalse("the page is not broken", state.failed)
        assertNull(state.browse!!.groups)
        assertEquals(listOf(1, 2, 3), state.browse!!.titles())

        lists.listFails = false
        vm.retry()
        f.await("the groups") { vm.browse()!!.groups != null }
        assertEquals(listOf(2, 1, 3), vm.browse()!!.titles())
    }

    @Test
    fun anEditTickReloadsThePageAndKeepsItsGroups() {
        val lists = Lists(count = 4, pageSize = 4, favourites = setOf(3))
        serve(jf, lists.provider(jf))
        val vm = catalog()
        vm.openPlaylists(jf)
        assertEquals(listOf(3, 1, 2, 4), vm.browse()!!.titles())
        val reads = lists.favouriteReads

        lists.tick.value += 1
        f.await("read again") { lists.favouriteReads > reads }
        assertEquals("still grouped", listOf(3, 1, 2, 4), vm.browse()!!.titles())
        assertEquals(BrowseGroups(1, 3), vm.browse()!!.groups)

        // and the heart still moves an item after the reload
        lists.ids.value = lists.ids.value + list("p", "", 1).ref
        f.await("1 joined") { vm.browse()!!.groups?.favourites == 2 }
        assertEquals(listOf(1, 3, 2, 4), vm.browse()!!.titles())
    }

    @Test
    fun anAccountWithoutFavouritesHasThePlainPlaylistList() {
        val lists = Lists(count = 4, pageSize = 100, favourites = setOf(1))
        serve(jf, lists.provider(jf, withFavourites = false))
        val vm = catalog()
        vm.openPlaylists(jf)
        assertNull(vm.browse()!!.groups)
        assertEquals(4, vm.browse()!!.items.size)
    }

    // endregion

    // region Yandex: the playlists of other users the account liked, above its own

    @Test
    fun yandexShowsTheLikedPlaylistsOfOthersThenTheAccountsOwnUnderMyPlaylists() {
        val lists = Lists(count = 4, pageSize = 100, yandexLike = true, liked = listOf(8, 9))
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)

        val page = vm.browse()!!
        assertEquals("the liked ones first, then the own list as it was", listOf(8, 9, 1, 2, 3, 4), page.titles())
        assertEquals(BrowseGroups(favourites = 2, all = 4, own = true), page.groups)
        val shownRefs = page.items.map { (it as BrowseItem.OfPlaylist).playlist.ref.id }
        assertEquals(listOf("999:8", "999:9", "301:1", "301:2", "301:3", "301:4"), shownRefs)
    }

    @Test
    fun yandexWithNoLikedPlaylistsIsThePageAsItWas() {
        val lists = Lists(count = 3, pageSize = 100, yandexLike = true, liked = emptyList())
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)
        assertNull("no headers", vm.browse()!!.groups)
        assertEquals(listOf(1, 2, 3), vm.browse()!!.titles())
    }

    @Test
    fun yandexWhoseLikedListCannotBeReadShowsTheOwnPlaylistsAloneAndAsksAgainOnTheNextLoad() {
        val lists = Lists(count = 3, pageSize = 100, yandexLike = true, liked = listOf(8), listFails = true)
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)
        assertFalse(vm.stack.value.last().failed)
        assertNull(vm.browse()!!.groups)
        assertEquals(listOf(1, 2, 3), vm.browse()!!.titles())

        lists.listFails = false
        vm.retry()
        f.await("the groups") { vm.browse()!!.groups != null }
        assertEquals(listOf(8, 1, 2, 3), vm.browse()!!.titles())
    }

    @Test
    fun anAccountThatCannotFavouritePlaylistsMakesNoRequestForTheLikedOnes() {
        // A Plus-less account: `supports` is tracks only; the page is its own list, and the liked list is not asked
        val lists = Lists(count = 3, pageSize = 100, yandexLike = true, liked = listOf(8), canHeart = false)
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)
        assertNull(vm.browse()!!.groups)
        assertEquals(0, lists.favouriteReads)
    }

    @Test
    fun unlikingALikedPlaylistTakesItOutOfFavouritesAndTheLastOneTakesTheHeadersAway() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = listOf(8, 9))
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)
        val reads = lists.favouriteReads

        // From the playlist's own page: the heart is turned off
        lists.ids.value = lists.ids.value - list("yandex", "999", 8).ref
        f.await("one left") { vm.browse()!!.groups?.favourites == 1 }
        assertEquals(listOf(9, 1, 2), vm.browse()!!.titles())
        assertEquals(BrowseGroups(1, 2, own = true), vm.browse()!!.groups)

        // liked again from the same page: back, without a request (it was read with the page)
        lists.ids.value = lists.ids.value + list("yandex", "999", 8).ref
        f.await("two again") { vm.browse()!!.groups?.favourites == 2 }
        assertEquals(listOf(8, 9, 1, 2), vm.browse()!!.titles())
        assertEquals("no request for a heart on a playlist the page knew", reads, lists.favouriteReads)

        lists.ids.value = emptySet()
        f.await("no groups") { vm.browse()!!.groups == null }
        assertEquals(listOf(1, 2), vm.browse()!!.titles())
    }

    @Test
    fun aPlaylistLikedFromElsewhereIsReadAndShownAtOnce() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = listOf(8))
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)
        val reads = lists.favouriteReads
        // Liked in the official app and found by the mirror: not among the page's items, so the liked list is read again
        val another = list("yandex", "999", 5)
        lists.likedOthers += another
        lists.ids.value = lists.ids.value + another.ref
        f.await("read again") { lists.favouriteReads > reads }
        assertEquals(listOf(5, 8, 1, 2), vm.browse()!!.titles())
        assertEquals(BrowseGroups(2, 2, own = true), vm.browse()!!.groups)
    }

    @Test
    fun anEditTickKeepsTheYandexGroupsToo() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = listOf(8))
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.openPlaylists(yandex)
        val reads = lists.favouriteReads
        lists.tick.value += 1
        f.await("read again") { lists.favouriteReads > reads }
        assertEquals(BrowseGroups(1, 2, own = true), vm.browse()!!.groups)
    }

    // endregion

    // region Opening a liked Yandex playlist

    @Test
    fun aLikedPlaylistOpensWithItsCardFromTheLikedList() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = listOf(8))
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.open(CatalogPage.Playlist("999:8", "List 08", yandex))
        f.await("the playlist") { vm.stack.value.last().playlist != null }
        val state = vm.stack.value.last()
        assertFalse(state.failed)
        assertEquals("yandex:playlist:999:8", state.playlist!!.ref.value)
        assertEquals(3, state.playlist!!.trackCount)
    }

    @Test
    fun aLikedPlaylistStillOpensWhenTheLikedListCannotBeReadFromItsTitle() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = listOf(8), listFails = true)
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.open(CatalogPage.Playlist("999:8", "List 08", yandex))
        f.await("the playlist") { vm.stack.value.last().playlist != null }
        assertFalse(vm.stack.value.last().failed)
        assertEquals("List 08", vm.stack.value.last().playlist!!.title)
    }

    @Test
    fun aLikedPlaylistTheAccountNoLongerLikesIsNotFound() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = emptyList())
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.open(CatalogPage.Playlist("999:8", "Gone", yandex))
        f.await("the answer") { !vm.stack.value.last().isLoading }
        assertTrue(vm.stack.value.last().failed)
    }

    @Test
    fun anOwnPlaylistStillComesFromTheOwnList() {
        val lists = Lists(count = 2, pageSize = 100, yandexLike = true, liked = listOf(8))
        serve(yandex, lists.provider(yandex))
        val vm = catalog()
        vm.open(CatalogPage.Playlist("301:2", "List 02", yandex))
        f.await("the playlist") { vm.stack.value.last().playlist != null }
        assertEquals("yandex:playlist:301:2", vm.stack.value.last().playlist!!.ref.value)
        assertEquals("the liked list is not even asked", 0, lists.favouriteReads)
    }

    // endregion
}
