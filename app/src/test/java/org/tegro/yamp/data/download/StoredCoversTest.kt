package org.tegro.yamp.data.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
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
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.cache.CoverRef
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.OriginCoverWrite
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.cache.TrackCoverWrite
import org.tegro.yamp.data.player.BrowseArtwork
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.utils.CoverSize
import org.tegro.yamp.utils.toCoverUrl
import java.io.File

/**
 * [StoredCovers] (5c-3): the cover keys of the download rows and items with a local image, found by the key the app holds and by the URL
 * a screen loads (any of the three sizes), rebuilt when the rows change; a fixed URL only by itself; the file checked on IO.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StoredCoversTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.cacheDir, "stored-covers-test")
    private val store = CoverStore(dir, OkHttpClient())
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).allowMainThreadQueries().build()
    private val owner = AccountId.jellyfin("home", "anna")
    private val anna = owner.value
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)
    private val jf = "https://srv/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"
    private val yandex = "avatars.yandex.net/get-music-content/1/x/%%"

    @Before
    fun setUp() {
        dir.deleteRecursively()
    }

    @After
    fun tearDown() {
        db.close()
        BrowseArtwork.storedHash = { _, _ -> null }
    }

    private fun covers(vararg refs: CoverRef) = StoredCovers(MutableStateFlow(refs.toList()), store, CoroutineScope(Job() + Dispatchers.Unconfined))

    /** The same Jellyfin image under another server address (fake hosts), and behind a reverse proxy's sub-path, at one size. */
    private fun atHost(host: String, px: Int = 400) = "$host/Items/1/Images/Primary?fillWidth=$px&fillHeight=$px&tag=a"
    private val otherHosts = listOf("https://moved.example.invalid", "http://192.0.2.9:8096", "https://proxy.example.test/jellyfin")

    @Test
    fun aTemplateKeyIsFoundByTheUrlAtEverySize() {
        val covers = covers(CoverRef(jf, hashA, anna), CoverRef(yandex, hashB))
        for (size in CoverSize.entries) {
            assertEquals(hashA, covers.hashFor(jf.toCoverUrl(size), owner))
            assertEquals(hashB, covers.hashFor(yandex.toCoverUrl(size)))
        }
        assertEquals(hashA, covers.hashFor(jf, owner))
        assertEquals(hashB, covers.hashFor(yandex))
        assertEquals(hashB, covers.hashFor("http://$yandex".replace("%%", "400x400")))
    }

    @Test
    fun aJellyfinCoverStoredUnderOneHostIsFoundUnderAnother() {
        // The row (a download after the server's address changed) has the new address, the queue entry the old one
        val covers = covers(CoverRef(atHost("https://new.example.test", 1000).replace("fillWidth=1000&fillHeight=1000", "fillWidth={px}&fillHeight={px}"), hashA, anna))
        for (host in otherHosts + "https://new.example.test") {
            for (px in listOf(200, 400, 1000)) assertEquals("$host at $px", hashA, covers.hashFor(atHost(host, px), owner))
            assertEquals(host, hashA, covers.hashFor(atHost(host).replace("fillWidth=400&fillHeight=400", "fillWidth={px}&fillHeight={px}"), owner))
        }
        // another image of the same server is another key
        assertNull(covers.hashFor("https://new.example.test/Items/2/Images/Primary?fillWidth=400&fillHeight=400&tag=a", owner))
        assertNull(covers.hashFor("https://moved.example.invalid/Items/1/Images/Primary?fillWidth=400&fillHeight=400&tag=other", owner))
    }

    @Test
    fun equalItemAndTagDoNotMergeDifferentServersOrSelectAnAnonymousOwner() {
        val away = AccountId.jellyfin("away", "anna")
        val covers = covers(CoverRef(jf, hashA, anna), CoverRef(jf, hashB, away.value))
        val old = atHost("https://old.example.test")
        assertNull(covers.hashFor(old))
        assertEquals(hashA, covers.hashFor(old, owner))
        assertEquals(hashA, covers.hashFor(old, AccountId.jellyfin("home", "other")))
        assertEquals(hashB, covers.hashFor(old, away))
        assertNull(covers.hashFor(old, AccountId.jellyfin("unknown", "anna")))
        assertEquals(hashB, BrowseArtwork.uriFor(old, away)?.lastPathSegment)
    }

    @Test
    fun distinctBytesOnOneServerRequireTheActualOwner() {
        val second = AccountId.jellyfin("home", "second")
        val covers = covers(CoverRef(jf, hashA, anna), CoverRef(jf, hashB, second.value))
        assertEquals(hashA, covers.hashFor(jf, owner))
        assertEquals(hashB, covers.hashFor(jf, second))
        assertNull(covers.hashFor(jf, AccountId.jellyfin("home", "third")))
    }

    @Test
    fun aRowStoredUnderOneHostFindsTheUrlOfAnotherThroughTheIndex() = runBlocking {
        val index = DownloadIndex({ db.downloads() }, { false })
        val covers = StoredCovers(index.coverRefs, store, CoroutineScope(Job() + Dispatchers.Unconfined))
        val newKey = "https://new.example.test/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"
        val row = StoredTrackEntity("", "1", "jellyfin:track:1", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 10L, anna, "T", "A", coverUrl = newKey, updatedAt = 1L)
        index.recordFile(row, listOf(DownloadHold(anna, Downloads.ALBUM, "jellyfin:album:5", "Album")))
        index.writeCovers(listOf(TrackCoverWrite("1", newKey, hashA)), emptyList())

        // what a queue entry made before the address changed carries, and what a screen loads for it
        val queued = "https://old.example.invalid/Items/1/Images/Primary?fillWidth={px}&fillHeight={px}&tag=a"
        assertEquals(hashA, covers.hashFor(queued, owner))
        for (size in CoverSize.entries) assertEquals(hashA, covers.hashFor(queued.toCoverUrl(size), owner))
        dir.mkdirs()
        store.file(hashA).writeBytes(ByteArray(4))
        assertEquals(store.file(hashA), covers.fileFor(queued.toCoverUrl(CoverSize.Small), owner))
    }

    @Test
    fun aMissIsNull() {
        val covers = covers(CoverRef(jf, hashA, anna))
        assertNull(covers.hashFor(null))
        assertNull(covers.hashFor(""))
        assertNull(covers.hashFor("https://srv/Items/2/Images/Primary?fillWidth=400&fillHeight=400&tag=a"))
        assertNull(covers.hashFor("https://example.org/logo.png"))
        assertNull(covers().hashFor(jf))
    }

    @Test
    fun aFixedUrlIsFoundOnlyByItself() {
        val fixed = "https://example.org/pic/200x200"
        val covers = covers(CoverRef(fixed, hashA))
        assertEquals(hashA, covers.hashFor(fixed))
        assertNull("the same picture at another size is another URL", covers.hashFor("https://example.org/pic/400x400"))
        assertNull(covers.hashFor("example.org/pic/%%"))
        // while the same key stored in template form is that picture at every size: the fixed URL is one of them
        assertEquals(hashA, covers(CoverRef("example.org/pic/%%", hashA)).hashFor(fixed))
        assertNull(covers(CoverRef("example.org/pic/%%", hashA)).hashFor("https://example.org/pic/300x300"))
    }

    @Test
    fun theIndexIsRebuiltWhenTheRowsChange() {
        val refs = MutableStateFlow(emptyList<CoverRef>())
        val covers = StoredCovers(refs, store, CoroutineScope(Job() + Dispatchers.Unconfined))
        assertNull(covers.hashFor(jf))
        refs.value = listOf(CoverRef(jf, hashA, anna))
        assertEquals(hashA, covers.hashFor(jf, owner))
        refs.value = emptyList()
        assertNull(covers.hashFor(jf, owner))
    }

    @Test
    fun theFileIsCheckedOnTheDiskAndMissingIsNull() = runBlocking {
        val covers = covers(CoverRef(jf, hashA, anna))
        assertNull("the row says it has one, the disk does not", covers.fileFor(jf, owner))
        dir.mkdirs()
        store.file(hashA).writeBytes(ByteArray(10))
        assertEquals(store.file(hashA), covers.fileFor(jf.toCoverUrl(CoverSize.Small), owner))
        assertNull(covers.fileFor("https://example.org/logo.png"))
        assertNull(covers.fileFor(null))
    }

    @Test
    fun theNotificationAndTheCarAskTheSameIndex() {
        val covers = covers(CoverRef(jf, hashA, anna))
        assertNotNull(covers)
        val url = jf.toCoverUrl(CoverSize.Medium)!!
        assertEquals("content://${BrowseArtwork.AUTHORITY}/stored/$hashA", BrowseArtwork.storedUri(url, owner))
        assertEquals("content://${BrowseArtwork.AUTHORITY}/stored/$hashA", BrowseArtwork.uriFor(url, owner).toString())
        // the same cover under the address a queue entry had before the server moved: the car and the notification find it too
        for (host in otherHosts) {
            assertEquals("content://${BrowseArtwork.AUTHORITY}/stored/$hashA", BrowseArtwork.storedUri(atHost(host), owner))
            assertEquals("content://${BrowseArtwork.AUTHORITY}/stored/$hashA", BrowseArtwork.uriFor(atHost(host), owner).toString())
        }
        assertNull(BrowseArtwork.storedUri("https://example.org/logo.png"))
        // No download has it: the remote URL through the provider's hashed key, as before
        val remote = BrowseArtwork.uriFor("https://example.org/logo.png")!!
        assertTrue(BrowseArtwork.KEY.matches(remote.lastPathSegment!!))
    }

    @Test
    fun theJournalGetsOneLinePerRebuildAndTheFirstMissOfEachKeyAndNoUrl() = runBlocking {
        val lines = mutableListOf<String>()
        val fixed = "https://example.org/pic/200x200"
        val refs = MutableStateFlow(listOf(CoverRef(jf, hashA, anna), CoverRef(yandex, hashB), CoverRef(fixed, hashB)))
        val covers = StoredCovers(refs, store, CoroutineScope(Job() + Dispatchers.Unconfined)) { lines += it }
        assertEquals(listOf("index rebuilt: 2 template keys, 1 fixed keys"), lines)

        val unknown = "https://srv/Items/9/Images/Primary?fillWidth=400&fillHeight=400&tag=z"
        covers.fileFor(unknown)
        covers.fileFor(unknown.replace("400", "200")) // the same key at another size: no second line
        covers.fileFor(unknown)
        covers.fileFor(jf.toCoverUrl(CoverSize.Small), owner) // a row has it, the disk has not
        covers.fileFor(jf.toCoverUrl(CoverSize.Large), owner)
        val tagOf = { url: String -> "key" + org.tegro.yamp.data.diagnostics.logHash(org.tegro.yamp.utils.normalizeCoverKey(url)) }
        assertEquals(
            listOf(
                "index rebuilt: 2 template keys, 1 fixed keys",
                "miss no-entry ${tagOf(unknown)}",
                "miss file-missing ${tagOf(jf)}"
            ),
            lines
        )
        assertTrue(lines.toString(), Regex("key#[0-9a-f]{8}").containsMatchIn(lines[1]))

        refs.value = listOf(CoverRef(jf, hashA, anna))
        assertEquals("index rebuilt: 1 template keys, 0 fixed keys", lines.last())
        // Nothing names a server, an item, a tag or a file
        assertTrue(lines.toString(), lines.none { "srv" in it || "Items" in it || "tag" in it || hashA in it || "example" in it })
    }

    @Test
    fun theIndexComesFromTheDownloadRowsAndItemsAndNeverACacheRow() = runBlocking {
        val index = DownloadIndex({ db.downloads() }, { false })
        val covers = StoredCovers(index.coverRefs, store, CoroutineScope(Job() + Dispatchers.Unconfined))
        val row = StoredTrackEntity("", "1", "jellyfin:track:1", Downloads.KIND, Downloads.INTERNAL, Downloads.DONE, 10L, anna, "T", "A", coverUrl = jf, updatedAt = 1L)
        val hold = DownloadHold("yandex:301", Downloads.ALBUM, "yandex:album:5", "Album")
        index.recordFile(row, listOf(hold))
        val origin = index.ensureOrigin(hold, null, yandex)
        db.storedTracks().upsert(row.copy(trackId = "9", kind = "CACHE", location = "STREAM_CACHE", coverUrl = "https://srv/cache/%%", coverHash = hashB))
        assertNull("no hash yet: the remote URL", covers.hashFor(jf))

        index.writeCovers(listOf(TrackCoverWrite("1", jf, hashA)), listOf(OriginCoverWrite(origin, yandex, hashB)))

        assertEquals(hashA, covers.hashFor(jf.toCoverUrl(CoverSize.Small), owner))
        assertEquals(hashB, covers.hashFor(yandex.toCoverUrl(CoverSize.Large)))
        assertNull("a cache row has no local cover", covers.hashFor("https://srv/cache/%%"))
    }
}
