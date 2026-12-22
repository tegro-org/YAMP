package org.tegro.yamp.presentation.catalog

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tegro.yamp.data.account.AccountOrderStore
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import org.tegro.yamp.data.provider.local.LocalOverview
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.main.accountLikes

/**
 * Phase 11 step 5b, the Library root's sections: every section's counts and its Play / Shuffle come from its OWN account — two
 * Yandex accounts (the fixture's Anna and Boris, each with its own liked list on the fake service) and no "account in context".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LibrarySectionsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("libsec")

    private class Played(val account: AccountId, val ids: List<String>, val source: PlaylistSource)

    private val played = mutableListOf<Played>()

    @Before
    fun clean() = runBlocking {
        f.clean()
        f.liked["301"] = listOf("1")
        f.liked["302"] = listOf("2", "3", "4")
    }

    @After
    fun after() = runBlocking {
        f.clean()
        context.getSharedPreferences("libsec_order", Context.MODE_PRIVATE).edit().clear().commit()
        Unit
    }

    private fun viewModel(): JellyfinLibraryViewModel = JellyfinLibraryViewModel(
        f.jellyfin, f.registry::provider, f.auth,
        TrackDownloadManager(context, HttpOnlyClients(OkHttpClient())),
        PlayRequests(),
        SignedInAccounts(f.auth, f.jellyfin, AccountOrderStore { context.getSharedPreferences("libsec_order", Context.MODE_PRIVATE) }),
        MutableStateFlow(LocalOverview()),
        { account -> yandexLikesRead(account, f.library) },
        { account, tracks, source -> played += Played(account, tracks.map { it.ref.id }, source) }
    )

    private fun settle(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + SETTLE_MS
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MS)
        }
        assertTrue("timed out waiting for $what", done())
    }

    private fun JellyfinLibraryViewModel.section(account: AccountId) = sections.value.single { it.account == account }

    @Test
    fun theViewModelStartsWithOneSectionPerAccountAndNoPlaceholder() {
        val vm = viewModel()
        // Before any collect or answer: the accounts are there, none of them is a stand-in
        assertEquals(listOf(f.idA, f.idB), vm.sections.value.map { it.account })
        assertTrue(vm.sections.value.none { it.account.value == "yandex:" })
        assertEquals(listOf("Anna", "Boris"), vm.sections.value.map { it.name })
    }

    @Test
    fun everySectionCountsItsOwnLikedListAndNoOneElses() = runBlocking {
        f.synced()
        val vm = viewModel()
        settle("both lists counted") {
            vm.section(f.idA).counts[LibraryRow.LIKED] == 1 && vm.section(f.idB).counts[LibraryRow.LIKED] == 3
        }
        assertTrue(vm.section(f.idA).hasMusicToPlay)
        assertTrue(vm.section(f.idB).hasMusicToPlay)
    }

    @Test
    fun aListNeverReadShowsNoCountInsteadOfZero() = runBlocking {
        val vm = viewModel()
        settle("the refresh finished") { !vm.refreshing.value && vm.section(f.idA).counts.containsKey(LibraryRow.PLAYLISTS) }
        assertNull("Anna's likes were never read: not 0", vm.section(f.idA).counts[LibraryRow.LIKED])
        assertNull(vm.section(f.idA).counts[LibraryRow.DOWNLOADED])
        assertNull(vm.section(f.idB).counts[LibraryRow.LIKED])
        assertFalse("nothing is known to play yet", vm.section(f.idA).hasMusicToPlay)

        // Boris's first sync turns "not known" into his count; Anna's stays unknown
        f.library.syncLikes(f.idB)
        settle("Boris's likes counted") { vm.section(f.idB).counts[LibraryRow.LIKED] == 3 }
        assertNull(vm.section(f.idA).counts[LibraryRow.LIKED])
        assertTrue(vm.section(f.idB).hasMusicToPlay)
        assertFalse(vm.section(f.idA).hasMusicToPlay)
    }

    /** An empty list is a zero only once it is known to be empty: here Anna's saved copy (revision 5) of an earlier run says so. */
    @Test
    fun aSavedEmptyListIsAZeroNotUnknownAndNothingToPlay() = runBlocking {
        f.cache.saveLikesRevision(f.idA.value, 5)
        val vm = viewModel()
        settle("Anna's empty list counted") { vm.section(f.idA).counts[LibraryRow.LIKED] == 0 }
        assertEquals(0, vm.section(f.idA).counts[LibraryRow.DOWNLOADED])
        assertFalse("known to be empty: nothing to play", vm.section(f.idA).hasMusicToPlay)
        assertNull("Boris's list was never read", vm.section(f.idB).counts[LibraryRow.LIKED])
    }

    @Test
    fun aSectionsPlayStartsItsOwnListInItsOwnAccountLabelledAsTheLibrary() = runBlocking {
        f.synced()
        val vm = viewModel()
        settle("both lists counted") {
            vm.section(f.idA).counts[LibraryRow.LIKED] == 1 && vm.section(f.idB).counts[LibraryRow.LIKED] == 3
        }

        vm.playFavourites(f.idB, shuffle = false)
        settle("Boris's list started") { played.size == 1 }
        assertEquals(f.idB, played[0].account)
        assertEquals("Boris's own list, in its order", listOf("2", "3", "4"), played[0].ids)
        assertEquals(PlaylistSource.LIBRARY, played[0].source)

        vm.playFavourites(f.idA, shuffle = true)
        settle("Anna's list started") { played.size == 2 }
        assertEquals(f.idA, played[1].account)
        assertEquals("Anna's own list, not Boris's", listOf("1"), played[1].ids)
        assertEquals(PlaylistSource.LIBRARY, played[1].source)
    }

    @Test
    fun aSectionWithNothingLikedStartsNothing() = runBlocking {
        f.cache.saveLikesRevision(f.idA.value, 5)
        val vm = viewModel()
        settle("Anna's empty list counted") { vm.section(f.idA).counts[LibraryRow.LIKED] == 0 }

        vm.playFavourites(f.idA, shuffle = false)
        repeat(10) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(POLL_MS) }
        assertTrue(played.isEmpty())
    }

    @Test
    fun theAccountsLikedViewIsItsOwnListAndSyncState() = runBlocking {
        f.synced()
        val anna = accountLikes(f.library, f.idA).first { !it.syncing && it.tracks.isNotEmpty() }
        val boris = accountLikes(f.library, f.idB).first { !it.syncing && it.tracks.isNotEmpty() }
        assertEquals(listOf("1"), anna.tracks.map { it.ref.id })
        assertEquals(listOf("2", "3", "4"), boris.tracks.map { it.ref.id })
        assertFalse(anna.failed)
    }

    // region Pure rules

    private fun libraryOf(provider: AccountId, counts: Map<LibraryRow, Int> = emptyMap(), local: LocalOverview? = null) =
        AccountLibrary(provider, "name", "service", counts, local = local)

    @Test
    fun aSectionHasMusicToPlayOnlyWhenItsLikedCountIsKnownToBeSome() {
        val yandex = AccountId.yandex("1")
        val jellyfin = AccountId.jellyfin("srv", "u")
        assertFalse("not known yet", libraryOf(yandex).hasMusicToPlay)
        assertFalse("known empty", libraryOf(yandex, mapOf(LibraryRow.LIKED to 0)).hasMusicToPlay)
        assertTrue(libraryOf(yandex, mapOf(LibraryRow.LIKED to 4)).hasMusicToPlay)
        assertFalse("a Jellyfin account with no favourites", libraryOf(jellyfin, mapOf(LibraryRow.LIKED to 0, LibraryRow.ALBUMS to 40)).hasMusicToPlay)
        assertTrue(libraryOf(jellyfin, mapOf(LibraryRow.LIKED to 2)).hasMusicToPlay)
    }

    @Test
    fun thisDevicePlaysItsFavouritesElseAllItsFilesAndIsDimmedOnlyWithNoFiles() {
        val device = AccountId.local()
        assertFalse("no favourites, no files", libraryOf(device, mapOf(LibraryRow.ALBUMS to 0), LocalOverview(tracks = 0)).hasMusicToPlay)
        assertFalse("not scanned yet", libraryOf(device).hasMusicToPlay)
        assertTrue("files, no favourites", libraryOf(device, mapOf(LibraryRow.ALBUMS to 9), LocalOverview(tracks = 120)).hasMusicToPlay)
        assertTrue("favourites", libraryOf(device, mapOf(LibraryRow.LIKED to 3), LocalOverview(tracks = 0)).hasMusicToPlay)
    }

    @Test
    fun theSectionsFollowTheAccountOrder() {
        val anna = AccountLibrary(AccountId.yandex("1"), "Anna", "Yandex")
        val boris = AccountLibrary(AccountId.yandex("2"), "Boris", "Yandex")
        val home = AccountLibrary(AccountId.jellyfin("srv", "u"), "Home", "Jellyfin")
        val sections = librarySections(
            yandex = listOf(anna, boris), jellyfin = listOf(home),
            order = listOf(home.account.value, boris.account.value, anna.account.value)
        )
        assertEquals(listOf(home, boris, anna).map { it.account }, sections.map { it.account })
    }

    // endregion

    private companion object {
        const val SETTLE_MS = 8_000L
        const val POLL_MS = 20L
    }
}
