package org.tegro.yamp.presentation.likes

import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.PlayQueue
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
import org.junit.Assert.assertFalse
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
import org.tegro.yamp.presentation.catalog.CatalogPlayer
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.presentation.history.historyRowOf
import org.tegro.yamp.presentation.main.likedIdsByAccount
import org.tegro.yamp.presentation.main.likedIdsIn
import org.tegro.yamp.presentation.main.ownAccountToPlay
import org.tegro.yamp.presentation.main.queueTakes
import org.tegro.yamp.presentation.media.MediaAccounts
import org.tegro.yamp.presentation.media.MediaAction
import org.tegro.yamp.presentation.media.MediaActionsViewModel
import org.tegro.yamp.presentation.media.MediaPlayer
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.queues.QueueSwitcherRequest
import org.tegro.yamp.presentation.queues.QueueSwitcherUiState
import org.tegro.yamp.presentation.main.playerQualitySheet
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
    fun anAccountThatCannotHoldTheTrackOpensNoPage() {
        val vm = catalog()
        f.twoJellyfinUsers()
        vm.openTrackArtist(yandexTrack, f.sam.id)
        vm.openTrackAlbum(yandexTrack, f.sam.id)
        vm.openArtist(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "7"), "Band", f.sam.id)
        assertTrue("never the context's instead", vm.stack.value.isEmpty())
    }

    @Test
    fun thePageLoadsAndPlaysInItsAccount() {
        val vm = catalog()
        vm.open(CatalogPage.Album("5", "Record", f.idB))
        f.await("album of B") { vm.top().album != null }
        assertTrue(f.requests.toString(), f.requests.contains("GET /albums/5/with-tracks · token-b"))

        vm.play(vm.top().album!!.tracks)
        assertEquals("in ${f.idB.value}: 50 from 50", played.single())

        played.clear()
        vm.closeAll()
        vm.open(CatalogPage.Album("5", "Record", f.idA))
        f.await("album of A") { vm.top().album != null }
        vm.play(vm.top().album!!.tracks)
        assertEquals("the context's page starts in its own queue too", "in ${f.idA.value}: 50 from 50", played.single())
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

    /** [inserted]: what the fake queue answers to "Play next" / "Add to end" (the tracks it really took). */
    private fun media(
        queueAccount: AccountId = f.idA, inserted: Int = 1, writeFails: Boolean = false, origin: String? = null
    ) = MediaActionsViewModel(
        MediaAccounts { f.registry.provider(it) },
        object : MediaPlayer {
            override fun activeQueue() = PlayQueue(id = 1L, name = "q", kind = QueueKind.STATIC, account = queueAccount.value, origin = origin)
            override fun playInAccount(account: AccountId, tracks: List<Track>) {
                mediaCalls += "in ${account.value}: ${tracks.joinToString { it.ref.id }}"
            }
            override suspend fun playNextTracks(tracks: List<Track>, account: AccountId): Int {
                mediaCalls += "next ${account.value}: ${tracks.joinToString { it.ref.id }}"
                check(!writeFails) { "disk full" }
                return inserted
            }
            override suspend fun addToEnd(tracks: List<Track>, account: AccountId): Int {
                mediaCalls += "end ${account.value}: ${tracks.joinToString { it.ref.id }}"
                check(!writeFails) { "disk full" }
                return inserted
            }
        },
        {}, { _, _ -> },
        FolderPins { context.getSharedPreferences("pages_pins", Context.MODE_PRIVATE) }
    )

    private fun albumTarget(account: AccountId, ref: MediaRef = MediaRef(MediaRef.PROVIDER_YANDEX, "album", "5")) =
        MediaTarget.of(Album(ref, "Record", emptyList(), cover = null, year = null, trackCount = 1), "Album", account)

    private fun MediaActionsViewModel.run(
        target: MediaTarget,
        action: MediaAction = MediaAction.PLAY_NOW,
        done: (Int) -> Unit = {},
        notAdded: () -> Unit = {},
        failed: (ProviderError?) -> Unit = {}
    ) = albumAction(target, action, { _, _ -> }, done, { notAdded() }, failed)

    @Test
    fun playNowOnTheOtherAccountsAlbumGoesToItsQueueWithItsToken() {
        media().run(albumTarget(f.idB))
        f.await("played") { mediaCalls.isNotEmpty() }
        assertEquals("in ${f.idB.value}: 50", mediaCalls.single())
        assertTrue(f.requests.toString(), f.requests.single().endsWith("· token-b"))
    }

    @Test
    fun everyAccountsAlbumStartsInItsOwnQueueTheContextsToo() {
        for (account in listOf(f.idA, f.idB)) {
            mediaCalls.clear()
            media().run(albumTarget(account))
            f.await("played") { mediaCalls.isNotEmpty() }
            assertEquals("in ${account.value}: 50", mediaCalls.single())
        }
    }

    @Test
    fun addToEndAndPlayNextReportTheTracksTheQueueReallyTook() {
        for ((action, call) in listOf(MediaAction.ADD_TO_END to "end", MediaAction.PLAY_NEXT to "next")) {
            mediaCalls.clear()
            val done = java.util.concurrent.CopyOnWriteArrayList<Int>()
            media(inserted = 1).run(albumTarget(f.idB), action, done = { done += it })
            f.await("reported") { done.isNotEmpty() }
            assertEquals("the real count, not the album's", listOf(1), done)
            assertEquals("$call ${f.idB.value}: 50", mediaCalls.single())
        }
    }

    @Test
    fun aQueueThatTookNothingGivesNoAddedMessageAndOneFailure() {
        for (action in listOf(MediaAction.ADD_TO_END, MediaAction.PLAY_NEXT)) {
            val done = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val notAdded = java.util.concurrent.atomic.AtomicInteger()
            media(inserted = 0).run(albumTarget(f.idB), action, done = { done += it }, notAdded = { notAdded.incrementAndGet() })
            f.await("failure said") { notAdded.get() > 0 }
            Thread.sleep(50)
            assertEquals("one message", 1, notAdded.get())
            assertTrue("no \"Added: N\": $done", done.isEmpty())
        }
    }

    @Test
    fun aQueueWriteThatFailsIsSaidAndDoesNotEscape() {
        for (action in listOf(MediaAction.ADD_TO_END, MediaAction.PLAY_NEXT)) {
            val done = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val notAdded = java.util.concurrent.atomic.AtomicInteger()
            media(writeFails = true).run(albumTarget(f.idB), action, done = { done += it }, notAdded = { notAdded.incrementAndGet() })
            f.await("failure said") { notAdded.get() > 0 }
            assertTrue("no \"Added: N\": $done", done.isEmpty())
        }
    }

    @Test
    fun anAlbumOfARefusedAccountReportsUnavailable() {
        f.refused += f.b.token
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError?>()
        media().run(albumTarget(f.idB, MediaRef(MediaRef.PROVIDER_YANDEX, "album", "77")), failed = { said += it })
        f.await("failed") { said.isNotEmpty() }
        assertEquals(ProviderError.Unavailable("refused by the service"), said.single())
        assertTrue(mediaCalls.isEmpty())
    }

    @Test
    fun theSecondJellyfinUsersAlbumIsAskedAsThatUser() {
        f.twoJellyfinUsers()
        val ref = MediaRef("jellyfin@${f.alex.serverId}", "album", "al")
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError?>()
        media().run(albumTarget(f.sam.id, ref), failed = { said += it })
        f.await("asked") { f.requests.isNotEmpty() && said.isNotEmpty() }
        assertTrue(f.requests.toString(), f.requests.all { it.contains("/Users/sam/") })

    }

    // endregion

    // region Row 24 and "Add to queue…": the account a new radio or queue starts on

    private fun switcher(mode: QueueSwitcherRequest, accounts: List<AccountId>) = QueueSwitcherUiState(
        queues = emptyList(), activeId = null, mode = mode,
        accounts = accounts.map { AccountTag(it.value, it.id, it.id.take(1), androidx.compose.ui.graphics.Color.Gray) }
    )

    @Test
    fun theRadioPickerPreselectsThePagesAccount() {
        val fromB = QueueSwitcherRequest.StartRadio.of(yandexTrack, f.idB)
        assertEquals(f.idB.value, defaultNewAccount(switcher(fromB, listOf(f.idA, f.idB)), fromB))
        val signedOut = QueueSwitcherRequest.StartRadio.of(yandexTrack, AccountId.yandex("999"))
        assertEquals(f.idA.value, defaultNewAccount(switcher(signedOut, listOf(f.idA, f.idB)), signedOut))
        f.twoJellyfinUsers()
        val fromJellyfin = QueueSwitcherRequest.StartRadio.of(yandexTrack, f.sam.id)
        assertEquals("a radio is Yandex's", f.idA.value, defaultNewAccount(switcher(fromJellyfin, listOf(f.idA, f.sam.id)), fromJellyfin))
    }

    @Test
    fun theRadioPickerOffersOnlyTheAccountsThatCanStartARadio() {
        f.twoJellyfinUsers()
        val plain = QueueSwitcherRequest.StartRadio.of(yandexTrack, f.alex.id)
        val mixed = switcher(plain, listOf(f.alex.id, f.idA, AccountId.local(), f.idB))
        assertEquals(listOf(f.idA.value, f.idB.value), mixed.radioAccounts.map { it.key })
        assertEquals("never a Jellyfin account put in front", f.idA.value, defaultNewAccount(mixed, plain))
        assertEquals("nobody to start it", null, defaultNewAccount(switcher(plain, listOf(f.alex.id, AccountId.local())), plain))
    }

    @Test
    fun thePlayersQualitySheetIsThePlayingAccounts() {
        f.twoJellyfinUsers()
        val tags = listOf(AccountTag(f.sam.id.value, "sam · Home", "s", androidx.compose.ui.graphics.Color.Gray))
        assertEquals(Triple(f.sam.id.value, "sam · Home", true), playerQualitySheet(f.sam.id, radio = false, tags = tags))
        assertEquals(Triple(f.idB.value, f.idB.id, false), playerQualitySheet(f.idB, radio = false, tags = tags))
        assertEquals(null, playerQualitySheet(f.idB, radio = true, tags = tags))
        assertEquals(null, playerQualitySheet(AccountId.local(), radio = false, tags = tags))
        assertEquals(null, playerQualitySheet(null, radio = false, tags = tags))
    }

    @Test
    fun addToQueueDefaultsANewQueueToThePagesAccount() {
        f.twoJellyfinUsers()
        val from = QueueSwitcherRequest.AddTo(listOf(jellyfinTrack), "x", f.sam.id)
        assertEquals(f.sam.id.value, defaultNewAccount(switcher(from, listOf(f.idA, f.alex.id, f.sam.id)), from))
        val offered = switcher(from, listOf(f.idA, f.alex.id, f.sam.id)).addAccounts.map { it.key }
        assertEquals("no other user of the server (D124)", listOf(f.sam.id.value), offered)
        val gone = QueueSwitcherRequest.AddTo(listOf(yandexTrack), "x", AccountId.yandex("999"))
        assertEquals("a signed-out account: the first that fits", f.idA.value, defaultNewAccount(switcher(gone, listOf(f.alex.id, f.idA)), gone))
    }

    // endregion

    // region A tap on a result or a History row; the hearts of each account

    private fun queueOf(account: AccountId) = org.tegro.yamp.data.queue.ActiveQueue(
        org.tegro.yamp.domain.queue.PlayQueue(1L, "Q", org.tegro.yamp.domain.queue.QueueKind.STATIC, account = account.value),
        emptyList(), emptyList(), -1
    )

    @Test
    fun aResultNoQueueCanTakeStartsInTheAccountThatFoundIt() {
        f.twoJellyfinUsers()
        val ref = jellyfinTrack.ref
        assertEquals(f.sam.id, ownAccountToPlay(ref, f.sam.id, null))
        assertEquals("a Yandex account's queue on a Jellyfin queue", f.idB, ownAccountToPlay(yandexTrack.ref, f.idB, queueOf(f.sam.id)))
        assertEquals("any Yandex account's queue takes a Yandex track (D57)", null, ownAccountToPlay(yandexTrack.ref, f.idB, queueOf(f.idA)))
        assertEquals("another user of the same server: refs alone never pick one", f.sam.id, ownAccountToPlay(ref, f.sam.id, queueOf(f.alex.id)))
        assertEquals(null, ownAccountToPlay(ref, f.sam.id, queueOf(f.sam.id)))
    }

    @Test
    fun anAlbumsMenuOffersNoPlayNextForAnotherUsersQueueOrAnOfflineMix() {
        f.twoJellyfinUsers()
        val ref = MediaRef("jellyfin@${f.alex.serverId}", "album", "a1")
        val target = MediaTarget.of(Album(ref, "Record", emptyList(), cover = null, year = null, trackCount = 1), "Album", f.sam.id)

        assertTrue(media(queueAccount = f.sam.id).fitsActiveQueue(target))
        assertFalse(media(queueAccount = f.alex.id).fitsActiveQueue(target))
        val mix = org.tegro.yamp.data.player.PlaybackController.OFFLINE_MIX_ORIGIN
        assertFalse(media(queueAccount = f.sam.id, origin = mix).fitsActiveQueue(target))
    }

    @Test
    fun aListHeadersAddToEndNeedsAQueueThatTakesEveryTrack() {
        f.twoJellyfinUsers()
        assertTrue("no queue: it is made", queueTakes(null, listOf(yandexTrack), f.idA))
        assertTrue(queueTakes(queueOf(f.idB), listOf(yandexTrack), f.idA))
        assertTrue(queueTakes(queueOf(f.sam.id), listOf(jellyfinTrack), f.sam.id))
        assertFalse(queueTakes(queueOf(f.sam.id), listOf(yandexTrack), f.idA))
        assertFalse(
            queueTakes(queueOf(f.idA), listOf(yandexTrack, jellyfinTrack), f.idA)
        )
        assertFalse(
            "another user of the same server (D124)", queueTakes(queueOf(f.alex.id), listOf(jellyfinTrack), f.sam.id))
    }

    @Test
    fun aHistoryRowStandsForItsAccountWhileThatIsSignedInElseForOneThatCanTakeTheTrack() {
        f.twoJellyfinUsers()
        val standIn = f.accountContext::standInFor
        assertEquals("the recorded one", f.idB, standIn(yandexTrack.ref, f.idB))
        assertEquals(f.sam.id, standIn(jellyfinTrack.ref, f.sam.id))
        assertEquals("signed out: the last used Yandex account", f.idA, standIn(yandexTrack.ref, AccountId.yandex("999")))
        assertEquals("none recorded", f.idA, standIn(yandexTrack.ref, null))
        assertEquals("a Jellyfin track: its server's first user", f.alex.id, standIn(jellyfinTrack.ref, null))
        assertEquals("a recorded account that cannot hold the track", f.alex.id, standIn(jellyfinTrack.ref, f.idB))
        assertEquals("its server signed out", null, standIn(TrackRef.of("jellyfin@gone", "t1"), null))
        // The History page's own row builder, from what the history stored
        val track = f.track("5")
        val item = org.tegro.yamp.data.history.HistoryItem(
            org.tegro.yamp.data.history.HistoryEntity(id = 1, ref = track.ref.value, trackId = "5", title = "Song", artist = "Band", startedAt = 0, account = f.idB.value),
            track
        )
        assertEquals(f.idB, historyRowOf(item, standIn).account)
    }

    @Test
    fun rowsShowTheirAccountsHeartsNeverAnothers() {
        val byAccount = mapOf(f.idA.value to setOf("1"), f.idB.value to setOf("2"))
        assertEquals(setOf("2"), likedIdsIn(f.idB, byAccount))
        assertEquals("not read yet: no hearts, never another account's", emptySet<String>(), likedIdsIn(AccountId.yandex("999"), byAccount))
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
