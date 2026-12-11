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
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.presentation.catalog.BrowseKind
import org.tegro.yamp.presentation.catalog.CatalogPage
import org.tegro.yamp.presentation.catalog.CatalogViewModel
import org.tegro.yamp.presentation.main.likedIdsIn

/**
 * docs/favourites.md §7, step 2: the hearts of a catalogue page follow the page's account's provider capability
 * (`Favorites.can(TRACK)`) — a Jellyfin account whose provider takes track favourites gets them on its Favourites /
 * Downloaded pages, one that has none (or an old server's) does not — and a row's liked ids are its own account's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HeartsByCapabilityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("hearts")
    private val plusMissing = MutableStateFlow<Set<String>>(emptySet())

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

    private class Fav(override val supports: Set<FavKind>) : Favorites {
        override val likedIds = MutableStateFlow(emptySet<TrackRef>())
        override val likedTracks = MutableStateFlow(emptyList<Track>())
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): Outcome<Boolean> = Outcome.Ok(false)
        override suspend fun set(track: Track, liked: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
    }

    private class Provider(override val account: AccountId, override val favorites: Favorites?) : MusicProvider {
        override val streams = object : StreamResolver {
            override fun cached(track: TrackRef): ResolvedStream? = null
            override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
            override fun invalidate(track: TrackRef) = Unit
        }
        override val library = object : Library {
            override suspend fun likedTracks() = Outcome.Ok(emptyList<Track>())
            override suspend fun playlists() = Outcome.Ok(emptyList<org.tegro.yamp.domain.media.Playlist>())
            override suspend fun playlistTracks(playlist: MediaRef) = Outcome.Ok(emptyList<Track>())
        }
    }

    /** The registry's provider of [account] is [provider] (the registry builds only the real ones itself). */
    @Suppress("UNCHECKED_CAST")
    private fun serve(account: AccountId, provider: MusicProvider) {
        val field = ProviderRegistry::class.java.getDeclaredField("providers").apply { isAccessible = true }
        (field.get(f.registry) as MutableMap<String, MusicProvider>)[account.value] = provider
    }

    private fun catalog() = CatalogViewModel(
        f.catalog, RecordingCatalogPlayer(mutableListOf()), PlayRequests(), f.registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("hearts_pins", Context.MODE_PRIVATE) },
        FakeCatalogDownloads(), f.accountContext, MutableStateFlow(true), plusMissing, SavedStateHandle()
    )

    private fun heartsOn(kind: BrowseKind, account: AccountId, favorites: Favorites?): Boolean {
        serve(account, Provider(account, favorites))
        val vm = catalog()
        vm.open(CatalogPage.Browse(kind, kind.name, account))
        return vm.stack.value.last().hearts
    }

    @Test
    fun aJellyfinPageHasHeartsWhenItsProviderTakesTrackFavourites() {
        f.jellyfin.add(f.alex)
        assertTrue(heartsOn(BrowseKind.FAVOURITES, f.alex.id, Fav(setOf(FavKind.TRACK))))
        assertTrue(heartsOn(BrowseKind.DOWNLOADED, f.alex.id, Fav(setOf(FavKind.TRACK, FavKind.ALBUM))))
    }

    @Test
    fun noHeartsWithoutFavouritesOrWithoutTheTrackKind() {
        f.jellyfin.add(f.alex)
        assertFalse("no favourites at all", heartsOn(BrowseKind.FAVOURITES, f.alex.id, null))
        assertFalse("an old server: favourites that cannot take tracks", heartsOn(BrowseKind.FAVOURITES, f.alex.id, Fav(emptySet())))
        assertFalse("albums only", heartsOn(BrowseKind.DOWNLOADED, f.alex.id, Fav(setOf(FavKind.ALBUM))))
    }

    @Test
    fun aYandexAccountKeepsItsHearts() = runBlocking {
        f.synced()
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.FAVOURITES, "Liked", f.idB))
        assertTrue(vm.stack.value.last().hearts)
    }

    @Test
    fun anotherProvidersRowsShowTheirOwnAccountsHeartsNeverTheContexts() {
        val byAccount = mapOf(f.idA.value to setOf("1"), f.alex.id.value to setOf("jf-1"))
        assertEquals(setOf("jf-1"), likedIdsIn(f.alex.id, byAccount, setOf("1")))
        assertEquals("not read yet: none, not the context's", emptySet<String>(), likedIdsIn(AccountId.local(), byAccount, setOf("1")))
        assertEquals(setOf("1"), likedIdsIn(f.idA, byAccount, emptySet()))
        assertEquals(setOf("1"), likedIdsIn(null, byAccount, setOf("1")))
    }
}
