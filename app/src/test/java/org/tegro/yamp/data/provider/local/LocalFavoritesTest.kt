package org.tegro.yamp.data.provider.local

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.favourites.ProviderItemHearts
import org.tegro.yamp.data.favourites.ProviderTrackHearts
import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.data.provider.local.db.MoveEntity
import org.tegro.yamp.data.provider.local.db.SourceEntity
import org.tegro.yamp.data.provider.local.scan.LocalScanStatus
import org.tegro.yamp.data.provider.local.scan.LocalScanner
import org.tegro.yamp.data.provider.local.scan.TagRead
import org.tegro.yamp.data.provider.local.scan.TagReader
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.local.AlbumGrouping
import org.tegro.yamp.provider.local.LocalRefs
import org.tegro.yamp.provider.local.TrackTags
import java.io.File

/**
 * Favourites of "This device" (docs/favourites.md §6) over a real index scanned from a temporary tree: the four kinds written into
 * `local.db`, idempotent, live, kept through a rescan and a folder move, hidden (never deleted) when the item is gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalFavoritesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private lateinit var db: LocalDatabase
    private val roots = mutableMapOf<String, File>()
    private val volumes = Volumes()
    private val tags = mutableMapOf<String, TrackTags>()
    private lateinit var library: LocalLibrary
    private lateinit var provider: LocalProvider
    private lateinit var favs: Favorites
    private lateinit var scanner: LocalScanner
    private var clock = 1_000L

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, LocalDatabase::class.java).allowMainThreadQueries().build()
        roots[SD] = tmp.newFolder(SD)
        roots[LocalVolume.PRIMARY] = tmp.newFolder(LocalVolume.PRIMARY)
        // A tagged album (a stable `tag|` key), a folder album without an album artist (a `dir|` key) and a loose file
        for (n in 1..2) write(SD, "Music/Hollow Pines/Copper Sky/0$n.mp3", TrackTags("Sky $n", "Hollow Pines", "Hollow Pines", "Copper Sky", trackNo = n))
        for (n in 1..2) write(SD, "Music/Mix/0$n.mp3", TrackTags("Mix $n", "Third Band", null, "Mix", trackNo = n))
        write(LocalVolume.PRIMARY, "Music/Ёлка.mp3", TrackTags(title = "Ёлка", artist = "Северный Ветер"))
        db.sources().insert(SourceEntity(volumeId = SD, rootRel = "Music", treeUri = null, addedAt = 1))
        db.sources().insert(SourceEntity(volumeId = LocalVolume.PRIMARY, rootRel = "Music", treeUri = null, addedAt = 2))
        val fsFor: (SourceEntity) -> SourceFs? = { source -> roots[source.volumeId]?.let(::FileSourceFs) }
        scanner = LocalScanner(db, volumes, fsFor, Reader(), LocalScanStatus())
        scanner.scanAll()
        library = LocalLibrary(db)
        provider = LocalProvider(library, volumes, LocalStreamResolver(library, volumes, fsFor), { LocalLabels("Unknown artist", "Phone") })
        favs = provider.favorites
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun theDeviceCanFavouriteEveryKindWithNothingToWaitFor() = runBlocking {
        assertEquals(FavKind.entries.toSet(), favs.supports)
        assertTrue(FavKind.entries.all(favs::can))
        assertEquals(null, favs.unavailableReason)
        assertTrue("nothing to read from a service", favs.isLoaded())
        assertEquals(Outcome.Ok(false), favs.refresh(0))
        FavKind.entries.forEach { assertEquals(emptySet<MediaRef>(), favs.favouriteIds(it).first()) }
        FavKind.entries.forEach { assertEquals(Outcome.Ok(emptyList<MediaRef>()), favs.favourites(it)) }
    }

    @Test
    fun aTrackHeartWritesOnceClearsAndNeverMakesAFavouriteOfAForeignRef() = runBlocking {
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        assertEquals(Outcome.Ok(Unit), favs.set(a, true))
        assertEquals("idempotent", Outcome.Ok(Unit), favs.set(a.ref.ref, FavKind.TRACK, true))
        assertEquals(listOf(a.ref.value), db.favourites().tracks().map { it.ref })
        assertEquals(setOf(a.ref), favs.likedIds.first())
        assertEquals(setOf(a.ref.ref), favs.favouriteIds(FavKind.TRACK).first())
        assertEquals(listOf(a.title), favs.likedTracks.first().map { it.title })
        assertEquals(listOf(a.title), provider.library.likedTracks().getOrNull()!!.map { it.title })
        assertEquals(Outcome.Ok(listOf(a.ref.ref)), favs.favourites(FavKind.TRACK))

        assertEquals(Outcome.Ok(Unit), favs.set(a, false))
        assertEquals("clearing what is not there", Outcome.Ok(Unit), favs.set(a, false))
        assertEquals(emptyList<Any>(), db.favourites().tracks())
        assertEquals(emptySet<TrackRef>(), favs.likedIds.first())

        val foreign = Track(TrackRef.yandex("123"), "Y", emptyList(), null, null, null, explicit = false)
        assertEquals(Outcome.Err(ProviderError.NotFound), favs.set(foreign, true))
        assertEquals(emptyList<Any>(), db.favourites().tracks())
    }

    @Test
    fun theNewestFavouriteTrackComesFirstOnThePage() = runBlocking {
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        val b = trackOf(SD, "Music/Hollow Pines/Copper Sky/02.mp3")
        db.favourites().insert(org.tegro.yamp.data.provider.local.db.FavouriteEntity(a.ref.value, 1))
        favs.set(b, true)
        assertEquals(listOf(b.ref.ref, a.ref.ref), (favs.favourites(FavKind.TRACK) as Outcome.Ok).value)
        assertEquals(listOf(b.title, a.title), provider.library.likedTracks().getOrNull()!!.map { it.title })
    }

    @Test
    fun aNewTrackFavouriteStoresTheCurrentRefAndAMovedFilesOldRefIsTheSameTrack() = runBlocking {
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        val old = LocalRefs.track(SD, "Music/Old/01.mp3")
        db.index().upsertMove(MoveEntity(old.value, a.ref.value, 0))
        indexChanged()
        assertEquals(Outcome.Ok(Unit), favs.set(old, FavKind.TRACK, true))
        assertEquals("the current ref, not the alias", listOf(a.ref.value), db.favourites().tracks().map { it.ref })
        assertEquals("already a favourite by either name", Outcome.Ok(Unit), favs.set(a.ref.ref, FavKind.TRACK, true))
        assertEquals(1, db.favourites().tracks().size)
        assertEquals(Outcome.Ok(Unit), favs.set(old, FavKind.TRACK, false))
        assertEquals(emptyList<Any>(), db.favourites().tracks())

        // A row kept from before the move is read through the alias, and a clear by the new ref removes it
        db.favourites().insert(org.tegro.yamp.data.provider.local.db.FavouriteEntity(old.value, 5))
        assertEquals(setOf(a.ref.ref), favs.favouriteIds(FavKind.TRACK).first())
        assertEquals(Outcome.Ok(Unit), favs.set(a.ref.ref, FavKind.TRACK, false))
        assertEquals(emptyList<Any>(), db.favourites().tracks())
    }

    @Test
    fun anAlbumHeartIsOneRowKeyedByTheAlbumAndAHeartOnAnAlbumNotInTheIndexIsNotFound() = runBlocking {
        val sky = albumOf("Copper Sky")
        assertEquals(Outcome.Ok(Unit), favs.set(sky.ref, FavKind.ALBUM, true))
        assertEquals(Outcome.Ok(Unit), favs.set(sky.ref, FavKind.ALBUM, true))
        val row = db.favourites().albums().single()
        assertEquals("Copper Sky", row.title)
        assertEquals("Hollow Pines", row.albumArtist)
        assertEquals("tag", row.albumKey.substringBefore('\u0000'))
        assertEquals(setOf(sky.ref), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(Outcome.Ok(listOf(sky.ref)), favs.favourites(FavKind.ALBUM))
        assertEquals("other kinds are apart", emptySet<MediaRef>(), favs.favouriteIds(FavKind.ARTIST).first())

        assertEquals(Outcome.Ok(Unit), favs.set(sky.ref, FavKind.ALBUM, false))
        assertEquals(Outcome.Ok(Unit), favs.set(sky.ref, FavKind.ALBUM, false))
        assertEquals(emptyList<Any>(), db.favourites().albums())
        assertEquals(Outcome.Err(ProviderError.NotFound), favs.set(LocalRefs.album("nope"), FavKind.ALBUM, true))
        assertEquals(emptyList<Any>(), db.favourites().albums())
    }

    @Test
    fun anArtistIsStoredByItsNormalisedNameAndFoundWhateverTheSpelling() = runBlocking {
        val artist = provider.browse.artists(null).getOrNull()!!.items.first { it.name == "Северный Ветер" }
        assertEquals(Outcome.Ok(Unit), favs.set(artist.ref, FavKind.ARTIST, true))
        assertEquals(Outcome.Ok(Unit), favs.set(artist.ref, FavKind.ARTIST, true))
        val row = db.favourites().artists().single()
        assertEquals(AlbumGrouping.normalize("СЕВЕРНЫЙ  ВЕТЕР"), row.nameKey)
        assertEquals("северный ветер", row.nameKey)
        assertEquals("Северный Ветер", row.displayName)
        assertEquals("the ref is the hash of that name", artist.ref, LocalRefs.artist(row.nameKey))
        assertEquals(setOf(artist.ref), favs.favouriteIds(FavKind.ARTIST).first())
        assertEquals(Outcome.Err(ProviderError.NotFound), favs.set(LocalRefs.artist("Nobody"), FavKind.ARTIST, true))

        assertEquals(Outcome.Ok(Unit), favs.set(artist.ref, FavKind.ARTIST, false))
        assertEquals(emptyList<Any>(), db.favourites().artists())
    }

    @Test
    fun aPlaylistHeartIsAFlagOnItsRowThatEditsAndRenamesKeep() = runBlocking {
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        val b = trackOf(SD, "Music/Hollow Pines/Copper Sky/02.mp3")
        val edit = provider.playlistEdit
        val road = (edit.create("Road", listOf(a, b)) as Outcome.Ok).value
        val home = (edit.create("Home", listOf(a)) as Outcome.Ok).value
        assertEquals(Outcome.Ok(Unit), favs.set(road.ref, FavKind.PLAYLIST, true))
        assertEquals("idempotent: the time of the favourite stays", Outcome.Ok(Unit), favs.set(road.ref, FavKind.PLAYLIST, true))
        val at = db.playlists().playlist(LocalRefs.playlistId(road.ref)!!)!!.favouritedAt
        assertTrue(at != null)
        assertEquals(setOf(road.ref), favs.favouriteIds(FavKind.PLAYLIST).first())

        assertEquals(Outcome.Ok(Unit), edit.rename(road.ref, "Trip"))
        assertEquals(Outcome.Ok(1), edit.add(road.ref, listOf(trackOf(LocalVolume.PRIMARY, "Music/Ёлка.mp3"))))
        assertEquals(Outcome.Ok(Unit), edit.move(road.ref, PlaylistSlot(0, a.ref.ref), 1))
        assertEquals(Outcome.Ok(Unit), edit.remove(road.ref, listOf(PlaylistSlot(0, b.ref.ref))))
        val kept = db.playlists().playlist(LocalRefs.playlistId(road.ref)!!)!!
        assertTrue("still a favourite after every edit", kept.favourite)
        assertEquals(at, kept.favouritedAt)
        assertEquals("Trip", kept.title)
        assertEquals(setOf(road.ref), favs.favouriteIds(FavKind.PLAYLIST).first())
        assertFalse(db.playlists().playlist(LocalRefs.playlistId(home.ref)!!)!!.favourite)

        // The heart is not an edit
        val before = db.playlists().playlist(LocalRefs.playlistId(home.ref)!!)!!.updatedAt
        assertEquals(Outcome.Ok(Unit), favs.set(home.ref, FavKind.PLAYLIST, true))
        assertEquals(before, db.playlists().playlist(LocalRefs.playlistId(home.ref)!!)!!.updatedAt)
        assertEquals("newest favourite first", Outcome.Ok(listOf(home.ref, road.ref)), favs.favourites(FavKind.PLAYLIST))

        assertEquals(Outcome.Ok(Unit), favs.set(road.ref, FavKind.PLAYLIST, false))
        assertEquals(Outcome.Ok(Unit), favs.set(road.ref, FavKind.PLAYLIST, false))
        assertEquals(setOf(home.ref), favs.favouriteIds(FavKind.PLAYLIST).first())
        assertEquals(null, db.playlists().playlist(LocalRefs.playlistId(road.ref)!!)!!.favouritedAt)
        assertEquals(Outcome.Ok(Unit), edit.delete(home.ref))
        assertEquals("a deleted playlist is no favourite", emptySet<MediaRef>(), favs.favouriteIds(FavKind.PLAYLIST).first())
        assertEquals(Outcome.Err(ProviderError.NotFound), favs.set(home.ref, FavKind.PLAYLIST, true))
        assertEquals(Outcome.Err(ProviderError.NotFound), favs.set(LocalRefs.album("x"), FavKind.PLAYLIST, true))
    }

    @Test
    fun theSetsAreLiveAndOnlyEmitWhenTheyChange() = runBlocking {
        val sky = albumOf("Copper Sky")
        val seen = java.util.concurrent.CopyOnWriteArrayList<Set<MediaRef>>()
        val job = launch(Dispatchers.Default) { favs.favouriteIds(FavKind.ALBUM).collect { seen += it } }
        waitFor { seen.isNotEmpty() }
        assertEquals(listOf(emptySet<MediaRef>()), seen.toList())
        favs.set(sky.ref, FavKind.ALBUM, true)
        waitFor { seen.lastOrNull() == setOf(sky.ref) }
        favs.set(sky.ref, FavKind.ALBUM, false)
        waitFor { seen.lastOrNull() == emptySet<MediaRef>() }
        assertEquals("one emission per change", listOf(emptySet(), setOf(sky.ref), emptySet<MediaRef>()), seen.toList())
        job.cancel()
    }

    @Test
    fun theLikedTracksFlowFollowsTheHeartsOnTheDevice() = runBlocking {
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        val seen = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val job = launch(Dispatchers.Default) { favs.likedTracks.collect { seen += it.map { t -> t.title } } }
        waitFor { seen.isNotEmpty() }
        favs.set(a, true)
        waitFor { seen.lastOrNull() == listOf(a.title) }
        favs.set(a, false)
        waitFor { seen.lastOrNull() == emptyList<String>() }
        job.cancel()
    }

    @Test
    fun changesTicksOnARealWriteOfAnyKindAndNotOnARepeatOrARefusedOne() = runBlocking {
        val sky = albumOf("Copper Sky")
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        val road = (provider.playlistEdit.create("Road", listOf(a)) as Outcome.Ok).value
        val artist = provider.browse.artists(null).getOrNull()!!.items.first()
        db.invalidationTracker.refreshVersionsSync()
        var seen = provider.changes.value
        for (write in listOf<suspend () -> Unit>(
            { favs.set(a, true) },
            { favs.set(sky.ref, FavKind.ALBUM, true) },
            { favs.set(artist.ref, FavKind.ARTIST, true) },
            { favs.set(road.ref, FavKind.PLAYLIST, true) },
            { favs.set(road.ref, FavKind.PLAYLIST, false) },
            { favs.set(a, false) }
        )) {
            write()
            withTimeout(WAIT_MS) { provider.changes.first { it > seen } }
            seen = provider.changes.value
        }
        // A repeat, a refusal and a read change nothing
        favs.set(a, false)
        favs.set(road.ref, FavKind.PLAYLIST, false)
        favs.set(LocalRefs.album("nope"), FavKind.ALBUM, true)
        favs.set(LocalRefs.playlist(999), FavKind.PLAYLIST, true)
        favs.favouriteIds(FavKind.ALBUM).first()
        provider.library.likedTracks()
        db.invalidationTracker.refreshVersionsSync()
        assertEquals(seen, provider.changes.value)
    }

    @Test
    fun aTagAlbumAnArtistAndAPlaylistSurviveARescanAndAFolderMove() = runBlocking {
        val sky = albumOf("Copper Sky")
        val artist = provider.browse.artists(null).getOrNull()!!.items.first { it.name == "Hollow Pines" }
        val road = (provider.playlistEdit.create("Road", emptyList()) as Outcome.Ok).value
        favs.set(sky.ref, FavKind.ALBUM, true)
        favs.set(artist.ref, FavKind.ARTIST, true)
        favs.set(road.ref, FavKind.PLAYLIST, true)

        moveDir(SD, "Music/Hollow Pines/Copper Sky", "Music/Moved/Deeper/Copper Sky")
        rescan()
        assertEquals("a tag key does not change with the folder", setOf(sky.ref), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(setOf(artist.ref), favs.favouriteIds(FavKind.ARTIST).first())
        assertEquals(setOf(road.ref), favs.favouriteIds(FavKind.PLAYLIST).first())
        rescan()
        assertEquals("a second scan changes nothing", setOf(sky.ref), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(1, db.favourites().albums().size)
        assertEquals("the rows were never rewritten", sky.ref, LocalRefs.album(db.favourites().albums().single().albumKey))
    }

    @Test
    fun aFolderAlbumMovedToAnotherFolderKeepsItsHeartAndItsKeyIsRewrittenOnTheNextRead() = runBlocking {
        val mix = albumOf("Mix")
        favs.set(mix.ref, FavKind.ALBUM, true)
        val first = db.favourites().albums().single()
        assertEquals("dir", first.albumKey.substringBefore('\u0000'))

        moveDir(SD, "Music/Mix", "Music/Elsewhere/Mix")
        rescan()
        val moved = albumOf("Mix")
        assertTrue("the folder key changed with the folder", moved.ref != mix.ref)
        assertEquals("still a favourite, as the album it is now", setOf(moved.ref), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(Outcome.Ok(listOf(moved.ref)), favs.favourites(FavKind.ALBUM))
        val rewritten = db.favourites().albums().single()
        assertEquals(LocalRefs.album(rewritten.albumKey), moved.ref)
        assertEquals("its time stays", first.addedAt, rewritten.addedAt)
        // and it can be cleared by its new ref
        assertEquals(Outcome.Ok(Unit), favs.set(moved.ref, FavKind.ALBUM, false))
        assertEquals(emptyList<Any>(), db.favourites().albums())
    }

    @Test
    fun anAmbiguousRematchHidesTheRowAndNothingIsDeletedUntilTheAlbumIsUnique() = runBlocking {
        val mix = albumOf("Mix")
        favs.set(mix.ref, FavKind.ALBUM, true)
        moveDir(SD, "Music/Mix", "Music/A/Mix")
        // A second album that looks the same (another folder, same title and artist)
        for (n in 1..2) write(SD, "Music/B/Mix/0$n.mp3", TrackTags("Mix $n", "Third Band", null, "Mix", trackNo = n))
        rescan()
        assertEquals("two albums fit: hidden, not guessed", emptySet<MediaRef>(), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(Outcome.Ok(emptyList<MediaRef>()), favs.favourites(FavKind.ALBUM))
        assertEquals("the row is still there", listOf(mix.ref), db.favourites().albums().map { LocalRefs.album(it.albumKey) })

        File(roots.getValue(SD), "Music/B").deleteRecursively()
        rescan()
        val a = albumOf("Mix")
        assertEquals("one is left: it shows again", setOf(a.ref), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(listOf(a.ref), db.favourites().albums().map { LocalRefs.album(it.albumKey) })
    }

    @Test
    fun aDeletedAlbumIsHiddenNotDeletedAndAClearByItsRefRemovesTheHiddenRow() = runBlocking {
        val sky = albumOf("Copper Sky")
        val mix = albumOf("Mix")
        val a = trackOf(SD, "Music/Mix/01.mp3")
        favs.set(sky.ref, FavKind.ALBUM, true)
        favs.set(mix.ref, FavKind.ALBUM, true)
        favs.set(a, true)
        File(roots.getValue(SD), "Music/Hollow Pines").deleteRecursively()
        File(roots.getValue(SD), "Music/Mix").deleteRecursively()
        rescan()
        assertEquals(emptySet<MediaRef>(), favs.favouriteIds(FavKind.ALBUM).first())
        assertEquals(emptyList<Track>(), favs.likedTracks.first())
        assertEquals(emptyList<Track>(), provider.library.likedTracks().getOrNull())
        assertEquals("the list of refs hides a gone file too", Outcome.Ok(emptyList<MediaRef>()), favs.favourites(FavKind.TRACK))
        assertEquals("the rows are user data: kept", 2, db.favourites().albums().size)
        assertEquals(1, db.favourites().tracks().size)

        assertEquals(Outcome.Ok(Unit), favs.set(sky.ref, FavKind.ALBUM, false))
        assertEquals(listOf(mix.ref), db.favourites().albums().map { LocalRefs.album(it.albumKey) })

        // The files come back: the album is a favourite again, as if nothing happened
        for (n in 1..2) write(SD, "Music/Mix/0$n.mp3", TrackTags("Mix $n", "Third Band", null, "Mix", trackNo = n))
        rescan()
        assertEquals(setOf(mix.ref), favs.favouriteIds(FavKind.ALBUM).first())
    }

    @Test
    fun aFavouriteTrackOfAMovedFileIsStillOneAndAFileThatCameBackShowsAgain() = runBlocking {
        val a = trackOf(SD, "Music/Mix/01.mp3")
        favs.set(a, true)
        moveDir(SD, "Music/Mix", "Music/Elsewhere/Mix")
        rescan()
        val now = trackOf(SD, "Music/Elsewhere/Mix/01.mp3")
        assertEquals("through the scanner's move alias", listOf(now.ref), favs.likedTracks.first().map { it.ref })
        assertEquals(setOf(now.ref.ref), favs.favouriteIds(FavKind.TRACK).first())
        assertEquals(Outcome.Ok(Unit), favs.set(now, false))
        assertEquals(emptyList<Any>(), db.favourites().tracks())
    }

    @Test
    fun theHeartsOfTheAppAppearForEveryKindOfTheDeviceByCapabilityAndFlipThroughItsProvider() = runBlocking {
        val device = AccountId.local()
        val trackHearts = ProviderTrackHearts(
            favoritesOf = { if (it == device) provider.favorites else null },
            contextAccount = { null },
            accountOfRef = { ref -> device.takeIf { ref.providerType == "local" } }
        )
        val a = trackOf(SD, "Music/Hollow Pines/Copper Sky/01.mp3")
        assertTrue("a row of This device, by the account its ref names", trackHearts.canHeart(a))
        assertTrue(trackHearts.canHeart(a, device))
        assertTrue(trackHearts.canHeartIn(device))

        val flips = mutableListOf<Triple<AccountId, MediaRef, FavKind>>()
        val itemHearts = ProviderItemHearts({ if (it == device) provider.favorites else null }, { null }, { account, item, kind -> flips += Triple(account, item, kind) }, { _, _, _ -> })
        FavKind.entries.forEach { assertTrue("a heart for $it", itemHearts.canHeart(device, it)) }
        val sky = albumOf("Copper Sky")
        favs.set(sky.ref, FavKind.ALBUM, true)
        assertEquals("the page's state is the device's own set", setOf(sky.ref), itemHearts.favouriteIds(device, FavKind.ALBUM).first())
        itemHearts.toggle(device, sky.ref, FavKind.ALBUM)
        assertEquals(listOf(Triple(device, sky.ref, FavKind.ALBUM)), flips)
    }

    @Test
    fun aClosedDatabaseIsAnErrorValueNotAnException() = runBlocking {
        val sky = albumOf("Copper Sky")
        db.close()
        val answer = favs.set(sky.ref, FavKind.ALBUM, true)
        assertTrue(answer.toString(), answer is Outcome.Err && answer.error is ProviderError.Unknown)
    }

    /** A scan, and Room's invalidation delivered (the snapshot is dropped), so the next read sees it. */
    private suspend fun rescan() {
        scanner.scanAll()
        indexChanged()
    }

    /** Room delivers an invalidation on its own thread: waits until the library has dropped the snapshot that the change made stale. */
    private suspend fun indexChanged() {
        db.invalidationTracker.refreshVersionsSync()
        waitFor { library.snapshotOrNull() == null }
    }

    private suspend fun albumOf(title: String) = provider.browse.albums(null).getOrNull()!!.items.first { it.title == title }

    private suspend fun trackOf(volume: String, relPath: String): Track {
        val folder = relPath.substringBeforeLast('/')
        return provider.folders.tracks(LocalRefs.folder(volume, folder)).getOrNull()!!.first { it.ref.value == LocalRefs.track(volume, relPath).value }
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(WAIT_MS) { while (!condition()) delay(POLL_MS) }

    private fun write(volume: String, relPath: String, tagged: TrackTags? = null) {
        val file = File(roots.getValue(volume), relPath)
        file.parentFile!!.mkdirs()
        file.writeText(relPath + clock++)
        tagged?.let { tags[volume + "/" + relPath] = it }
    }

    /** Moves a folder with its files (the content is kept, so the scanner sees a move) and what the tags say about them. */
    private fun moveDir(volume: String, from: String, to: String) {
        val target = File(roots.getValue(volume), to)
        target.parentFile!!.mkdirs()
        check(File(roots.getValue(volume), from).renameTo(target))
        for (key in tags.keys.filter { it.startsWith("$volume/$from/") }) tags[volume + "/" + to + key.removePrefix("$volume/$from")] = tags.remove(key)!!
    }

    private inner class Reader : TagReader {
        override fun read(fs: SourceFs, relPath: String): TagRead {
            val volume = roots.entries.first { (_, root) -> File(root, relPath).exists() && fs.uri(relPath).path == File(root, relPath).path }.key
            return TagRead.Ok(tags["$volume/$relPath"] ?: TrackTags(), 1000, embeddedArt = false, "mp3")
        }
    }

    private class Volumes : VolumeState {
        val absent = mutableSetOf<String>()
        override fun isMounted(volumeId: String) = volumeId !in absent
        override fun label(volumeId: String): String? = null
    }

    private companion object {
        const val SD = "6917-1912"
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
