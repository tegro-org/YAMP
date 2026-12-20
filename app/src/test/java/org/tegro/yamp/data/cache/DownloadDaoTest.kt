package org.tegro.yamp.data.cache

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The download rules of docs/downloads.md ("Data model") on the v6 tables: a track is a download while a member of any
 * account holds it, a row whose last member went waits for its file to be handled, one member per track and origin, the
 * queue order, absorption, holders per account. In-memory Room, the DAO's own transactions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadDaoTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), CacheDatabase::class.java)
        .allowMainThreadQueries().build()
    private val dao = db.downloads()
    private var now = 1_000L

    private val anna = "yandex:301"
    private val boris = "yandex:302"

    @Before
    fun setUp() = Unit

    @After
    fun tearDown() = db.close()

    private fun track(id: String) = DownloadTrack(id, "yandex:track:$id", "Track $id", "Band")

    private fun origin(account: String, type: String, itemRef: String = "", expand: String? = null, title: String = type) =
        dao.ensureOrigin(DownloadHold(account, type, itemRef, title, expand), null, null, now)

    private fun members(originId: Long, vararg ids: String, queue: Boolean = true) =
        dao.setMembers(originId, ids.map(::track), ++now, queue)

    private fun done(id: String, bytes: Long = 100L, key: String? = null) {
        dao.recordDone(
            StoredTrackEntity("", id, "yandex:track:$id", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, bytes, null, "Track $id", "Band", cacheKey = key, updatedAt = 0L),
            emptyList(), ++now
        )
    }

    // --- the rows and their members ---

    @Test
    fun aRecordedFileIsADoneRowHeldByTheAccountsThatLikeIt() {
        dao.recordDone(
            StoredTrackEntity("", "7", "yandex:track:7", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 4096L, anna, "Seven", "Band", cacheKey = "yandex:301|7|mp3-320", updatedAt = 0L),
            listOf(DownloadHold(anna, Downloads.LIKES), DownloadHold(boris, Downloads.LIKES)), 5L
        )

        assertEquals(listOf("7"), db.storedTracks().downloadedIds())
        assertEquals(Downloads.DONE, dao.row("7")?.state)
        assertEquals("one origin per account, the same file", listOf(anna, boris), dao.accountsHolding("7").sorted())
        assertEquals(Downloads.LIKES, dao.holdersOf(anna, "7").single().type)
        assertEquals("a row of one account is not another's", emptyList<DownloadOriginEntity>(), dao.holdersOf("yandex:999", "7"))
    }

    @Test
    fun recordingAgainKeepsThePlaceAndTheBetterSnapshotAndRewritesBytesAndKey() {
        dao.recordDone(
            StoredTrackEntity("", "7", "yandex:track:7", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 100L, anna, "Seven", "Band", cacheKey = "k1", updatedAt = 0L),
            listOf(DownloadHold(anna, Downloads.LIKES)), 5L
        )
        // The quality upgrade: a new size and key, no snapshot of its own (the id stands in)
        dao.recordDone(
            StoredTrackEntity("", "7", "", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 900L, boris, "7", "", cacheKey = null, updatedAt = 0L),
            emptyList(), 9L
        )

        val row = dao.row("7")!!
        assertEquals(900L, row.bytes)
        assertNull("a Yandex FLAC upgrade clears the key", row.cacheKey)
        assertEquals("Seven", row.title)
        assertEquals("yandex:track:7", row.ref)
        assertEquals(1, dao.memberCount("7"))
    }

    @Test
    fun anExpansionIsDeduplicatedByTrackIdAndTheFirstOccurrenceKeepsItsPlace() {
        val album = origin(anna, Downloads.ALBUM, "yandex:album:5")
        members(album, "a", "b", "a", "c", "b")

        assertEquals(listOf("a", "b", "c"), dao.memberIds(album))
        assertEquals(1, dao.memberCount("a"))
    }

    @Test
    fun aQueuedItemMakesPendingRowsAndAFailedOneGoesToTheEndOfTheQueue() {
        val album = origin(anna, Downloads.ALBUM, "yandex:album:5")
        members(album, "a", "b")
        val queuedAt = dao.row("b")!!.updatedAt
        dao.setState("a", Downloads.FAILED, ++now)

        members(album, "a", "b", "c")

        assertEquals("a queued row keeps its place", queuedAt, dao.row("b")!!.updatedAt)
        assertTrue("a retried one goes behind", dao.row("a")!!.updatedAt > queuedAt)
        assertEquals(listOf("b", "a", "c"), dao.pending(10).map { it.trackId })
        assertEquals("fetched through the origin's account", anna, dao.row("c")!!.fetchAccount)
    }

    @Test
    fun theQueueIsFirstComeFirstServedAcrossOriginsThenOriginThenPosition() {
        val first = origin(anna, Downloads.ALBUM, "yandex:album:1")
        val second = origin(boris, Downloads.PLAYLIST, "yandex:playlist:2")
        now = 50
        dao.setMembers(second, listOf(track("p")), now, queue = true)
        now = 60
        // Two rows queued in one write: the origin's order decides
        dao.setMembers(first, listOf(track("x"), track("y")), now, queue = true)
        // A row already held by another item is queued once and keeps its place
        dao.setMembers(second, listOf(track("p"), track("y")), 70, queue = true)

        assertEquals(listOf("p", "x", "y"), dao.pending(10).map { it.trackId })
        assertEquals(listOf("p"), dao.pending(1).map { it.trackId })
    }

    @Test
    fun aRefreshNeverBringsARemovedItemBack() {
        val album = origin(anna, Downloads.ALBUM, "yandex:album:5")
        members(album, "a")
        dao.removeOrigin(album)

        assertNull(dao.setMembers(album, listOf(track("a"), track("b")), ++now, queue = true))
        assertNull(dao.row("b"))
        assertEquals(emptyList<Long>(), dao.origins().map { it.id })
    }

    // --- GC: releasing a row ---

    @Test
    fun aTrackHeldByAnotherOriginOrAccountStaysAndTheLastHolderReleasesIt() {
        val annaAlbum = origin(anna, Downloads.ALBUM, "yandex:album:5")
        val borisLikes = origin(boris, Downloads.LIKES)
        members(annaAlbum, "a", "b")
        members(borisLikes, "b")
        done("a")
        done("b")

        assertEquals("only the track nobody else holds", listOf("a"), dao.removeOrigin(annaAlbum))
        assertNotNull("the file and its row stay for B", dao.row("b"))
        assertEquals(listOf(boris), dao.accountsHolding("b"))
        assertEquals("the account that held it last is on the row", anna, dao.row("a")!!.fetchAccount)
        assertEquals(listOf("a"), dao.rowsWithoutMembers().map { it.trackId })

        assertEquals(listOf("b"), dao.removeOrigin(borisLikes))
        assertEquals(boris, dao.row("b")!!.fetchAccount)
        assertEquals(setOf("a", "b"), dao.rowsWithoutMembers().map { it.trackId }.toSet())
    }

    @Test
    fun anUnlikeTakesOneTrackOutOfOneOrigin() {
        val likes = origin(anna, Downloads.LIKES)
        members(likes, "a", "b")
        done("a")
        done("b")

        assertTrue(dao.removeMember(likes, "a"))
        assertEquals(listOf("b"), dao.memberIds(likes))
        assertEquals(listOf("a"), dao.rowsWithoutMembers().map { it.trackId })
    }

    @Test
    fun signingOutDropsEveryOriginOfTheAccountAndNothingOfTheOthers() {
        val a1 = origin(anna, Downloads.LIKES)
        val a2 = origin(anna, Downloads.ALBUM, "yandex:album:5")
        val b1 = origin(boris, Downloads.LIKES)
        members(a1, "x", "shared")
        members(a2, "y")
        members(b1, "shared")

        assertEquals(setOf("x", "y"), dao.removeAccount(anna).toSet())
        assertEquals(listOf(b1), dao.origins().map { it.id })
        assertEquals(setOf("x", "y", "shared"), dao.downloadRows().map { it.trackId }.toSet())
    }

    @Test
    fun removingAllReleasesEveryTrack() {
        members(origin(anna, Downloads.LIKES), "a", "b")
        members(origin(boris, Downloads.PLAYLIST, "yandex:playlist:1"), "b", "c")

        assertEquals(setOf("a", "b", "c"), dao.removeAllOrigins().toSet())
        assertEquals(emptyList<DownloadOriginEntity>(), dao.origins())
    }

    // --- absorption ---

    @Test
    fun anAlbumAbsorbsTheSingleSongsOfItsTracksOnlyOnceEveryTrackIsDown() {
        val song1 = origin(anna, Downloads.SONG, "yandex:track:1")
        val song2 = origin(anna, Downloads.SONG, "yandex:track:2")
        val others = origin(boris, Downloads.SONG, "yandex:track:2")
        members(song1, "1")
        members(song2, "2")
        members(others, "2")
        done("1")
        val album = origin(anna, Downloads.ALBUM, "yandex:album:5")

        members(album, "1", "2")
        assertEquals("track 2 is not down: nothing is absorbed", setOf(song1, song2, others), dao.origins().map { it.id }.filter { it != album }.toSet())

        done("2")

        assertEquals("the same account's single songs go, another account's stays", setOf(album, others), dao.origins().map { it.id }.toSet())
        assertEquals("the files stay, held by the album", listOf("1", "2"), dao.downloadRows().map { it.trackId }.sorted())
        assertEquals(listOf(anna), dao.accountsHolding("1"))
    }

    @Test
    fun anItemWhoseTracksAreAllOnTheDeviceAbsorbsAtOnce() {
        val song = origin(anna, Downloads.SONG, "yandex:track:1")
        members(song, "1")
        done("1")

        val playlist = origin(anna, Downloads.PLAYLIST, "yandex:playlist:1")
        val change = members(playlist, "1")

        assertEquals(listOf(song), change!!.absorbed)
        assertEquals(listOf(playlist), dao.origins().map { it.id })
    }

    @Test
    fun oneFailedMemberMeansNothingIsAbsorbedUntilItIsRetried() {
        val song = origin(anna, Downloads.SONG, "yandex:track:1")
        members(song, "1")
        done("1")
        val folder = origin(anna, Downloads.FOLDER, "jellyfin@s:folder:1")
        members(folder, "1", "2")
        dao.setState("2", Downloads.FAILED, ++now)
        assertTrue(song in dao.origins().map { it.id })

        dao.setState("2", Downloads.PENDING, ++now)
        dao.setState("2", Downloads.DONE, ++now)

        assertEquals(listOf(folder), dao.origins().map { it.id })
    }

    @Test
    fun theLikesAndAPopularArtistAbsorbNothingButAnAllAlbumsArtistDoes() {
        val song = origin(anna, Downloads.SONG, "yandex:track:1")
        members(song, "1")
        done("1")

        done("2")
        val likes = origin(anna, Downloads.LIKES)
        members(likes, "1")
        val popular = origin(anna, Downloads.ARTIST, "yandex:artist:9", expand = Downloads.EXPAND_POPULAR)
        members(popular, "1")
        assertTrue("the single-song entry stays beside them", song in dao.origins().map { it.id })

        val all = origin(anna, Downloads.ARTIST, "yandex:artist:8", expand = "ALL_ALBUMS")
        members(all, "1")
        assertTrue(song !in dao.origins().map { it.id })
    }

    // --- sizes and counts ---

    @Test
    fun anOriginsSizeAndWhatRemovingItMayFree() {
        val a = origin(anna, Downloads.ALBUM, "yandex:album:5")
        val b = origin(boris, Downloads.LIKES)
        members(a, "1", "2", "3")
        members(b, "3")
        done("1", 10)
        done("3", 30)

        assertEquals(40L, dao.originBytes(a))
        assertEquals(2, dao.doneCount(a))
        assertEquals(3, dao.memberTotal(a))
        assertEquals(listOf("1", "2"), dao.exclusiveMembers(a))
    }

    // --- the backfill's write ---

    @Test
    fun adoptingTwiceDuplicatesNothingAndNeverOverwrites() {
        val rows = listOf("1", "2", "3").map {
            StoredTrackEntity("", it, "yandex:track:$it", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 10L, anna, "Track $it", "", updatedAt = 1L)
        }
        val holds = mapOf("1" to listOf(DownloadHold(anna, Downloads.LIKES)), "2" to listOf(DownloadHold(anna, Downloads.LIKES), DownloadHold(boris, Downloads.LIKES)))

        assertEquals(3, dao.adopt(rows, holds, 5L))
        dao.upsertRow(rows[0].copy(bytes = 99L, title = "Edited"))
        assertEquals("nothing new the second time", 0, dao.adopt(rows, holds, 6L))

        assertEquals(3, dao.downloadRows().size)
        assertEquals("not overwritten", 99L, dao.row("1")!!.bytes)
        assertEquals(2, dao.origins().size)
        assertEquals(listOf("1", "2"), dao.memberIds(dao.origin(anna, Downloads.LIKES, "")!!.id))
        assertEquals(listOf("3"), dao.rowsWithoutMembers().map { it.trackId })
    }

    @Test
    fun aRunThatWasCutShortLeavesWhatWasMissingForTheNextOne() {
        val rows = listOf("1", "2").map {
            StoredTrackEntity("", it, "yandex:track:$it", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 10L, anna, it, "", updatedAt = 1L)
        }
        val holds = mapOf("1" to listOf(DownloadHold(anna, Downloads.LIKES)), "2" to listOf(DownloadHold(anna, Downloads.LIKES)))

        // The first run got only the first row in (what a transaction never leaves, but a restore of the file could)
        dao.adopt(rows.take(1), holds, 5L)
        assertEquals(1, dao.adopt(rows, holds, 6L))

        assertEquals(listOf("1", "2"), dao.memberIds(dao.origin(anna, Downloads.LIKES, "")!!.id))
    }

    @Test
    fun theQueuedRowsAreNotDownloadsYet() {
        members(origin(anna, Downloads.ALBUM, "yandex:album:5"), "1", "2")
        done("1")

        assertEquals(listOf("1"), db.storedTracks().downloadedIds())
    }
    // --- the local cover's hash (5c-2) ---

    private val image = "https://srv/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    private fun coverRow(id: String, url: String?, title: String = "Track $id", hash: String? = null, kind: String = Downloads.KIND) =
        StoredTrackEntity(if (kind == Downloads.KIND) "" else anna, id, "yandex:track:$id", kind, Downloads.INTERNAL, Downloads.DONE, 10L, anna, title, "Band", coverUrl = url, updatedAt = 1L, coverHash = hash)

    @Test
    fun recordingTheFileAgainKeepsTheHashWhileTheCoverIsTheSame() {
        dao.recordDone(coverRow("7", image, hash = hashA), emptyList(), 5L)
        // A later record of the same file: the new row carries no hash, the old one must not be lost
        dao.recordDone(coverRow("7", image), emptyList(), 6L)

        assertEquals(hashA, dao.row("7")!!.coverHash)
    }

    @Test
    fun aSnapshotThatKeepsTheFirstCoverKeepsItsHashToo() {
        dao.recordDone(coverRow("7", image, hash = hashA), emptyList(), 5L)
        // The new row knows only the id as a title: the snapshot with the cover stays (first wins), the other URL is not taken
        dao.recordDone(coverRow("7", "https://srv/other", title = "7"), emptyList(), 6L)

        val row = dao.row("7")!!
        assertEquals(image, row.coverUrl)
        assertEquals(hashA, row.coverHash)
    }

    @Test
    fun aRowThatTakesAnotherCoverUrlStartsWithoutAHash() {
        dao.recordDone(coverRow("7", image, title = "7", hash = hashA), emptyList(), 5L)
        dao.recordDone(coverRow("7", "https://srv/other", title = "Seven"), emptyList(), 6L)

        val row = dao.row("7")!!
        assertEquals("https://srv/other", row.coverUrl)
        assertNull("the old image is not this cover", row.coverHash)
    }

    @Test
    fun aRefreshedSnapshotAndTheStateChangesKeepTheHash() {
        val a = origin(anna, Downloads.ALBUM, "yandex:album:5")
        dao.upsertRow(coverRow("1", image, hash = hashA).copy(state = Downloads.PENDING))
        dao.setMembers(a, listOf(DownloadTrack("1", "yandex:track:1", "Track 1", "Band", coverUrl = image)), ++now, queue = true)
        dao.setState("1", Downloads.DONE, ++now)
        dao.moved(listOf(MovedFile("1", Downloads.CARD, 12L)))
        // A refresh offering the same row again (requeue of a failed one) goes through the same copy
        dao.setState("1", Downloads.FAILED, ++now)
        dao.setMembers(a, listOf(DownloadTrack("1", "yandex:track:1", "Track 1", "Band", coverUrl = image)), ++now, queue = true, requeue = true)

        assertEquals(hashA, dao.row("1")!!.coverHash)
    }

    @Test
    fun aPlaceholderRowThatLearnsItsCoverFromARefreshHasNoStaleHash() {
        // The row was made when only the id was known; its url differs from what the refresh brings
        dao.upsertRow(coverRow("1", "https://srv/old", title = "1", hash = hashA).copy(state = Downloads.PENDING))
        val a = origin(anna, Downloads.ALBUM, "yandex:album:5")
        dao.setMembers(a, listOf(DownloadTrack("1", "yandex:track:1", "Track 1", "Band", coverUrl = image)), ++now, queue = true)

        val row = dao.row("1")!!
        assertEquals(image, row.coverUrl)
        assertNull(row.coverHash)
    }

    @Test
    fun anOriginKeepsItsHashWhenItsRefreshBringsTheSameCoverOrNone() {
        val id = dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:5", "Album"), "Band", image, now)
        assertEquals(1, dao.writeCovers(emptyList(), listOf(OriginCoverWrite(id, image, hashA))))

        dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:5", "Album 2"), "Band", image, ++now)
        assertEquals("same url", hashA, dao.originById(id)!!.coverHash)
        dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:5", "Album 3"), null, null, ++now)
        assertEquals("no url offered keeps the old one", hashA, dao.originById(id)!!.coverHash)
        assertEquals(image, dao.originById(id)!!.coverUrl)
    }

    @Test
    fun anOriginsHashIsResetWhenItsCoverUrlChanges() {
        val id = dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:5", "Album"), null, image, now)
        dao.writeCovers(emptyList(), listOf(OriginCoverWrite(id, image, hashA)))

        dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:5", "Album"), null, "https://srv/new", ++now)

        val origin = dao.originById(id)!!
        assertEquals("https://srv/new", origin.coverUrl)
        assertNull(origin.coverHash)
        assertEquals("and is found by the next run", listOf(id), dao.originsWithoutCover().map { it.id })
    }

    @Test
    fun theBackfillAdoptsNothingOverAnExistingRowsHashOrAnOriginsHash() {
        val id = dao.ensureOrigin(DownloadHold(anna, Downloads.LIKES), null, image, now)
        dao.writeCovers(listOf(), listOf(OriginCoverWrite(id, image, hashB)))
        dao.upsertRow(coverRow("1", image, hash = hashA))

        dao.adopt(listOf(coverRow("1", image)), mapOf("1" to listOf(DownloadHold(anna, Downloads.LIKES))), 5L)

        assertEquals(hashA, dao.row("1")!!.coverHash)
        assertEquals(hashB, dao.originById(id)!!.coverHash)
    }

    @Test
    fun aHashIsWrittenOnlyWhileTheRowStillHasTheUrlItWasFetchedFor() {
        dao.upsertRow(coverRow("1", image))
        dao.upsertRow(coverRow("2", image))

        val written = dao.writeCovers(listOf(TrackCoverWrite("1", image, hashA), TrackCoverWrite("2", "https://srv/other", hashA)), emptyList())

        assertEquals(1, written)
        assertEquals(hashA, dao.row("1")!!.coverHash)
        assertNull(dao.row("2")!!.coverHash)
        assertEquals("a hash already there is not replaced", 0, dao.writeCovers(listOf(TrackCoverWrite("1", image, hashB)), emptyList()))
        assertEquals(hashA, dao.row("1")!!.coverHash)
    }

    @Test
    fun theCoverCandidatesAreDownloadRowsAndOriginsWithAUrlAndNoHashNeverCacheRows() {
        dao.upsertRow(coverRow("1", image))
        dao.upsertRow(coverRow("2", image, hash = hashA))
        dao.upsertRow(coverRow("3", null))
        dao.upsertRow(coverRow("4", ""))
        db.storedTracks().upsert(coverRow("5", image, kind = "CACHE"))
        dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:5", "Album"), null, image, now)
        dao.ensureOrigin(DownloadHold(anna, Downloads.ALBUM, "yandex:album:6", "No cover"), null, null, now)

        assertEquals(listOf("1"), dao.tracksWithoutCover().map { it.trackId })
        assertEquals(listOf("yandex:album:5"), dao.originsWithoutCover().map { it.itemRef })
    }

    @Test
    fun aRowWithNoCoverTakesTheFirstOriginHashThatHoldsItAndNoCacheRowDoes() {
        val first = origin(anna, Downloads.ALBUM, "yandex:album:5")
        val second = origin(anna, Downloads.PLAYLIST, "yandex:playlist:9")
        val bare = origin(anna, Downloads.ALBUM, "yandex:album:7")
        dao.upsertRow(coverRow("1", null))
        dao.upsertRow(coverRow("2", null))
        dao.upsertRow(coverRow("3", image))
        db.storedTracks().upsert(coverRow("1", null, kind = "CACHE"))
        dao.putMembers(listOf(DownloadMemberEntity(first, "1", 0), DownloadMemberEntity(second, "1", 0), DownloadMemberEntity(bare, "2", 0), DownloadMemberEntity(first, "3", 1)))
        dao.updateOrigin(second, null, "Playlist", null, "https://srv/p")
        dao.updateOrigin(first, null, "Album", null, image)
        dao.writeCovers(emptyList(), listOf(OriginCoverWrite(first, image, hashA), OriginCoverWrite(second, "https://srv/p", hashB)))

        assertEquals(1, dao.inheritOriginCovers())

        assertEquals(hashA, dao.row("1")!!.coverHash)
        assertNull("its origin has no image", dao.row("2")!!.coverHash)
        assertNull("it has a cover of its own: fetched, not copied", dao.row("3")!!.coverHash)
        assertNull("a cache row never has one", db.storedTracks().cacheRows().single().coverHash)
    }
}
