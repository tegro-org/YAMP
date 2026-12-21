package org.tegro.yamp.presentation.likes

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
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.download.DownloadQueueState
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.folders.FolderPins
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.provider.yandex.toPlaylist
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.presentation.catalog.LibraryRow
import org.tegro.yamp.presentation.catalog.PageDownload
import org.tegro.yamp.presentation.catalog.catalogPagesFor
import org.tegro.yamp.presentation.main.LibrarySection
import org.tegro.yamp.presentation.main.PlaylistAccounts
import org.tegro.yamp.presentation.main.PlaylistsViewModel
import org.tegro.yamp.presentation.main.components.MainTab
import org.tegro.yamp.presentation.main.librarySectionOf
import org.tegro.yamp.presentation.main.openLibraryRow

/**
 * docs/one-page-per-section.md rows 1–7 and the new page items: Liked, Downloaded and Playlists are one catalog page
 * for every account (A is in context, B is not; alex and sam are two users on one Jellyfin server).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OnePageViewModelsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("onepage")
    private val played = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val downloads = FakeCatalogDownloads()
    private val plusMissing = MutableStateFlow<Set<String>>(emptySet())

    private val library = MainTab.LIBRARY.route
    private val home = MainTab.HOME.route

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        f.clean()
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        f.clean()
    }

    private fun catalog(saved: SavedStateHandle = SavedStateHandle()) = CatalogViewModel(
        f.catalog, RecordingCatalogPlayer(played), PlayRequests(), f.registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("onepage_pins", Context.MODE_PRIVATE) },
        downloads, MutableStateFlow(true), plusMissing, saved
    )

    private fun page(kind: BrowseKind, account: AccountId, title: String = kind.name) = CatalogPage.Browse(kind, title, account)

    private fun CatalogViewModel.top() = stack.value.last()
    private fun CatalogViewModel.shownIds() = top().tracks?.map { it.ref.id }

    private fun CatalogViewModel.openLikes(account: AccountId, kind: BrowseKind, expected: List<String>) {
        open(page(kind, account))
        f.await("$kind of ${account.value}") { shownIds() == expected }
    }

    // region Rows 1–3: hearts, unlike removes the row, the list is live

    @Test
    fun everyYandexAccountsLikesHaveHeartsAndAnUnlikeRemovesTheRow() = runBlocking {
        f.synced()
        for ((account, id) in listOf(f.idA to "1", f.idB to "2")) {
            val vm = catalog()
            vm.openLikes(account, BrowseKind.FAVOURITES, listOf(id))
            assertTrue(vm.top().hearts)

            f.library.setLiked(trackDto(id), false, account)

            f.await("row gone") { vm.shownIds() == emptyList<String>() }
            assertFalse("empty, not loading or failed", vm.top().isLoading || vm.top().failed)
        }
    }

    @Test
    fun aSyncMadeElsewhereShowsOnTheOpenPage() = runBlocking {
        f.synced()
        for ((account, uid, id) in listOf(Triple(f.idA, f.a.uid, "1"), Triple(f.idB, f.b.uid, "2"))) {
            val vm = catalog()
            vm.openLikes(account, BrowseKind.FAVOURITES, listOf(id))
            f.liked[uid] = listOf("9", id)
            f.library.syncLikes(account)
            // The same ids in another order are another list too
            f.await("synced") { vm.shownIds() == listOf("9", id) }
            f.liked[uid] = listOf(id)
        }
    }

    @Test
    fun theDownloadedListFollowsTheFilesAndASharedFileIsEveryLikersOwn() = runBlocking {
        f.liked[f.a.uid] = listOf("7", "1")
        f.liked[f.b.uid] = listOf("2", "7")
        f.synced()
        val vmB = catalog()
        vmB.openLikes(f.idB, BrowseKind.DOWNLOADED, emptyList())
        assertTrue(vmB.top().hearts)
        assertNull("no button on Downloaded", vmB.top().download)

        downloads.savedIds.value = setOf("7")
        f.await("saved file shows") { vmB.shownIds() == listOf("7") }
        val vmA = catalog()
        vmA.openLikes(f.idA, BrowseKind.DOWNLOADED, listOf("7"))

        downloads.savedIds.value = setOf("7", "2")
        f.await("another file") { vmB.shownIds() == listOf("2", "7") }
        assertEquals("A does not like 2", listOf("7"), vmA.shownIds())

        f.library.setLiked(trackDto("7"), false, f.idB)
        f.await("unliked") { vmB.shownIds() == listOf("2") }
        assertEquals(listOf("7"), vmA.shownIds())
    }

    @Test
    fun jellyfinAndThisDeviceHaveNoHeartsAndTwoUsersOfAServerAreNamed() {
        f.jellyfin.add(f.alex)
        val one = catalog()
        one.open(page(BrowseKind.FAVOURITES, f.alex.id))
        assertFalse(one.top().hearts)
        assertEquals("Home Media", one.top().serverName)
        assertNull("one user: the server's name says enough", one.top().accountLabel)

        f.jellyfin.add(f.sam)
        for (user in listOf(f.alex, f.sam)) {
            val vm = catalog()
            vm.open(page(BrowseKind.FAVOURITES, user.id))
            assertEquals("${user.userName} · Home Media", vm.top().accountLabel)
            assertEquals("the offline banner still names the server", "Home Media", vm.top().serverName)
        }
    }

    // endregion

    // region Row 4: what plays, and its label

    @Test
    fun firstAccountsLikedPageAlsoPlaysInItsOwnQueue() = runBlocking {
        f.liked[f.a.uid] = listOf("1", "4")
        f.synced()
        val vm = catalog()
        vm.openLikes(f.idA, BrowseKind.FAVOURITES, listOf("1", "4"))
        val tracks = vm.top().tracks!!

        vm.play(vm.top().page, tracks)
        vm.play(vm.top().page, tracks, shuffle = true)
        vm.play(vm.top().page, tracks, 1)

        assertEquals("in ${f.idA.value}: 1, 4 from 1 · LIBRARY", played.first())
        assertTrue(played[1].startsWith("in ${f.idA.value}:"))
        assertEquals("in ${f.idA.value}: 1, 4 from 4 · LIBRARY", played.last())
    }

    @Test
    fun anotherAccountsLikedPagePlaysInItsQueueAsMyMusic() = runBlocking {
        f.liked[f.b.uid] = listOf("2", "6")
        f.synced()
        val vm = catalog()
        vm.openLikes(f.idB, BrowseKind.FAVOURITES, listOf("2", "6"))
        val tracks = vm.top().tracks!!

        vm.play(vm.top().page, tracks)
        vm.play(vm.top().page, tracks, 1)

        assertEquals(
            listOf("in ${f.idB.value}: 2, 6 from 2 · LIBRARY", "in ${f.idB.value}: 2, 6 from 6 · LIBRARY"),
            played.toList()
        )
    }

    @Test
    fun aTapOnDownloadedQueuesAllLikesAndItsButtonsPlayTheShownList() = runBlocking {
        f.liked[f.a.uid] = listOf("1", "4", "5")
        f.liked[f.b.uid] = listOf("2", "6")
        f.synced()
        downloads.savedIds.value = setOf("4", "6")
        val vm = catalog()
        vm.openLikes(f.idA, BrowseKind.DOWNLOADED, listOf("4"))
        vm.play(vm.top().page, vm.top().tracks!!, 0)
        vm.play(vm.top().page, vm.top().tracks!!)
        vm.closeAll()
        vm.openLikes(f.idB, BrowseKind.DOWNLOADED, listOf("6"))
        vm.play(vm.top().page, vm.top().tracks!!, 0)
        vm.play(vm.top().page, vm.top().tracks!!)

        assertEquals(
            listOf(
                "in ${f.idA.value}: 1, 4, 5 from 4 · LIBRARY",
                "in ${f.idA.value}: 4 from 4 · LIBRARY",
                "in ${f.idB.value}: 2, 6 from 6 · LIBRARY",
                "in ${f.idB.value}: 6 from 6 · LIBRARY"
            ),
            played.toList()
        )
    }

    @Test
    fun aYandexPlaylistIsMyMusicAndJellyfinListsPlayAsBefore() {
        f.twoJellyfinUsers()
        val vm = catalog()
        vm.open(CatalogPage.Playlist("301:1003", "Mine", f.idA))
        vm.play(vm.top().page, listOf(f.track("7")))
        vm.closeAll()
        vm.open(CatalogPage.Playlist("302:2003", "Theirs", f.idB))
        vm.play(vm.top().page, listOf(f.track("8"), f.track("8")), 1)
        vm.closeAll()
        vm.open(page(BrowseKind.DOWNLOADED, f.sam.id))
        val song = f.track("9").copy(ref = org.tegro.yamp.domain.queue.TrackRef.of("jellyfin@${f.sam.serverId}", "9"))
        vm.play(vm.top().page, listOf(song), 0)

        assertEquals(
            listOf(
                "in ${f.idA.value}: 7 from 7 · LIBRARY",
                "in ${f.idB.value}: 8, 8 from 8 at 1 · LIBRARY",
                // Not the library's label: as Jellyfin lists always did
                "in ${f.sam.id.value}: 9 from 9"
            ),
            played.toList()
        )
    }

    // endregion

    // region The download button and no Plus

    @Test
    fun theDownloadButtonIsTheLikedPagesAndItsStateTheAccountsAlone() = runBlocking {
        f.synced()
        val vm = catalog()
        vm.openLikes(f.idB, BrowseKind.FAVOURITES, listOf("2"))
        f.await("button") { vm.top().download == PageDownload() }

        downloads.run(f.idA).value = PageDownload(DownloadQueueState.RUNNING)
        downloads.run(f.idB).value = PageDownload(DownloadQueueState.WAITING, waitingForTurn = true)
        f.await("waiting") { vm.top().download?.state == DownloadQueueState.WAITING }
        assertTrue(vm.top().download!!.waitingForTurn)
    }

    @Test
    fun jellyfinHasTheButtonAndAnUnavailableSourceCannotReplaceItsPage() {
        f.jellyfin.add(f.alex)
        val vm = catalog()
        vm.open(page(BrowseKind.FAVOURITES, f.alex.id))
        f.await("button") { vm.top().download != null }

        // This fixture has no local source. Invalid navigation must not rebind the visible page.
        vm.open(page(BrowseKind.FAVOURITES, AccountId.local()))
        assertEquals(f.alex.id, vm.top().page.account)
        assertEquals(1, vm.stack.value.size)
    }

    @Test
    fun anAccountWithoutPlusIsMarkedOnItsLikedPageOnly() = runBlocking {
        f.synced()
        plusMissing.value = setOf(f.idB.value)
        val vm = catalog()
        vm.openLikes(f.idB, BrowseKind.FAVOURITES, listOf("2"))
        f.await("marked") { vm.top().noPlus }
        assertTrue("hearts stay", vm.top().hearts)
        vm.closeAll()
        vm.openLikes(f.idA, BrowseKind.FAVOURITES, listOf("1"))
        assertFalse(vm.top().noPlus)

        // Plus found again: the hint goes
        vm.closeAll()
        vm.openLikes(f.idB, BrowseKind.FAVOURITES, listOf("2"))
        f.await("marked") { vm.top().noPlus }
        plusMissing.value = emptySet()
        f.await("cleared") { !vm.top().noPlus }
    }

    // endregion

    // region Row 5: staying on the page

    @Test
    fun theMusicTabKeepsItsListPageOverATabSwitch() = runBlocking {
        f.synced()
        val vm = catalog()
        vm.showTab(library)
        vm.openLikes(f.idB, BrowseKind.FAVOURITES, listOf("2"))

        vm.showTab(home)
        assertTrue(vm.stack.value.isEmpty())
        assertEquals(1, vm.parked.value.size)
        vm.showTab(MainTab.SEARCH.route)
        vm.showTab(library)

        assertEquals(page(BrowseKind.FAVOURITES, f.idB), vm.top().page)
        assertEquals("its rows are there at once", listOf("2"), vm.shownIds())
        // Live again
        f.library.setLiked(trackDto("2"), false, f.idB)
        f.await("row gone") { vm.shownIds() == emptyList<String>() }
    }

    @Test
    fun onlyLibraryListsAndAPlaylistOnThemAreKept() {
        val vm = catalog()
        vm.showTab(library)
        vm.open(page(BrowseKind.PLAYLISTS, f.idA))
        vm.open(CatalogPage.Playlist("301:1003", "Mine", f.idA))
        vm.showTab(home)
        vm.showTab(library)
        assertEquals(2, vm.stack.value.size)

        vm.closeAll()
        vm.open(page(BrowseKind.DOWNLOADED, f.idA))
        vm.open(CatalogPage.Album("5", "Record", f.idA))
        vm.showTab(home)
        vm.showTab(library)
        assertEquals("the album closes, as before", listOf(page(BrowseKind.DOWNLOADED, f.idA)), vm.stack.value.map { it.page })

        vm.closeAll()
        vm.open(page(BrowseKind.ALBUMS, f.idA))
        vm.showTab(home)
        vm.showTab(library)
        assertTrue("Albums close as before", vm.stack.value.isEmpty())
    }

    @Test
    fun anotherTabsPagesCloseAndTheSameTabAgainKeepsThem() {
        val vm = catalog()
        vm.showTab(home)
        vm.open(page(BrowseKind.FAVOURITES, f.idA))
        // The screen rebuilt on the same tab
        vm.showTab(home)
        assertEquals(1, vm.stack.value.size)
        vm.showTab(library)
        assertTrue("a Home page is not the Music tab's", vm.stack.value.isEmpty())
        vm.showTab(home)
        assertTrue(vm.stack.value.isEmpty())
    }

    @Test
    fun aTabNeverDrawsAnotherTabsPages() {
        val vm = catalog()
        vm.showTab(library)
        vm.open(page(BrowseKind.FAVOURITES, f.idA))
        fun pagesOf(tab: String) = catalogPagesFor(tab, vm.stackTab.value, vm.stack.value, vm.parked.value).map { it.page }
        assertEquals(1, pagesOf(library).size)
        assertTrue("Home coming into view", pagesOf(home).isEmpty())
        vm.showTab(home)
        assertEquals("the Music tab going out of view still draws its page", 1, pagesOf(library).size)
        assertTrue(pagesOf(home).isEmpty())
    }

    @Test
    fun theListPageComesBackAfterAProcessRestore() = runBlocking {
        f.synced()
        val saved = SavedStateHandle()
        val first = catalog(saved)
        first.showTab(library)
        first.open(page(BrowseKind.DOWNLOADED, f.idB, "Downloaded"))

        val restored = catalog(saved)
        restored.showTab(library)
        assertEquals(page(BrowseKind.DOWNLOADED, f.idB, "Downloaded"), restored.top().page)
        assertTrue(restored.top().hearts)

        // Saved while another tab was shown, and the app comes back on that one
        restored.showTab(home)
        val again = catalog(saved)
        again.showTab(home)
        assertTrue(again.stack.value.isEmpty())
        again.showTab(library)
        assertEquals(page(BrowseKind.DOWNLOADED, f.idB, "Downloaded"), again.top().page)

        // Left with Back: nothing to come back to
        again.back()
        val after = catalog(saved)
        after.showTab(library)
        assertTrue(after.stack.value.isEmpty())
    }

    @Test
    fun restoredPlayerPageKeepsItsOwnerAboveAnotherLibraryAndDropsOnlyAnUnavailableChild() {
        val saved = SavedStateHandle()
        val first = catalog(saved)
        first.showTab(library)
        val parent = page(BrowseKind.PLAYLISTS, f.idB)
        val child = CatalogPage.Album("5", "Record", f.idA)
        first.open(parent)
        first.open(child, fromPlayer = true)
        f.auth.allAccounts.value = listOf(f.b, f.a)
        val restored = catalog(saved)
        restored.showTab(library)
        assertEquals(listOf(parent, child), restored.stack.value.map { it.page })
        assertTrue(restored.top().fromPlayer)
        f.auth.allAccounts.value = listOf(f.b)
        val afterRemoval = catalog(saved)
        afterRemoval.showTab(library)
        assertEquals(listOf(parent), afterRemoval.stack.value.map { it.page })
    }

    @Test
    fun aSavedPageOfASignedOutAccountOrAnUnknownKindIsTheRoot() {
        val saved = SavedStateHandle()
        val first = catalog(saved)
        first.showTab(library)
        first.open(page(BrowseKind.FAVOURITES, f.idB))
        f.auth.allAccounts.value = listOf(f.a)
        val restored = catalog(saved)
        restored.showTab(library)
        assertTrue(restored.stack.value.isEmpty())

        f.auth.allAccounts.value = listOf(f.a, f.b)
        val odd = SavedStateHandle(mapOf("library_page_kind" to "LIKED", "library_page_account" to f.idB.value))
        val unknown = catalog(odd)
        unknown.showTab(library)
        assertTrue(unknown.stack.value.isEmpty())
    }

    @Test
    fun aSectionSavedByAnEarlierVersionIsTheRoot() {
        for (old in listOf("LIKED", "DOWNLOADED", "PLAYLISTS", "nonsense", null)) assertNull(old, librarySectionOf(old))
        assertEquals(LibrarySection.HISTORY, librarySectionOf("HISTORY"))
    }

    // endregion

    // region Re-pointed rows

    @Test
    fun everyAccountsRowsOpenCatalogPages() {
        for (account in listOf(f.idA, f.idB)) {
            val opened = mutableListOf<CatalogPage>()
            listOf(LibraryRow.LIKED, LibraryRow.PLAYLISTS, LibraryRow.DOWNLOADED).forEach { openLibraryRow(account, it, it.name) { page -> opened += page } }
            assertEquals(
                listOf(
                    CatalogPage.Browse(BrowseKind.FAVOURITES, "LIKED", account),
                    CatalogPage.Browse(BrowseKind.PLAYLISTS, "PLAYLISTS", account),
                    CatalogPage.Browse(BrowseKind.DOWNLOADED, "DOWNLOADED", account)
                ),
                opened
            )
        }
    }

    @Test
    fun aRowWithAnUnknownAccountCannotUseAnotherAccount() {
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.FAVOURITES, "Liked", AccountId.yandex("")))
        assertTrue(vm.stack.value.isEmpty())
    }

    // endregion

    // region The playlist page of a Yandex account

    private suspend fun seedPlaylist() {
        val dto = UserPlaylistDto(uid = JsonPrimitive(f.a.uid.toLong()), kind = JsonPrimitive(1003), title = "Mine", trackCount = 1, revision = 5)
        f.cache.saveUserPlaylists(f.idA.value, listOf(dto))
        f.cache.savePlaylistTracks(f.idA.value, "1003", 5, listOf(trackDto("1")))
        f.playlists.forget(f.idA)
        f.playlists.playlistsFor(f.idA)
    }

    private fun playlistsViewModel() = PlaylistsViewModel(
        context.resources, PlaylistAccounts(f.registry::provider)
    )

    /** The page only needs the list's entry: the tracks, the offline copy and a failure's reason are the screen's. */
    @Test
    fun aYandexPlaylistPageOpensFromTheHeldListWithoutNetwork() = runBlocking {
        seedPlaylist()
        f.offline = true
        val vm = catalog()
        vm.open(CatalogPage.Playlist("${f.a.uid}:1003", "Mine", f.idA))
        f.await("listed") { vm.top().playlist != null }
        assertFalse(vm.top().failed)

        val playlists = playlistsViewModel()
        playlists.open(vm.top().playlist!!, f.idA)
        f.await("tracks") { playlists.opened.value?.tracks?.map { it.ref.id } == listOf("1") }
        playlists.close()
    }

    @Test
    fun theOpenedPlaylistStaysWhenAnotherAccountLoads() = runBlocking {
        seedPlaylist()
        f.offline = true
        val playlists = playlistsViewModel()
        val mine = f.playlists.playlistsFor(f.idA).single().toPlaylist()!!
        playlists.open(mine, f.idA)
        f.await("tracks") { playlists.opened.value?.tracks?.size == 1 }

        f.auth.allAccounts.value = listOf(f.b, f.a)
        f.playlists.playlistsFor(f.idB)

        f.await("still open") { playlists.opened.value?.let { !it.isLoading && it.tracks.size == 1 } == true }
        assertNotNull(playlists.opened.value)
        assertEquals(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "${f.a.uid}:1003"), playlists.opened.value!!.playlist.ref)
        playlists.close()
    }

    // endregion

    // region 5a-6, step 7: the Downloaded page's sections, its taps, an item offline

    private fun track(id: String) = org.tegro.yamp.domain.media.Track(
        org.tegro.yamp.domain.queue.TrackRef.of("yandex", id), "T$id", emptyList(), null, 1000L, null, explicit = false
    )

    @Test
    fun theDownloadedPageCarriesTheAccountsOwnSongsAndItemsAndFollowsThem() = runBlocking {
        f.synced()
        downloads.downloadedState(f.idB, org.tegro.yamp.data.download.AccountDownloads(listOf(track("5")), emptyList()))
        val vm = catalog()
        vm.open(page(BrowseKind.DOWNLOADED, f.idA))
        f.await("page loaded") { !vm.top().isLoading }
        assertEquals("another account's songs are not shown", emptyList<String>(), vm.top().downloaded?.songs?.map { it.ref.id }.orEmpty())

        downloads.downloadedState(f.idA).value = org.tegro.yamp.data.download.AccountDownloads(listOf(track("6")), emptyList())
        f.await("songs") { vm.top().downloaded?.songs?.map { it.ref.id } == listOf("6") }
    }

    @Test
    fun aSectionIsQueuedFromTheTappedSongInThePagesAccountAndNeverSwappedForTheLikes() = runBlocking {
        f.synced()
        for (account in listOf(f.idA, f.idB)) {
            val vm = catalog()
            vm.open(page(BrowseKind.DOWNLOADED, account))
            f.await("page loaded") { !vm.top().isLoading }
            played.clear()

            vm.playSection(vm.top().page, listOf(track("6"), track("7")), 1)
            vm.playSection(vm.top().page, listOf(track("6"), track("7")), null, shuffle = false)

            val where = "in ${account.value}"
            assertEquals(
                listOf("$where: 6, 7 from 7 · LIBRARY", "$where: 6, 7 from 6 · LIBRARY"),
                played.toList()
            )
        }
    }

    @Test
    fun anItemOpensOfflineFromItsStoredMembersAndASongThatIsNotThereStaysInTheList() = runBlocking {
        f.synced()
        f.offline = true
        val origin = org.tegro.yamp.data.cache.DownloadOriginEntity(
            1, f.idA.value, org.tegro.yamp.data.cache.Downloads.ALBUM, "yandex:album:4242", null, "Night Drive", null, null, 0L
        )
        downloads.stored[Triple(f.idA, org.tegro.yamp.data.cache.Downloads.ALBUM, "yandex:album:4242")] =
            org.tegro.yamp.presentation.catalog.StoredItem(origin, listOf(track("1"), track("2"), track("3")))
        val vm = catalog()

        vm.open(CatalogPage.Album("4242", "Night Drive", f.idA))

        f.await("album from the store") { vm.top().album?.tracks?.size == 3 }
        assertFalse(vm.top().failed)
        assertEquals("Night Drive", vm.top().album?.title)
        // An album the account did not download still fails offline
        vm.open(CatalogPage.Album("9999", "Other", f.idA))
        f.await("failed") { vm.top().failed }
    }

    // endregion

    private fun trackDto(id: String) = TrackDetailsDto(id = JsonPrimitive(id), title = "Liked $id")
}
