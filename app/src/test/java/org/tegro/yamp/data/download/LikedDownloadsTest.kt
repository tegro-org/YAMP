package org.tegro.yamp.data.download

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.serialization.json.JsonPrimitive
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.account.SignOutPlan
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager.ResolvedStream
import org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality
import org.tegro.yamp.data.player.AccountQualitySource
import org.tegro.yamp.data.player.DislikeQueue
import org.tegro.yamp.data.player.DislikeUndo
import org.tegro.yamp.data.player.LinkState
import org.tegro.yamp.data.player.ReactionDownloads
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.data.player.TrackReactions
import org.tegro.yamp.data.player.fakes.FakeSettingsRepository
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * docs/one-page-per-section.md rows 15–20 with two Yandex accounts, A in context and B not: every account downloads by
 * its own switch, one file per track kept while any account likes it, "Cancel" and progress per account, a refused
 * account (451) skipped, and what is already on the device is neither fetched again nor deleted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LikedDownloadsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("downloads")
    private val tracksDir = File(context.filesDir, "tracks")

    /** The files fetched, in order: "<account's login>/<track>". */
    private val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val atOnce = java.util.concurrent.atomic.AtomicInteger()
    private val mostAtOnce = java.util.concurrent.atomic.AtomicInteger()
    private val files = Interceptor { chain ->
        mostAtOnce.accumulateAndGet(atOnce.incrementAndGet(), ::maxOf)
        Thread.sleep(5)
        fetched += chain.request().url.encodedPath.removePrefix("/")
        atOnce.decrementAndGet()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(ByteArray(64) { 7 }.toResponseBody("audio/mpeg".toMediaType())).build()
    }

    /** What was asked of the service for a link: "<login>/<track>". */
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val refusedByService = mutableSetOf<AccountId>()
    private val offered = mutableMapOf<AccountId, StreamQuality>()
    private var onResolve: suspend (String, AccountId) -> Unit = { _, _ -> }

    private fun login(account: AccountId) = if (account == f.idA) "anna" else "boris"

    private val resolver = DownloadResolver { id, account ->
        asked += "${login(account)}/$id"
        onResolve(id, account)
        if (account in refusedByService) {
            DownloadLink.Refused
        } else {
            val quality = offered[account] ?: StreamQuality("mp3", 320)
            DownloadLink.Stream(ResolvedStream("https://files.example/${login(account)}/$id", quality, StreamQuality("mp3", 192)))
        }
    }

    private val settings = FakeSettingsRepository()
    private val blockedKeys = MutableStateFlow<Set<String>>(emptySet())
    private val plusGate = object : PlusGate {
        override val blocked: StateFlow<Set<String>> = blockedKeys
    }
    private val prefs = context.getSharedPreferences("downloads_runs_test", Context.MODE_PRIVATE)
    private val activity = DownloadActivity { prefs }

    /** B plays "compatible", A the best: different offers, so the upgrade asks both. */
    private var bCompatible = false
    private val soundMode = SoundMode(
        flowOf(false), {}, { true },
        object : AccountQualitySource {
            override fun chosen(account: String, metered: Boolean): Boolean? = (bCompatible && account == f.idB.value).takeIf { it }
            override fun isMetered() = false
        }
    )

    private lateinit var downloads: TrackDownloadManager
    private lateinit var liked: LikedDownloads
    private lateinit var items: ItemDownloads
    private lateinit var index: DownloadIndex
    private lateinit var cleanup: DownloadCleanup
    private val accounts = FakeDownloadAccounts()
    private val playbackCache = FakeCache()
    private val savedLikes = LikesReader { account -> LikesRead.Ok(f.library.likedIdsFlow(account).first()) }

    @Before
    fun setUp(): Unit = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        tracksDir.deleteRecursively()
        prefs.edit().clear().commit()
        f.clean()
        likes(a = listOf("1", "3"), b = listOf("2", "3"))
        index = inMemoryDownloadIndex(context)
        downloads = TrackDownloadManager(context, HttpOnlyClients(OkHttpClient.Builder().addInterceptor(files).build()), index = index)
        accounts.yandex = listOf(f.idA, f.idB)
        cleanup = cleanupOf(index, downloads, savedLikes, accounts, playbackCache, leaving = activity::isLeaving)
        items = ItemDownloads(
            index, downloads, cleanup, activity, accounts, plusGate, resolver, f.registry, f.jellyfinClients,
            ItemExpansion { null }, settings, PlaybackGate.Open, { true }, { }
        )
        liked = LikedDownloads(
            f.library, f.accountContext, downloads, resolver, soundMode, f.registry, settings,
            plusGate, activity, index, cleanup, items
        )
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        f.clean()
    }

    private suspend fun likes(a: List<String>, b: List<String>) {
        f.liked[f.a.uid] = a
        f.liked[f.b.uid] = b
        f.synced()
    }

    private suspend fun switches(a: Boolean, b: Boolean) {
        settings.setAccountAutoDownload(f.idA.value, a)
        settings.setAccountAutoDownload(f.idB.value, b)
    }

    private fun dto(id: String) = TrackDetailsDto(id = JsonPrimitive(id))

    private fun saved() = tracksDir.listFiles { file -> file.extension == "mp3" }.orEmpty().map { it.nameWithoutExtension }.sorted()

    private fun auto() = DownloadRequest(auto = true, sequence = activity.nextSequence())
    private fun manual(account: AccountId? = null) = DownloadRequest(account = account, sequence = activity.nextSequence())

    private fun file(id: String, quality: String? = null, owner: String? = null) {
        tracksDir.mkdirs()
        File(tracksDir, "$id.mp3").writeBytes(byteArrayOf(1, 2, 3))
        quality?.let { File(tracksDir, "$id.quality").writeText(it) }
        owner?.let { File(tracksDir, "$id.owner").writeText(it) }
        // What was there before this build: the backfill indexes it as the app does at its start
        runBlocking { backfillOf(index, downloads, savedLikes, accounts).run() }
    }

    // Row 16

    @Test
    fun anAutomaticRunDownloadsEveryAccountWithItsSwitchOnOneFilePerTrack() = runBlocking {
        switches(a = true, b = true)
        val done = liked.run(auto())

        assertEquals("the context's first; the shared track once", listOf("anna/1", "anna/3", "boris/2"), fetched.toList())
        assertEquals(listOf("1", "2", "3"), saved())
        assertEquals(DownloadOutcome(done = 3, failed = 0), done)
        assertEquals(1, mostAtOnce.get())
    }

    @Test
    fun theFirstRunAfterTheUpdateFollowsTheOldGlobalSwitchForEveryAccount() = runBlocking {
        settings.autoDownloadLikedTracks.value = true
        liked.run(auto())
        assertEquals(listOf("1", "2", "3"), saved())
    }

    @Test
    fun anAccountWithItsSwitchOffIsLeftAlone() = runBlocking {
        switches(a = true, b = false)
        liked.run(auto())
        assertEquals(listOf("1", "3"), saved())
        assertTrue(asked.none { it.startsWith("boris/") })
    }

    @Test
    fun aSyncThatFindsAnotherAccountsLikesChangedSaysSo(): Unit = runBlocking {
        val changed = java.util.concurrent.CopyOnWriteArrayList<AccountId>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { f.library.likesChanged.collect { changed += it } }
        f.library.syncLikes(f.idB)
        assertTrue("unchanged: nothing to follow", changed.isEmpty())
        // The revision moves with a write, as on the service
        // Liked on another device: the revision moves with a write, as on the service
        f.library.changeLike(dto("9"), true, f.idA) {}
        f.await("like") { f.writes().isNotEmpty() }
        f.liked[f.b.uid] = listOf("9", "2", "3")
        f.library.syncLikes(f.idB)
        assertEquals(listOf(f.idB), changed.toList())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    // Row 17

    @Test
    fun theSwitchOfTheOtherAccountAloneDownloadsItsLikes() = runBlocking {
        switches(a = false, b = true)
        liked.run(auto())
        assertEquals(listOf("boris/2", "boris/3"), fetched.toList())
    }

    // Row 15

    @Test
    fun downloadAllCoversEveryAccountWhateverTheSwitches() = runBlocking {
        switches(a = false, b = false)
        liked.run(manual())
        assertEquals(listOf("1", "2", "3"), saved())
    }

    @Test
    fun downloadAllSkipsAnAccountThePlusGateRefuses() = runBlocking {
        blockedKeys.value = setOf(f.idB.value)
        liked.run(manual())
        assertEquals(listOf("1", "3"), saved())
        assertTrue(asked.none { it.startsWith("boris/") })

        blockedKeys.value = setOf(f.idA.value, f.idB.value)
        asked.clear()
        assertEquals(DownloadOutcome(0, 0), liked.run(manual()))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aDownloadOfOneAccountTakesItsLikesOnly() = runBlocking {
        liked.run(manual(f.idB))
        assertEquals(listOf("boris/2", "boris/3"), fetched.toList())
    }

    // 451

    @Test
    fun aRefusedAccountIsAskedOnceAndSkippedAndTheSharedFileComesThroughAnother() = runBlocking {
        likes(a = listOf("1", "5", "3"), b = listOf("2", "3"))
        refusedByService += f.idA
        val done = liked.run(manual())

        assertEquals("one refusal is enough", listOf("anna/1"), asked.filter { it.startsWith("anna/") })
        assertEquals(listOf("boris/3", "boris/2"), fetched.toList())
        assertEquals(listOf("2", "3"), saved())
        assertEquals("a refusal is no failure to retry", 0, done.failed)
    }

    // Per item: progress, phase and Stop

    @Test
    fun progressAndPhaseAreReadPerItemAndTheOtherOneWaitsForItsTurn() = runBlocking {
        val seen = mutableListOf<Map<String, ItemState>>()
        onResolve = { _, _ -> seen += items.itemsNow().associateBy { it.origin.account } }
        liked.run(manual())

        // 1 (A), 3 (shared, A's origin is older), 2 (B)
        assertEquals(listOf(ItemPhase.RUNNING, ItemPhase.RUNNING, ItemPhase.IDLE), seen.map { it.getValue(f.idA.value).phase })
        assertEquals(listOf(ItemPhase.WAITING, ItemPhase.RUNNING, ItemPhase.RUNNING), seen.map { it.getValue(f.idB.value).phase })
        assertTrue("the one behind another says it waits for its turn", seen[0].getValue(f.idB.value).behindOthers)
        assertEquals(listOf(0, 1, 2), seen.map { it.getValue(f.idA.value).done })
        assertTrue(items.itemsNow().all { it.phase == ItemPhase.IDLE && it.firstRunEnded && it.done == it.total })
        assertNull(downloads.downloadProgress.value)
    }

    @Test
    fun stoppingOneAccountsLikesLeavesTheOthersAndTheSharedFile() = runBlocking {
        likes(a = listOf("1", "3"), b = listOf("2", "4", "3"))
        onResolve = { id, _ -> if (id == "1") items.stopLikes(listOf(f.idB)) }
        liked.run(manual())

        assertEquals("B's own are stopped, the shared one is A's too", listOf("anna/1", "anna/3"), fetched.toList())
        assertTrue("its first run is over", items.itemsNow().first { it.origin.account == f.idB.value }.firstRunEnded)

        // Asked again by the user: B's stopped songs are queued again
        onResolve = { _, _ -> }
        fetched.clear()
        liked.run(manual(f.idB))
        assertEquals(listOf("boris/2", "boris/4"), fetched.toList())
    }

    @Test
    fun aStoppedItemIsNotQueuedAgainBySyncsButByAppStartAndPull() = runBlocking {
        likes(a = listOf("1", "3"), b = listOf("2"))
        onResolve = { id, _ -> if (id == "1") items.stopLikes() }
        liked.run(manual())
        assertEquals(listOf("anna/1"), fetched.toList())

        onResolve = { _, _ -> }
        switches(a = true, b = true)
        liked.syncLikes(f.idA, LikesTrigger.CHANGED)
        items.drain()
        assertEquals("a likes sync queues nothing that was stopped", listOf("anna/1"), fetched.toList())

        items.requeue()
        items.drain()
        assertEquals("anna/1 anna/3 boris/2".split(" "), fetched.toList().let { listOf(it[0]) + it.drop(1).sorted() })
    }

    @Test
    fun anOlderBuildsCancelOfAnAccountStillLeavesItsQueuedRunDoingNothing() = runBlocking {
        val queued = manual(f.idB)
        prefs.edit().putLong("cancelled|" + f.idB.value, queued.sequence + 1).commit()
        val restarted = DownloadActivity { prefs }
        assertTrue("the numbers outlive the process", restarted.isCancelled(f.idB, queued.sequence))
        assertEquals(DownloadOutcome(0, 0), LikedDownloads(
            f.library, f.accountContext, downloads, resolver, soundMode, f.registry, settings, plusGate, restarted, index, cleanup, items
        ).run(queued))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun twoWorksNeverFetchSideBySide() = runBlocking {
        likes(a = listOf("1", "3", "5", "6"), b = listOf("2", "4", "7", "8"))
        listOf(manual(f.idA), manual(f.idB)).map { async(Dispatchers.IO) { liked.run(it) } }.awaitAll()
        assertEquals(8, fetched.size)
        assertEquals(1, mostAtOnce.get())
    }

    // Row 18

    @Test
    fun aNewLikeOfTheOtherAccountIsLookedUpInItsLikesAndFollowsItsSwitch() = runBlocking {
        switches(a = true, b = false)
        liked.run(DownloadRequest(account = f.idB, auto = true, trackId = "2"))
        assertTrue("B's switch is off", asked.isEmpty())

        switches(a = false, b = true)
        liked.run(DownloadRequest(account = f.idB, auto = true, trackId = "2"))
        assertEquals(listOf("boris/2"), fetched.toList())
    }

    @Test
    fun aSingleTrackQueuedByTheVersionBeforeIsTheContexts() = runBlocking {
        liked.run(DownloadRequest(trackId = "1"))
        assertEquals(listOf("anna/1"), fetched.toList())
    }

    // Row 19

    @Test
    fun aFileStaysWhileAnotherAccountLikesIt() = runBlocking {
        liked.run(manual())
        // As the heart does it: the account's own likes are already without the track
        liked.removeUnlessLiked("3", except = f.idA)
        liked.removeUnlessLiked("3", except = f.idB)
        assertEquals("each of them still likes it for the other", listOf("1", "2", "3"), saved())

        liked.removeUnlessLiked("1", except = f.idA)
        liked.removeUnlessLiked("2", except = f.idB)
        assertEquals(listOf("3"), saved())
    }

    @Test
    fun unlikingInEitherAccountKeepsASharedFileAndTheLastUnlikeRemovesIt(): Unit = runBlocking {
        liked.run(manual())
        val reactions = TrackReactions(
            f.library, RadioRepository(context), MutableStateFlow(LinkState.NONE),
            object : DislikeQueue {
                override fun onTrackDisliked(trackId: String, playingOnly: Boolean) = DislikeUndo(trackId)
                override fun undoDislike(undo: DislikeUndo) = Unit
            },
            object : ReactionDownloads {
                override suspend fun remove(trackId: String, by: AccountId) = liked.removeUnlessLiked(trackId, by)
                override suspend fun download(trackId: String, account: AccountId) = Unit
            },
            { f.registry.provider(it)?.favorites },
            { f.registry.provider(it) != null }
        )

        reactions.toggleLike(f.track("3"), f.idA)
        f.await("unliked in A") { f.writes().size == 1 }
        Thread.sleep(100)
        assertEquals("B likes it", listOf("1", "2", "3"), saved())

        reactions.toggleLike(f.track("3"), f.idB)
        f.await("unliked in B") { "3" !in saved() }
        assertEquals(listOf("1", "2"), saved())

        reactions.toggleLike(f.track("2"), f.idB)
        f.await("B's own") { saved() == listOf("1") }
    }

    @Test
    fun aTrackUnlikedWhileItIsFetchedIsNotKept() = runBlocking {
        onResolve = { id, _ ->
            if (id == "1") {
                f.library.changeLike(dto("1"), false, f.idA) {}
                // What a heart does (TrackReactions): the account's likes download lets the track go
                cleanup.unliked(f.idA, "1")
            }
        }
        liked.run(manual())
        assertEquals(listOf("2", "3"), saved())
    }

    @Test
    fun anAccountSigningOutGetsNothingMoreAndKeepsNoFile() = runBlocking {
        likes(a = listOf("1"), b = listOf("2", "4"))
        onResolve = { id, _ ->
            // The sign-out's own steps: nothing more is fetched for the account and its reasons go
            if (id == "2") {
                activity.leaving(listOf(f.idB))
                cleanup.removeAccount(f.idB)
            }
        }
        liked.run(manual())

        assertEquals("the file in flight for it is not kept, the next is not asked", listOf("1"), saved())
        assertEquals(listOf("anna/1", "boris/2"), asked.toList())
        activity.left(listOf(f.idB))
    }

    @Test
    fun theSignOutOfOneAccountKeepsWhatTheOtherLikes() = runBlocking {
        liked.run(manual())
        // The sign-out's own rule (D62), now that both accounts' files are here: B's reasons go, what A likes stays
        accounts.yandex = listOf(f.idA)
        cleanup.removeAccount(f.idB)
        assertEquals(listOf("1", "3"), saved())
    }

    // Row 20

    @Test
    fun theUpgradeCoversEveryAccountsLikesOneJobPerFileAndReplacesOnlyWithABetterCopy() = runBlocking {
        file("1", quality = "mp3:192")
        file("2", quality = "mp3:128")
        file("3", quality = "mp3:320")
        val done = liked.run(DownloadRequest(upgrade = true, sequence = activity.nextSequence()))

        assertEquals("one question per file", listOf("anna/1", "boris/2", "anna/3"), asked.toList())
        assertEquals("the best one stays", listOf("anna/1", "boris/2"), fetched.toList())
        assertEquals("mp3:320", File(tracksDir, "1.quality").readText())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(tracksDir, "3.mp3").readBytes())
        assertEquals(DownloadOutcome(3, 0), done)
    }

    @Test
    fun theUpgradeAsksAnotherAccountWhenItsSoundIsDifferent() = runBlocking {
        bCompatible = true
        offered[f.idA] = StreamQuality("mp3", 192)
        offered[f.idB] = StreamQuality("mp3", 320)
        file("3", quality = "mp3:192")
        liked.run(DownloadRequest(upgrade = true, sequence = activity.nextSequence()))

        assertEquals(listOf("anna/3", "boris/3"), asked.toList())
        assertEquals(listOf("boris/3"), fetched.toList())
    }

    // Upgrade of the app, and the offline mix

    @Test
    fun whatIsAlreadyOnTheDeviceIsNeitherFetchedAgainNorDeleted() = runBlocking {
        accounts.jellyfin = listOf(AccountId("jellyfin:srv:alex"))
        file("1", quality = "flac:1411")
        file("3")
        // Unliked on another device long ago, and a Jellyfin download with its owner
        file("77", quality = "mp3:320")
        file("ffee00", owner = "jellyfin:srv:alex")
        switches(a = true, b = true)
        liked.run(auto())

        assertEquals(listOf("boris/2"), fetched.toList())
        assertEquals(listOf("1", "2", "3", "77", "ffee00"), saved())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(tracksDir, "1.mp3").readBytes())
        assertEquals("flac:1411", File(tracksDir, "1.quality").readText())
        assertEquals(setOf("jellyfin:srv:alex"), downloads.ownersOf("ffee00"))
    }

    @Test
    fun theOfflineMixTakesTheAccountsDownloadedLikes() = runBlocking {
        liked.run(manual())
        // What the player's offline mix filters: the account's likes that are on disk
        val mix = f.library.likedTracksOf(f.idA).map { it.idString }.filter { downloads.isKnownDownloaded(it) }
        assertEquals(listOf("1", "3"), mix)
        assertFalse("2" in f.library.likedIdsOrNull(f.idA).orEmpty())
    }

    // 5a-6 steps 2 and 3: the downloads are in the index, and an unlike goes through the keep rule

    private fun members(account: AccountId): List<String> =
        runBlocking { index.locked { origin(account.value, org.tegro.yamp.data.cache.Downloads.LIKES, "")?.let { memberIds(it.id) }.orEmpty() } }

    @Test
    fun aRunMakesEveryLikerAMemberOfItsLikesDownloadAndRecordsWhatMayMoveIntoTheCache() = runBlocking {
        switches(a = true, b = true)
        liked.run(auto())

        assertEquals(listOf("1", "3"), members(f.idA))
        assertEquals(listOf("2", "3"), members(f.idB).sorted())
        val rows = index.rowsOf(listOf("1", "3")).associateBy { it.trackId }
        assertEquals("yandex:301|1|mp3-320", rows.getValue("1").cacheKey)
        assertEquals("Liked 1", rows.getValue("1").title)
        assertEquals("fetched through the account that had a stream", f.idA.value, rows.getValue("3").fetchAccount)
        assertEquals(setOf("1", "2", "3"), downloads.downloadedTrackIds.value)
    }

    @Test
    fun aLikedFileAlreadyOnTheDeviceBecomesAMemberWithoutAFetch() = runBlocking {
        likes(a = listOf("5"), b = listOf("6"))
        file("1", quality = "mp3:192")
        assertEquals("nobody held it when it was indexed", emptyList<String>(), members(f.idA))
        likes(a = listOf("1"), b = listOf("6"))
        switches(a = true, b = false)

        liked.run(manual(f.idA))

        assertEquals(emptyList<String>(), fetched.toList())
        assertEquals(listOf("1"), members(f.idA))
        assertEquals("the file and its quality are as they were", "mp3:192", File(tracksDir, "1.quality").readText())
    }

    @Test
    fun anUnlikeMovesTheFileIntoTheCacheUnlessAnotherAccountLikesIt() = runBlocking {
        switches(a = true, b = true)
        liked.run(auto())
        likes(a = listOf("3"), b = listOf("2", "3"))

        liked.removeUnlessLiked("1", f.idA)
        liked.removeUnlessLiked("3", f.idB)

        assertEquals(listOf("2", "3"), saved())
        assertEquals("moved, not deleted", listOf("1"), playbackCache.imported.map { it.trackId })
        assertEquals(f.idA.value, playbackCache.imported.single().account)
        assertEquals(listOf("3"), members(f.idA))
        assertEquals("3 is still in anna's likes download and B likes it", listOf("2"), members(f.idB))
    }

    @Test
    fun aFileUnlikedWhileItWasBeingFetchedIsNotKept() = runBlocking {
        switches(a = true, b = false)
        onResolve = { id, _ ->
            if (id == "1") {
                likes(a = listOf("3"), b = listOf("2", "3"))
                liked.reconcileLikes(f.idA)
            }
        }

        liked.run(auto())

        assertEquals(listOf("3"), saved())
        assertTrue("a file still being fetched is discarded, not moved into the cache", playbackCache.imported.isEmpty())
    }

    @Test
    fun aFreshLikesListTakesWhatLeftItOutOfTheLikesDownload() = runBlocking {
        switches(a = true, b = true)
        liked.run(auto())
        likes(a = listOf("3"), b = listOf("2", "3"))

        liked.reconcileLikes(f.idA)

        assertEquals(listOf("3"), members(f.idA))
        assertEquals(listOf("2", "3"), saved())
        assertEquals(listOf("1"), playbackCache.imported.map { it.trackId })
    }
}
