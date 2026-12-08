package org.tegro.yamp.data.provider.local

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.provider.local.db.LocalDatabase
import org.tegro.yamp.data.provider.local.db.MoveEntity
import org.tegro.yamp.data.provider.local.db.PlaylistEntryEntity
import org.tegro.yamp.data.provider.local.db.SourceEntity
import org.tegro.yamp.data.provider.local.scan.LocalScanStatus
import org.tegro.yamp.data.provider.local.scan.LocalScanner
import org.tegro.yamp.data.provider.local.scan.TagRead
import org.tegro.yamp.data.provider.local.scan.TagReader
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.local.LocalRefs
import org.tegro.yamp.provider.local.TrackTags
import java.io.File

/**
 * Playlists on the device (docs/playlist-editing.md, "This device"): the Room tables, the editing capability and the
 * provider's reads, over a real index scanned from a temporary tree (one volume of three tracks, one of two).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalPlaylistsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private lateinit var db: LocalDatabase
    private val roots = mutableMapOf<String, File>()
    private val volumes = Volumes()
    private lateinit var library: LocalLibrary
    private lateinit var provider: LocalProvider
    private lateinit var edit: PlaylistEdit
    private lateinit var scanner: LocalScanner
    private var clock = 1_000L

    private lateinit var a: Track
    private lateinit var b: Track
    private lateinit var c: Track
    private lateinit var d: Track

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, LocalDatabase::class.java).allowMainThreadQueries().build()
        roots[SD] = tmp.newFolder(SD)
        roots[LocalVolume.PRIMARY] = tmp.newFolder(LocalVolume.PRIMARY)
        for (name in listOf("a", "b", "c")) write(SD, "Music/$name.mp3")
        write(LocalVolume.PRIMARY, "Music/d.mp3")
        db.sources().insert(SourceEntity(volumeId = SD, rootRel = "Music", treeUri = null, addedAt = 1))
        db.sources().insert(SourceEntity(volumeId = LocalVolume.PRIMARY, rootRel = "Music", treeUri = null, addedAt = 2))
        val fsFor: (SourceEntity) -> SourceFs? = { source -> roots[source.volumeId]?.let(::FileSourceFs) }
        scanner = LocalScanner(db, volumes, fsFor, Reader(), LocalScanStatus())
        scanner.scanAll()
        library = LocalLibrary(db)
        provider = LocalProvider(library, volumes, LocalStreamResolver(library, volumes, fsFor), { LocalLabels("Unknown artist", "Phone") })
        edit = provider.playlistEdit!!
        a = trackOf(SD, "Music/a.mp3")
        b = trackOf(SD, "Music/b.mp3")
        c = trackOf(SD, "Music/c.mp3")
        d = trackOf(LocalVolume.PRIMARY, "Music/d.mp3")
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun theDeviceEditsEverythingButPublicAndRefusesThatWithoutTouchingAnything() = runBlocking {
        assertEquals(PlaylistOp.entries.toSet() - PlaylistOp.SET_PUBLIC, edit.supports)
        assertTrue(edit.can(PlaylistOp.MOVE))
        val made = created("Road", a)
        assertEquals(Outcome.Err(ProviderError.Unsupported(PlaylistOp.SET_PUBLIC)), edit.setPublic(made.ref, true))
        assertFalse("never public", provider.catalog.playlist(made.ref).getOrNull()!!.isPublic)
    }

    @Test
    fun aNewPlaylistIsEmptyOrHoldsItsTracksOnceAndAPlaylistCarriesOnlyLocalTracks() = runBlocking {
        val empty = created("  Empty  ")
        assertEquals("trimmed", "Empty", empty.title)
        assertEquals(0, empty.trackCount)
        assertEquals("local:playlist:${LocalRefs.playlistId(empty.ref)}", empty.ref.value)

        val foreign = Track(TrackRef.yandex("123"), "Y", emptyList(), null, null, null, explicit = false)
        val made = (edit.create("Mix", listOf(b, a, b, foreign)) as Outcome.Ok).value
        assertEquals("a duplicate in the request and a foreign track are dropped", listOf(b.ref, a.ref), tracksOf(made.ref).map { it.ref })
        assertEquals(2, made.trackCount)
        assertFalse(made.isPublic)
        assertEquals(Outcome.Err(ProviderError.Unknown("The playlist title is empty")), edit.create("   ", listOf(a)))
        assertEquals("a refused create makes nothing", 2, provider.browse.counts().getOrNull()!!.playlists)
    }

    @Test
    fun theLibraryTheBrowsePageTheCatalogAndTheCountsAllSeeTheSamePlaylistsInNaturalOrder() = runBlocking {
        val ten = created("List 10", a)
        val two = created("List 2", b, c)
        val listed = provider.library.playlists().getOrNull()!!
        assertEquals(listOf("List 2", "List 10"), listed.map { it.title })
        assertEquals(listOf(2, 1), listed.map { it.trackCount })
        assertTrue("lists carry no tracks", listed.all { it.tracks.isEmpty() })
        val page = provider.browse.playlists(null).getOrNull()!!
        assertEquals(listed, page.items)
        assertNull("one page", page.next)
        assertEquals("a cursor changes nothing, as for the other lists", page, provider.browse.playlists(org.tegro.yamp.domain.provider.Page.Cursor("x")).getOrNull())
        assertEquals(2, provider.browse.counts().getOrNull()!!.playlists)
        val opened = provider.catalog.playlist(two.ref).getOrNull()!!
        assertEquals(listOf(b.ref, c.ref), opened.tracks.map { it.ref })
        assertEquals(2, opened.trackCount)
        assertEquals(opened.tracks, provider.library.playlistTracks(two.ref).getOrNull())
        assertEquals(Outcome.Err(ProviderError.NotFound), provider.catalog.playlist(LocalRefs.playlist(999)))
        assertEquals(Outcome.Err(ProviderError.NotFound), provider.library.playlistTracks(LocalRefs.playlist(999)))
        assertEquals(Outcome.Err(ProviderError.NotFound), provider.catalog.playlist(LocalRefs.album("x")))
        assertTrue(ten.ref != two.ref)
    }

    @Test
    fun addSkipsTracksAlreadyThereAndCountsWhatWasReallyAdded() = runBlocking {
        val list = created("Road", a)
        assertEquals(Outcome.Ok(2), edit.add(list.ref, listOf(a, b, c, c)))
        assertEquals(listOf(a.ref, b.ref, c.ref), tracksOf(list.ref).map { it.ref })
        assertEquals("nothing new", Outcome.Ok(0), edit.add(list.ref, listOf(a, c)))
        val foreign = Track(TrackRef.yandex("123"), "Y", emptyList(), null, null, null, explicit = false)
        assertEquals("a track of another provider is dropped", Outcome.Ok(0), edit.add(list.ref, listOf(foreign)))
        assertEquals(Outcome.Ok(1), edit.add(list.ref, listOf(d)))
        assertEquals(Outcome.Err(ProviderError.NotFound), edit.add(LocalRefs.playlist(999), listOf(a)))
        assertEquals(Outcome.Err(ProviderError.NotFound), edit.add(LocalRefs.album("x"), listOf(a)))
    }

    @Test
    fun removeNamesTheEntriesByPositionAndLeavesTheOthersContiguous() = runBlocking {
        val list = created("Road", a, b, c, d)
        assertEquals(Outcome.Ok(Unit), edit.remove(list.ref, listOf(PlaylistSlot(1, b.ref.ref), PlaylistSlot(3, d.ref.ref))))
        assertEquals(listOf(a.ref, c.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(listOf(0, 1), positions(list.ref))
        assertEquals("a repeated slot is one entry", Outcome.Ok(Unit), edit.remove(list.ref, listOf(PlaylistSlot(0, a.ref.ref), PlaylistSlot(0, a.ref.ref))))
        assertEquals(listOf(c.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Ok(Unit), edit.remove(list.ref, emptyList()))
    }

    @Test
    fun aSlotThatNoLongerMatchesIsAConflictAndNothingIsRemoved() = runBlocking {
        val list = created("Road", a, b, c)
        assertEquals(Outcome.Err(ProviderError.Conflict), edit.remove(list.ref, listOf(PlaylistSlot(0, b.ref.ref))))
        assertEquals("out of range", Outcome.Err(ProviderError.Conflict), edit.remove(list.ref, listOf(PlaylistSlot(3, c.ref.ref))))
        assertEquals("negative", Outcome.Err(ProviderError.Conflict), edit.remove(list.ref, listOf(PlaylistSlot(-1, c.ref.ref))))
        assertEquals("one bad slot spoils the lot", Outcome.Err(ProviderError.Conflict), edit.remove(list.ref, listOf(PlaylistSlot(0, a.ref.ref), PlaylistSlot(1, c.ref.ref))))
        assertEquals(listOf(a.ref, b.ref, c.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Err(ProviderError.NotFound), edit.remove(LocalRefs.playlist(999), listOf(PlaylistSlot(0, a.ref.ref))))
    }

    @Test
    fun anEntryIsToldApartByItsPositionWhenATrackIsInTwice() = runBlocking {
        // A playlist can hold a track twice (two refs that now resolve to one file): the slot names which one
        val list = created("Twice", a, b)
        val id = LocalRefs.playlistId(list.ref)!!
        db.playlists().insertEntries(listOf(PlaylistEntryEntity(playlistId = id, position = 2, trackRef = a.ref.value)))
        assertEquals(listOf(a.ref, b.ref, a.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Ok(Unit), edit.remove(list.ref, listOf(PlaylistSlot(0, a.ref.ref))))
        assertEquals(listOf(b.ref, a.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Ok(Unit), edit.move(list.ref, PlaylistSlot(1, a.ref.ref), 0))
        assertEquals(listOf(a.ref, b.ref), tracksOf(list.ref).map { it.ref })
        db.playlists().insertEntries(listOf(PlaylistEntryEntity(playlistId = id, position = 2, trackRef = a.ref.value)))
        assertEquals(Outcome.Ok(Unit), edit.remove(list.ref, listOf(PlaylistSlot(2, a.ref.ref))))
        assertEquals("the one at the front stayed", listOf(a.ref, b.ref), tracksOf(list.ref).map { it.ref })
    }

    @Test
    fun moveEndsTheEntryAtTheGivenIndexAndChecksTheSlotAndTheRange() = runBlocking {
        val list = created("Road", a, b, c, d)
        assertEquals(Outcome.Ok(Unit), edit.move(list.ref, PlaylistSlot(0, a.ref.ref), 2))
        assertEquals(listOf(b.ref, c.ref, a.ref, d.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Ok(Unit), edit.move(list.ref, PlaylistSlot(3, d.ref.ref), 0))
        assertEquals(listOf(d.ref, b.ref, c.ref, a.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(listOf(0, 1, 2, 3), positions(list.ref))
        assertEquals("the same place: nothing to do", Outcome.Ok(Unit), edit.move(list.ref, PlaylistSlot(1, b.ref.ref), 1))
        assertEquals(Outcome.Err(ProviderError.Conflict), edit.move(list.ref, PlaylistSlot(1, c.ref.ref), 0))
        assertEquals("past the end", Outcome.Err(ProviderError.Conflict), edit.move(list.ref, PlaylistSlot(1, b.ref.ref), 4))
        assertEquals(Outcome.Err(ProviderError.Conflict), edit.move(list.ref, PlaylistSlot(1, b.ref.ref), -1))
        assertEquals(Outcome.Err(ProviderError.Conflict), edit.move(list.ref, PlaylistSlot(9, b.ref.ref), 0))
        assertEquals(listOf(d.ref, b.ref, c.ref, a.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Err(ProviderError.NotFound), edit.move(LocalRefs.playlist(999), PlaylistSlot(0, a.ref.ref), 0))
    }

    @Test
    fun renameKeepsTheTracksAndRefusesABlankTitleAndDeleteTakesTheEntriesWithIt() = runBlocking {
        val list = created("Road", a, b)
        val other = created("Other", c)
        assertEquals(Outcome.Ok(Unit), edit.rename(list.ref, "  Trip "))
        assertEquals("Trip", provider.catalog.playlist(list.ref).getOrNull()!!.title)
        assertEquals(listOf(a.ref, b.ref), tracksOf(list.ref).map { it.ref })
        assertEquals(Outcome.Err(ProviderError.Unknown("The playlist title is empty")), edit.rename(list.ref, " "))
        assertEquals("Trip", provider.catalog.playlist(list.ref).getOrNull()!!.title)
        assertEquals(Outcome.Err(ProviderError.NotFound), edit.rename(LocalRefs.playlist(999), "X"))

        assertEquals(Outcome.Ok(Unit), edit.delete(list.ref))
        assertEquals(Outcome.Err(ProviderError.NotFound), provider.catalog.playlist(list.ref))
        assertEquals(Outcome.Err(ProviderError.NotFound), edit.delete(list.ref))
        assertEquals("its entries went with it (the cascade), the other's stay", listOf(LocalRefs.playlistId(other.ref)), db.playlists().allEntries().map { it.playlistId })
        assertEquals(listOf("Other"), provider.library.playlists().getOrNull()!!.map { it.title })
    }

    @Test
    fun aFileThatIsGoneStaysInTheListAsAnUnavailableTrackNamedAfterItsFile() = runBlocking {
        val list = created("Road", a, b, c)
        File(roots.getValue(SD), "Music/b.mp3").delete()
        rescan()
        val tracks = tracksOf(list.ref)
        assertEquals("not dropped, same place", listOf(a.ref, b.ref, c.ref), tracks.map { it.ref })
        assertEquals(listOf(true, false, true), tracks.map { it.available })
        val gone = tracks[1]
        assertEquals("b", gone.title)
        assertEquals(listOf("Unknown artist"), gone.artists.map { it.name })
        assertNull(gone.cover)
        assertEquals(3, provider.catalog.playlist(list.ref).getOrNull()!!.trackCount)
        // It can still be removed by its slot, and the file coming back makes it playable again
        write(SD, "Music/b.mp3")
        rescan()
        assertEquals(listOf(true, true, true), tracksOf(list.ref).map { it.available })
        File(roots.getValue(SD), "Music/b.mp3").delete()
        rescan()
        assertEquals(Outcome.Ok(Unit), edit.remove(list.ref, listOf(PlaylistSlot(1, b.ref.ref))))
        assertEquals(listOf(a.ref, c.ref), tracksOf(list.ref).map { it.ref })
    }

    @Test
    fun anAbsentVolumeListsItsEntriesUnavailable() = runBlocking {
        val list = created("Road", a, d)
        volumes.absent += SD
        assertEquals(listOf(false, true), tracksOf(list.ref).map { it.available })
    }

    @Test
    fun aSameVolumeMoveKeepsTheEntryAndACrossVolumeMoveLosesIt() = runBlocking {
        val list = created("Road", a, b)
        val moved = LocalRefs.track(SD, "Music/Moved/a.mp3")
        db.index().upsertMove(MoveEntity(a.ref.value, b.ref.value, 0))
        db.invalidationTracker.refreshVersionsSync()
        // a's file is now b's file (the alias): the entry resolves to it, and a duplicate of b appears
        assertEquals(listOf(b.ref, b.ref), tracksOf(list.ref).map { it.ref })
        assertEquals("a slot named by either ref matches", Outcome.Ok(Unit), edit.remove(list.ref, listOf(PlaylistSlot(0, a.ref.ref))))
        assertEquals(listOf(b.ref), tracksOf(list.ref).map { it.ref })
        assertEquals("adding the old ref is adding the same file", Outcome.Ok(0), edit.add(list.ref, listOf(a)))
        assertTrue(moved.value.startsWith("local:track:$SD/"))

        // Across volumes the volume is part of the ref: no alias, so the entry waits as unavailable
        val cross = created("Cross", c)
        File(roots.getValue(SD), "Music/c.mp3").renameTo(File(roots.getValue(LocalVolume.PRIMARY), "Music/c.mp3"))
        rescan()
        assertEquals(listOf(false), tracksOf(cross.ref).map { it.available })
    }

    @Test
    fun theCoverIsTheFirstEntryThatHasOneAndNoneWhenNoEntryHasAny() = runBlocking {
        // The test tree has no pictures, and the provider has no art source here: no cover either way
        val list = created("Road", a)
        assertNull(provider.library.playlists().getOrNull()!!.single().cover)
        assertNull(provider.catalog.playlist(list.ref).getOrNull()!!.cover)
    }

    @Test
    fun changesTicksOnEveryRealWriteAndNotOnAReadOrARefusedWrite() = runBlocking {
        val before = provider.changes.value
        val list = created("Road", a)
        ticked(before)
        var seen = provider.changes.value
        for (write in listOf<suspend () -> Unit>(
            { edit.add(list.ref, listOf(b)) },
            { edit.move(list.ref, PlaylistSlot(0, a.ref.ref), 1) },
            { edit.remove(list.ref, listOf(PlaylistSlot(0, b.ref.ref))) },
            { edit.rename(list.ref, "New") },
            { edit.delete(list.ref) }
        )) {
            write()
            ticked(seen)
            seen = provider.changes.value
        }
        // Reads, refused and conflicting writes do not tick
        val second = created("Two", a, b)
        ticked(seen)
        db.invalidationTracker.refreshVersionsSync()
        seen = provider.changes.value
        provider.library.playlists()
        provider.catalog.playlist(second.ref)
        edit.add(second.ref, listOf(a))
        edit.move(second.ref, PlaylistSlot(1, b.ref.ref), 1)
        edit.remove(second.ref, listOf(PlaylistSlot(0, b.ref.ref)))
        edit.rename(second.ref, " ")
        edit.setPublic(second.ref, true)
        edit.delete(LocalRefs.playlist(999))
        db.invalidationTracker.refreshVersionsSync()
        assertEquals(seen, provider.changes.value)
    }

    /** A scan, and Room's invalidation delivered (the snapshot is dropped), so the next read sees it. */
    private suspend fun rescan() {
        scanner.scanAll()
        db.invalidationTracker.refreshVersionsSync()
    }

    private suspend fun created(title: String, vararg tracks: Track): Playlist = (edit.create(title, tracks.toList()) as Outcome.Ok).value

    private suspend fun tracksOf(playlist: MediaRef): List<Track> = provider.library.playlistTracks(playlist).getOrNull()!!

    private fun positions(playlist: MediaRef): List<Int> = db.playlists().entries(LocalRefs.playlistId(playlist)!!).map { it.position }

    /** Waits for Room's invalidation to reach the library: the version moved past [seen]. */
    private suspend fun ticked(seen: Int) {
        withTimeout(WAIT_MS) { provider.changes.first { it > seen } }
    }

    private suspend fun trackOf(volume: String, relPath: String): Track {
        val folder = relPath.substringBeforeLast('/')
        return provider.folders.tracks(LocalRefs.folder(volume, folder)).getOrNull()!!.first { it.ref.value == LocalRefs.track(volume, relPath).value }
    }

    private fun write(volume: String, relPath: String) {
        val file = File(roots.getValue(volume), relPath)
        file.parentFile!!.mkdirs()
        file.writeText(relPath + clock++)
    }

    private inner class Reader : TagReader {
        override fun read(fs: SourceFs, relPath: String): TagRead = TagRead.Ok(TrackTags(), 1000, embeddedArt = false, "mp3")
    }

    private class Volumes : VolumeState {
        val absent = mutableSetOf<String>()
        override fun isMounted(volumeId: String) = volumeId !in absent
        override fun label(volumeId: String): String? = null
    }

    private companion object {
        const val SD = "6917-1912"
        const val WAIT_MS = 5_000L
    }
}
