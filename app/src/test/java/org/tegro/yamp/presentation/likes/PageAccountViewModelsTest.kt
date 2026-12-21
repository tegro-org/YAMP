package org.tegro.yamp.presentation.likes

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.folders.FolderPins
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.presentation.main.likedIdsByAccount
import org.tegro.yamp.presentation.main.likedIdsIn
import org.tegro.yamp.presentation.media.MediaAccounts
import org.tegro.yamp.presentation.media.MediaAction
import org.tegro.yamp.presentation.media.MediaActionsViewModel
import org.tegro.yamp.presentation.media.MediaPlayer
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest
import org.tegro.yamp.presentation.queues.QueueSwitcherUiState
import org.tegro.yamp.presentation.queues.defaultNewAccount

/**
 * docs/one-page-per-section.md rows 8, 9 and 21–24 and the two Jellyfin users on one server: the catalog pages and
 * the album / artist actions act in the page's account (A is in context, B is not; alex signed in before sam).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PageAccountViewModelsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("pages")
    private val online = MutableStateFlow(true)
    private val played = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val downloads = FakeCatalogDownloads()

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

    private fun catalog() = CatalogViewModel(
        f.catalog,
        RecordingCatalogPlayer(played),
        PlayRequests(), f.registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("pages_pins", Context.MODE_PRIVATE) },
        downloads, online, MutableStateFlow(emptySet()), androidx.lifecycle.SavedStateHandle()
    )

    private fun liked(account: AccountId, kind: BrowseKind = BrowseKind.FAVOURITES) = CatalogPage.Browse(kind, "Liked", account)

    private fun CatalogViewModel.top() = stack.value.last()

    private val jellyfinTrack get() = songOf(
        TrackRef.of("jellyfin@${f.alex.serverId}", "t1"),
        ArtistBrief(MediaRef("jellyfin@${f.alex.serverId}", "artist", "ar"), "Band"),
        AlbumBrief(MediaRef("jellyfin@${f.alex.serverId}", "album", "al"), "Record")
    )

    private val yandexTrack = songOf(
        TrackRef.yandex("5"),
        ArtistBrief(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "7"), "Band"),
        AlbumBrief(MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5"), "Record")
    )

    private fun songOf(ref: TrackRef, artist: ArtistBrief, album: AlbumBrief) =
        Track(ref, "Song", listOf(artist), album, durationMs = null, cover = null, explicit = false)

    // region Row 23 and the pages from Search: which account a page opens in

    @Test
    fun openAlbumAndArtistKeepTheAccountTheyWereOpenedFrom() {
        val vm = catalog()
        vm.openTrackAlbum(yandexTrack, f.idB)
        assertEquals(f.idB, vm.top().page.account)
        vm.openTrackArtist(yandexTrack, f.idB)
        assertEquals(f.idB, vm.top().page.account)
        vm.openArtist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "8"), "Other", f.idB)
        assertEquals(f.idB, vm.top().page.account)
    }

    @Test
    fun aMismatchedOrMissingOwnerDoesNotOpenAnotherAccountsPage() {
        val vm = catalog()
        f.twoJellyfinUsers()
        vm.openTrackArtist(yandexTrack, f.sam.id)
        vm.openTrackAlbum(yandexTrack, AccountId.yandex("999"))
        assertTrue(vm.stack.value.isEmpty())
    }

    @Test
    fun thePageLoadsAndPlaysInItsAccount() {
        val vm = catalog()
        vm.open(CatalogPage.Album("5", "Record", f.idB))
        f.await("album of B") { vm.top().album != null }
        assertTrue(f.requests.toString(), f.requests.contains("GET /albums/5/with-tracks · token-b"))

        val previous = vm.top()
        vm.play(previous.page, previous.album!!.tracks)
        assertEquals("in ${f.idB.value}: 50 from 50", played.single())

        played.clear()
        vm.closeAll()
        vm.open(CatalogPage.Album("5", "Record", f.idA))
        f.await("album of A") { vm.top().album != null }
        vm.play(previous.page, previous.album!!.tracks)
        assertTrue("a stale callback cannot play as A", played.isEmpty())
        vm.play(vm.top().page, vm.top().album!!.tracks)
        assertEquals("in ${f.idA.value}: 50 from 50", played.single())
    }

    @Test
    fun aRefusedAccountsPageSaysSo() {
        f.refused += f.b.token
        val vm = catalog()
        vm.open(CatalogPage.Album("6", "Record", f.idB))
        f.await("failed") { vm.top().failed }
        assertTrue(vm.top().refused)
    }

    @Test
    fun theSecondJellyfinUsersPagesStayTheirs() {
        f.twoJellyfinUsers()
        val vm = catalog()
        vm.openTrackAlbum(jellyfinTrack, f.sam.id)
        assertEquals(f.sam.id, vm.top().page.account)
        vm.openTrackArtist(jellyfinTrack, f.sam.id)
        assertEquals(f.sam.id, vm.top().page.account)
        vm.openArtist(MediaRef("jellyfin@${f.alex.serverId}", "artist", "x"), "X", f.sam.id)
        assertEquals(f.sam.id, vm.top().page.account)
        vm.openTrackAlbum(jellyfinTrack, f.alex.id)
        assertEquals(f.alex.id, vm.top().page.account)
        vm.back()
        assertEquals(f.sam.id, vm.top().page.account)
    }

    // endregion

    // region Rows 8, 9: the likes page of an account

    @Test
    fun theOtherAccountsLikesPageReadsItsListOnOpen() {
        val vm = catalog()
        vm.open(liked(f.idB))
        f.await("loaded") { vm.top().tracks?.map { it.ref.id } == listOf("2") }
        assertTrue(f.requests.contains("GET /users/302/likes/tracks · token-b"))
    }

    @Test
    fun aListNeverReadFailsInsteadOfBeingEmptyAndComesBackWithTheNetwork() {
        f.offline = true
        online.value = false
        val vm = catalog()
        vm.open(liked(f.idB))
        f.await("failed") { vm.top().failed }
        assertEquals("not 'nothing here yet'", null, vm.top().tracks)

        f.offline = false
        online.value = true
        f.await("retried") { vm.top().tracks?.map { it.ref.id } == listOf("2") }
        assertEquals(false, vm.top().failed)
    }

    @Test
    fun theHeldListShowsAtOnceAndOfflineStays() = runBlocking {
        f.synced()
        f.offline = true
        val vm = catalog()
        vm.open(liked(f.idB))
        f.await("shown") { vm.top().tracks?.map { it.ref.id } == listOf("2") }
        assertEquals(false, vm.top().failed)
    }

    @Test
    fun downloadedShowsTheAccountsLikesOnTheDevice() {
        f.liked[f.b.uid] = listOf("2", "3")
        downloads.savedIds.value = setOf("3")
        val vm = catalog()
        vm.open(liked(f.idB, BrowseKind.DOWNLOADED))
        f.await("loaded") { vm.top().tracks?.map { it.ref.id } == listOf("3") }
    }

    @Test
    fun aRefusedAccountNeverReadSaysSoOnItsLikesPage() {
        f.refused += f.b.token
        val vm = catalog()
        vm.open(liked(f.idB))
        f.await("failed") { vm.top().failed }
        assertTrue(vm.top().refused)
    }

    // endregion

    // region Rows 21, 22: album / artist actions

    private val mediaCalls = java.util.concurrent.CopyOnWriteArrayList<String>()

    private var active = PlayQueue(7, "A", QueueKind.STATIC, account = f.idA.value)

    private fun media() = MediaActionsViewModel(
        MediaAccounts(f.registry::provider),
        object : MediaPlayer {
            override fun activeQueue() = active
            override fun playInAccount(account: AccountId, tracks: List<Track>) {
                mediaCalls += "in ${account.value}: ${tracks.joinToString { it.ref.id }}"
            }
            override suspend fun playNextTracks(tracks: List<Track>, source: AccountId, expectedId: Long): Boolean {
                mediaCalls += "next ${source.value} to $expectedId"
                return active.id == expectedId
            }
            override suspend fun addToEnd(tracks: List<Track>, source: AccountId, expectedId: Long) = false
        },
        {}, { _, _ -> },
        FolderPins { context.getSharedPreferences("pages_pins", Context.MODE_PRIVATE) }
    )

    private fun albumTarget(account: AccountId, ref: MediaRef = MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5")) =
        MediaTarget.of(Album(ref, "Record", emptyList(), cover = null, year = null, trackCount = 1), "Album", account)

    private fun MediaActionsViewModel.run(target: MediaTarget, action: MediaAction = MediaAction.PLAY_NOW, failed: (ProviderError?) -> Unit = {}) =
        albumAction(target, action, destination(target), { _, _ -> }, {}, failed, {})

    @Test
    fun playNowOnTheOtherAccountsAlbumGoesToItsQueueWithItsToken() {
        media().run(albumTarget(f.idB))
        f.await("played") { mediaCalls.isNotEmpty() }
        assertEquals("in ${f.idB.value}: 50", mediaCalls.single())
        assertTrue(f.requests.toString(), f.requests.single().endsWith("· token-b"))
    }

    @Test
    fun delayedAlbumActionKeepsTheOfferedQueueAndNeverClaimsAStaleEditSucceeded() {
        val vm = media()
        val target = albumTarget(f.idB)
        val offered = vm.destination(target)
        active = active.copy(id = 8, account = f.idB.value)
        vm.albumAction(target, MediaAction.PLAY_NEXT, offered, { _, _ -> }, { mediaCalls += "success" }, {}, {})
        f.await("queue checked") { mediaCalls.isNotEmpty() }
        assertEquals(listOf("next ${f.idB.value} to 7"), mediaCalls.toList())
        assertTrue(f.requests.all { it.endsWith("· token-b") })
    }

    @Test
    fun anAlbumOfARefusedAccountReportsUnavailable() {
        f.refused += f.b.token
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError?>()
        media().run(albumTarget(f.idB, MediaRef(MediaRef.PROVIDER_YANDEX, "album", "77"))) { said += it }
        f.await("failed") { said.isNotEmpty() }
        assertEquals(ProviderError.Unavailable("refused by the service"), said.single())
        assertTrue(mediaCalls.isEmpty())
    }

    @Test
    fun theSecondJellyfinUsersAlbumIsAskedAsThatUser() {
        f.twoJellyfinUsers()
        val ref = MediaRef("jellyfin@${f.alex.serverId}", "album", "al")
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError?>()
        media().run(albumTarget(f.sam.id, ref)) { said += it }
        f.await("asked") { f.requests.isNotEmpty() && said.isNotEmpty() }
        assertTrue(f.requests.toString(), f.requests.all { it.contains("/Users/sam/") })

        f.requests.clear()
        said.clear()
        active = active.copy(account = f.alex.id.value)
        assertEquals(null, media().destination(albumTarget(f.sam.id, ref)))
        media().run(albumTarget(f.idA, ref)) { said += it }
        assertTrue(f.requests.isEmpty())
        assertEquals(1, said.size)
    }

    // endregion

    // region Row 24 and "Add to queue…": the account a new radio or queue starts on

    private fun switcher(mode: QueueSwitcherRequest, accounts: List<AccountId>) = QueueSwitcherUiState(
        queues = emptyList(), activeId = null, mode = mode,
        accounts = accounts.map { AccountTag(it.value, it.id, it.id.take(1), androidx.compose.ui.graphics.Color.Gray) }
    )

    @Test
    fun theRadioPickerPreselectsThePagesAccount() {
        val fromB = QueueSwitcherRequest.StartRadio.of(yandexTrack, account = f.idB.value)
        assertEquals(f.idB.value, defaultNewAccount(switcher(fromB, listOf(f.idA, f.idB)), fromB))
        val signedOut = QueueSwitcherRequest.StartRadio.of(yandexTrack, account = "yandex:999")
        assertEquals(null, defaultNewAccount(switcher(signedOut, listOf(f.idA, f.idB)), signedOut))
        f.twoJellyfinUsers()
        val fromJellyfin = QueueSwitcherRequest.StartRadio.of(yandexTrack, account = f.sam.id.value)
        assertEquals(null, defaultNewAccount(switcher(fromJellyfin, listOf(f.idA, f.sam.id)), fromJellyfin))
    }

    @Test
    fun addToQueueDefaultsANewQueueToThePagesAccount() {
        f.twoJellyfinUsers()
        val from = QueueSwitcherRequest.AddTo(listOf(jellyfinTrack), "x", f.sam.id.value)
        assertEquals(f.sam.id.value, defaultNewAccount(switcher(from, listOf(f.idA, f.alex.id, f.sam.id)), from))
        assertEquals(listOf(f.sam.id.value), switcher(from, listOf(f.alex.id, f.sam.id)).addAccounts.map { it.key })
        val removed = switcher(from, listOf(f.alex.id))
        assertTrue(removed.addAccounts.isEmpty())
        assertEquals(null, defaultNewAccount(removed, from))
        val yandex = QueueSwitcherRequest.AddTo(listOf(yandexTrack), "x", f.idA.value)
        assertEquals(listOf(f.idA.value, f.idB.value), switcher(yandex, listOf(f.idA, f.idB)).addAccounts.map { it.key })
        assertTrue(switcher(yandex, listOf(f.idB)).addAccounts.isEmpty())
    }

    // endregion

    // region A tap on a result or a History row; the hearts of each account

    @Test
    fun standaloneNewRequiresAChoiceWhenThereIsNoActiveQueue() {
        val request = QueueSwitcherRequest.Switch()
        assertEquals(null, defaultNewAccount(switcher(request, listOf(f.idB, f.idA)), request))
        assertEquals(f.idB.value, defaultNewAccount(switcher(request, listOf(f.idB)), request))
    }

    @Test
    fun rowsShowTheirAccountsHeartsNeverAnothers() {
        val byAccount = mapOf(f.idA.value to setOf("1"), f.idB.value to setOf("2"))
        assertEquals(setOf("2"), likedIdsIn(f.idB, byAccount))
        assertEquals(emptySet<String>(), likedIdsIn(AccountId.yandex("999"), byAccount))
        assertEquals(emptySet<String>(), likedIdsIn(null, byAccount))
    }

    @Test
    fun likedIdsAreKeptPerAccountAndOnlyForAccountsWithFavourites() = runBlocking {
        f.synced()
        f.twoJellyfinUsers()
        val accounts = MutableStateFlow(
            listOf(f.idA, f.idB, f.alex.id).map { ProviderAccount(it.provider ?: Provider.YANDEX, it, it.id, null, true) }
        )
        val byAccount = likedIdsByAccount(accounts) { f.registry.provider(it)?.favorites }.first()
        assertEquals(mapOf(f.idA.value to setOf("1"), f.idB.value to setOf("2")), byAccount)
    }

    // endregion
}
