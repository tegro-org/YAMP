package org.tegro.yamp.presentation.catalog

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.folders.FolderPins
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.local.FileSourceFs
import org.tegro.yamp.data.provider.local.LocalAccountStore
import org.tegro.yamp.data.provider.local.LocalLabels
import org.tegro.yamp.data.provider.local.LocalLibrary
import org.tegro.yamp.data.provider.local.LocalProvider
import org.tegro.yamp.data.provider.local.LocalStreamResolver
import org.tegro.yamp.data.provider.local.SourceFs
import org.tegro.yamp.data.provider.local.VolumeState
import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.data.provider.local.db.SourceEntity
import org.tegro.yamp.data.provider.local.scan.LocalScanStatus
import org.tegro.yamp.data.provider.local.scan.LocalScanner
import org.tegro.yamp.data.provider.local.scan.TagRead
import org.tegro.yamp.data.provider.local.scan.TagReader
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.presentation.likes.FakeCatalogDownloads
import org.tegro.yamp.presentation.likes.RecordingCatalogPlayer
import org.tegro.yamp.provider.local.TrackTags
import java.io.File

/**
 * This device's Albums page over a real index and the real favourites in `local.db` (5b step 6a): the favourites first, then the rest,
 * each by name, no paging, and a heart from anywhere moves the album at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalBrowseGroupsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("localgroups")
    private lateinit var db: LocalDatabase
    private lateinit var provider: LocalProvider
    private lateinit var registry: ProviderRegistry

    @Before
    fun setUp() {
        runBlocking {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            f.clean()
            db = Room.inMemoryDatabaseBuilder(context, LocalDatabase::class.java).allowMainThreadQueries().build()
            val root = tmp.newFolder(VOLUME)
            val tags = mutableMapOf<String, TrackTags>()
            for ((i, album) in listOf("Gamma", "Alpha", "Delta", "Beta", "Epsilon").withIndex()) {
                val rel = "Music/$album/01.mp3"
                File(root, rel).apply { parentFile!!.mkdirs(); writeText("$rel$i") }
                tags[rel] = TrackTags("$album 1", "Band $album", "Band $album", album, trackNo = 1)
            }
            db.sources().insert(SourceEntity(volumeId = VOLUME, rootRel = "Music", treeUri = null, addedAt = 1))
            val volumes = object : VolumeState {
                override fun isMounted(volumeId: String) = true
                override fun label(volumeId: String): String? = null
            }
            val reader = object : TagReader {
                override fun read(fs: SourceFs, relPath: String): TagRead = TagRead.Ok(tags[relPath] ?: TrackTags(), 1000, embeddedArt = false, "mp3")
            }
            val fsFor: (SourceEntity) -> SourceFs? = { FileSourceFs(root) }
            LocalScanner(db, volumes, fsFor, reader, LocalScanStatus()).scanAll()
            val library = LocalLibrary(db)
            provider = LocalProvider(library, volumes, LocalStreamResolver(library, volumes, fsFor), { LocalLabels("Unknown artist", "Phone") })
            val present = context.getSharedPreferences("localgroups_present", Context.MODE_PRIVATE)
            val store = LocalAccountStore({ present }, { "This device" }).apply { set(true) }
            registry = ProviderRegistry(
                f.auth, org.tegro.yamp.data.provider.yandex.YandexStreamResolver.Factory(TwoAccountsFixture.NoLinks, dispatchers) { null },
                f.library, f.playlists,
                org.tegro.yamp.data.provider.yandex.repository.SearchRepository(f.clients), f.catalog, f.jellyfin, f.jellyfinClients,
                org.tegro.yamp.data.provider.jellyfin.cache.JellyfinDatabases(context),
                org.tegro.yamp.data.player.SoundMode(kotlinx.coroutines.flow.flowOf(false), {}, { true }),
                local = provider, localAccount = store
            )
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            Dispatchers.resetMain()
            db.close()
            f.clean()
        }
    }

    private val dispatchers = object : org.tegro.yamp.di.DispatcherProvider {
        override val main get() = Dispatchers.Unconfined
        override val io get() = Dispatchers.Unconfined
        override val default get() = Dispatchers.Unconfined
    }

    private fun catalog() = CatalogViewModel(
        f.catalog, RecordingCatalogPlayer(mutableListOf()), PlayRequests(), registry, f.jellyfin,
        FolderPins { context.getSharedPreferences("localgroups_pins", Context.MODE_PRIVATE) },
        FakeCatalogDownloads(), MutableStateFlow(true), MutableStateFlow(emptySet()), SavedStateHandle()
    )

    private fun CatalogViewModel.titles() = stack.value.last().browse?.items?.map { (it as BrowseItem.OfAlbum).album.title }

    private fun favourite(title: String, on: Boolean) = runBlocking {
        val album = (provider.browse.albums(null) as org.tegro.yamp.domain.provider.Outcome.Ok).value.items.first { it.title == title }
        provider.favorites.set(album.ref, FavKind.ALBUM, on)
    }

    @Test
    fun theDevicesFavouritesNeverOfferACloudDownload() {
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.FAVOURITES, "Favourites", AccountId.local()))
        f.await("local favourites") { vm.stack.value.last().tracks != null }
        org.junit.Assert.assertNull(vm.stack.value.last().download)
    }

    @Test
    fun theDevicesAlbumsListTheFavouritesFirstThenTheRestByNameAndFollowTheHearts() {
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.ALBUMS, "Albums", AccountId.local()))
        f.await("the page") { vm.titles() != null }
        assertEquals("no favourites yet: the plain list, by name", listOf("Alpha", "Beta", "Delta", "Epsilon", "Gamma"), vm.titles())
        assertNull(vm.stack.value.last().browse!!.groups)

        favourite("Gamma", true)
        favourite("Beta", true)
        f.await("the groups") { vm.stack.value.last().browse!!.groups != null }
        f.await("both") { vm.stack.value.last().browse!!.groups!!.favourites == 2 }
        assertEquals(listOf("Beta", "Gamma", "Alpha", "Delta", "Epsilon"), vm.titles())
        assertEquals(BrowseGroups(favourites = 2, all = 3), vm.stack.value.last().browse!!.groups)

        favourite("Beta", false)
        f.await("Beta is back in All") { vm.stack.value.last().browse!!.groups?.favourites == 1 }
        assertEquals(listOf("Gamma", "Alpha", "Beta", "Delta", "Epsilon"), vm.titles())

        favourite("Gamma", false)
        f.await("no groups") { vm.stack.value.last().browse!!.groups == null }
        assertEquals(listOf("Alpha", "Beta", "Delta", "Epsilon", "Gamma"), vm.titles())
    }

    /**
     * 5b step 8: the heart on a row of the «Favourites» group is the app's own path (`ProviderItemHearts` -> `TrackReactions.toggleFavourite`
     * -> This device's favourites): a tap removes the favourite, and the page moves the album to «All».
     */
    @Test
    fun theHeartOfAFavouriteRowRemovesItThroughTheAppsPathAndTheAlbumMovesToAll() {
        val reactions = org.tegro.yamp.data.player.TrackReactions(
            f.library, org.tegro.yamp.data.repository.RadioRepository(context), MutableStateFlow(org.tegro.yamp.data.player.LinkState.NONE),
            object : org.tegro.yamp.data.player.DislikeQueue {
                override fun onTrackDisliked(trackId: String) = org.tegro.yamp.data.player.DislikeUndo(trackId)
                override fun undoDislike(undo: org.tegro.yamp.data.player.DislikeUndo) = Unit
            },
            object : org.tegro.yamp.data.player.ReactionDownloads {
                override suspend fun remove(trackId: String, by: AccountId?) = Unit
                override suspend fun download(trackId: String, account: AccountId?) = Unit
            },
            { registry.provider(it)?.favorites }
        )
        val hearts = org.tegro.yamp.data.favourites.ProviderItemHearts(
            { registry.provider(it)?.favorites }, { account, item, kind -> reactions.toggleFavourite(item, kind, account) },
            { account, item, kind -> reactions.setFavourite(item, kind, account, on = false) }
        )
        val vm = catalog()
        vm.open(CatalogPage.Browse(BrowseKind.ALBUMS, "Albums", AccountId.local()))
        f.await("the page") { vm.titles() != null }
        favourite("Gamma", true)
        f.await("the group") { vm.stack.value.last().browse!!.groups?.favourites == 1 }
        assertEquals(listOf("Gamma", "Alpha", "Beta", "Delta", "Epsilon"), vm.titles())

        val gamma = vm.stack.value.last().browse!!.items.first()
        val tap = favouriteHeartAction(gamma, AccountId.local(), hearts)
        org.junit.Assert.assertNotNull("This device can favourite albums: the row has its heart", tap)
        tap!!.invoke()

        f.await("Gamma is back in All") { vm.stack.value.last().browse!!.groups == null }
        assertEquals(listOf("Alpha", "Beta", "Delta", "Epsilon", "Gamma"), vm.titles())
        assertEquals("the favourite is gone from the device's own set", emptySet<Any>(), runBlocking { provider.favorites.favouriteIds(FavKind.ALBUM).first() })
    }

    private companion object {
        const val VOLUME = "6917-1912"
    }
}
