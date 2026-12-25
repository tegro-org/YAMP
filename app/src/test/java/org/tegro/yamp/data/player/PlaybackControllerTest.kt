package org.tegro.yamp.data.player

import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.tegro.yamp.domain.repository.PlaybackFailure
import org.tegro.yamp.data.player.TrackSnapshot
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.tegro.yamp.R
import org.tegro.yamp.data.cache.CacheDatabase
import org.tegro.yamp.data.provider.yandex.cache.PlaybackSnapshot
import org.tegro.yamp.data.provider.yandex.cache.PlaybackStateStore
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.diagnostics.DiagnosticLog
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.data.provider.yandex.toYandexTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.data.history.ListeningHistory
import org.tegro.yamp.data.network.NetworkMonitor
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.player.fakes.FakePlayerRepository
import org.tegro.yamp.data.player.fakes.FakePlayerRepository.Call
import org.tegro.yamp.data.player.fakes.FakeSettingsRepository
import org.tegro.yamp.data.player.fakes.FakeTrackUrlResolver
import org.tegro.yamp.data.player.fakes.TestThreadMain
import org.tegro.yamp.data.provider.yandex.queue.LegacySessionImport
import org.tegro.yamp.data.queue.QueueManager
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridge
import org.tegro.yamp.data.queue.RoomQueueStore
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.presentation.main.playingLiked
import org.tegro.yamp.widget.WidgetActionReceiver
import org.tegro.yamp.widget.WidgetStateHub
import org.tegro.yamp.widget.pressWidgetButton
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.RadioSeed
import org.tegro.yamp.domain.queue.RadioTarget
import org.tegro.yamp.domain.queue.RepeatMode
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/**
 * The controller with a fake engine and a fake resolver over the real queue manager and Room: what it asks
 * the engine to do for a play, a skip, a failure, a queue edit, a switch and a restored session. The queue
 * operations run one after another on the controller's scope, so every test waits for them ([settle]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaybackControllerTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    /** What the service was asked, as "METHOD path" — the rotor requests of the radio tests. */
    private val requests = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Rotor stations that answer, by station id, with these track ids per batch (one batch per request). */
    private val stations = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<List<String>>>()

    /**
     * The service is never reached: every request is refused, which the wave and the feedback survive — except
     * the station tracks the radio tests set up in [stations].
     */
    private val client = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath.removePrefix("/").replace("%3A", ":")
            requests += "${request.method} $path"
            val station = Regex("rotor/station/(.+)/tracks").find(path)?.groupValues?.get(1)
            val batch = station?.let { id -> stations[id]?.let { synchronized(it) { it.removeFirstOrNull() } } }
            val (code, body) = if (batch != null) 200 to stationBody(batch) else 404 to """{"error":{"name":"not-found","message":""}}"""
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    ).build()

    private fun stationBody(ids: List<String>): String = ids.joinToString(",", """{"result":{"sequence":[""", """],"batchId":"b"}}""") { id ->
        resolver.urls[id] = resolver.url(id)
        """{"track":{"id":"$id","title":"Track $id","artists":[{"id":"a$id","name":"Artist $id"}],"durationMs":200000},"liked":false}"""
    }

    private val api = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(client)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    private val auth = FakeAuthRepository()
    private val settings = FakeSettingsRepository()
    private val engine = FakePlayerRepository(context)
    private val nextFetch = org.tegro.yamp.data.player.fakes.FakeNextTrackFetch()
    /** The Playback cache's index: a test makes tracks complete in it ([FakePlaybackCache.put]). */
    private val cache = org.tegro.yamp.data.player.fakes.FakePlaybackCache()
    /** What each account has downloaded (the offline mix): a test sets a list per account key. */
    private val downloaded = org.tegro.yamp.data.player.fakes.FakeOfflineDownloads()
    private val resolver = FakeTrackUrlResolver()
    private val store = PlaybackStateStore(context, json)
    /**
     * The queues' database, in memory and on the calling thread: a queue operation then runs to its end
     * before the call returns (the controller's scope is unconfined here), as every assertion below expects.
     */
    private val db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java)
        .allowMainThreadQueries()
        .setQueryExecutor { it.run() }
        .setTransactionExecutor { it.run() }
        .build()
    private val cacheManager = PlaylistCacheManager(context, json)

    // The controller's scope is Dispatchers.Main.immediate: here the test thread, so every call runs to its end
    // at once, and whatever resumes on another thread comes back to it ([TestThreadMain])
    private val time = UnconfinedTestDispatcher()
    private val dispatcher = TestThreadMain(time)

    /** Moves the controller's clock (its delays run on [time]). */
    private fun passes(ms: Long) {
        time.scheduler.advanceTimeBy(ms)
        time.scheduler.runCurrent()
    }
    private val dispatchers = object : DispatcherProvider {
        override val main get() = dispatcher
        override val io get() = dispatcher
        override val default get() = dispatcher
    }
    private val managerScopes = mutableListOf<CoroutineScope>()

    @Before
    fun setUp() {
        dispatcher.bindToCurrentThread()
        Dispatchers.setMain(dispatcher)
        // Robolectric's default network carries no capabilities: without this the controller believes it is offline
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val internet = ShadowNetworkCapabilities.newInstance()
        // addCapability is hidden from the SDK stubs the tests compile against, but present in Robolectric's framework
        NetworkCapabilities::class.java.getMethod("addCapability", Int::class.javaPrimitiveType)
            .invoke(internet, NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, internet)
    }

    private val controllers = mutableListOf<PlaybackController>()
    private val playRequests = PlayRequests()

    /** The Plus gate over this test's accounts and settings: nothing is refused until an account's answer says "no Plus" (D101). */
    private val plusGate by lazy { org.tegro.yamp.data.account.AccountPlusGate(auth, settings) }

    /** "Sign in again" (D126): nothing is locked until a test locks it. */
    private val signInGate = org.tegro.yamp.data.player.fakes.FakeSignInGate()

    // region Sign in again (D126): every way to start refuses a locked account

    @Test
    fun aPauseWhileAPlayWaitsForTheTokenWins() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        controller.pause()
        engine.calls.clear()
        signInGate.ready.value = false

        controller.play()
        controller.pause()
        signInGate.ready.value = true
        controller.settle()

        assertTrue("$engine.calls", engine.calls.none { it.name in setOf("playTrack", "resume") })
    }

    @Test
    fun aPlayThatWaitedForTheTokenStarts() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        controller.pause()
        engine.calls.clear()
        signInGate.ready.value = false

        controller.play()
        signInGate.ready.value = true
        controller.settle()

        assertTrue("$engine.calls", engine.calls.any { it.name in setOf("playTrack", "resume") })
    }

    /** A head unit's cold start: the pick, the browse and the search come while the token is still being read. */
    @Test
    fun theCarWaitsForATokenStillBeingRead() = kotlinx.coroutines.test.runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val tree = carTree(controller())
        signInGate.lock(anna)
        signInGate.ready.value = false

        val pick = async { tree.resolveStart("n|WAVE|${anna.value}|") }
        val browse = async { tree.children("queues") }
        val search = async { tree.search("x") }
        assertFalse(pick.isCompleted || browse.isCompleted || search.isCompleted)
        signInGate.locked.value = emptySet()
        signInGate.ready.value = true

        assertFalse(tree.needsSignIn(pick.await()?.account))
        browse.await()
        search.await()
    }

    @Test
    fun anUnlockedAccountsNodesAreToBeReadAgain() = kotlinx.coroutines.test.runTest(kotlinx.coroutines.test.UnconfinedTestDispatcher()) {
        val tree = carTree(controller())
        signInGate.lock(anna)

        val nodes = async { tree.unlockedNodes.first() }
        signInGate.locked.value = emptySet()

        assertEquals(2, nodes.await().size)
        assertTrue(nodes.await().last().contains(anna.value))
    }

    @Test
    fun aLockedAccountStartsNothingByPlayNextPrevEntryOrList() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        controller.pause()
        engine.calls.clear()
        signInGate.lock(anna)

        controller.play()
        controller.playNext()
        controller.playPrev()
        controller.playEntry(controller.activeQueue.value!!.entries.first().entryId)
        controller.playFromCar(anna, playlist("4"), "4", PlaylistSource.SEARCH)
        controller.playMyVibeOf(anna)
        controller.settle()
        passes(100)

        assertTrue("no engine start of any kind: $engine.calls", engine.calls.none { it.name in setOf("playTrack", "resume", "prepareNextTrack") })
        assertTrue(signInGate.told.isNotEmpty() && signInGate.told.all { it == anna })
        assertEquals("the queue keeps its track", "2", controller.currentTrack.value?.ref?.id)
    }

    /** The badge of a lossless download, and how the engine was asked to start it. */
    private fun startOfALosslessDownload(compatible: Boolean): Pair<String?, Boolean> {
        val controller = controller()
        val tracks = playlist("1")
        resolver.copies += "1"
        resolver.losslessCopies += "1"
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 192)
        if (compatible) resolver.compatibleAccounts += anna

        controller.playFromCar(anna, tracks, "1", PlaylistSource.SEARCH)
        controller.settle()

        return controller.streamQuality.value to (engine.played.single().crossfade == true)
    }

    @Test
    fun aLosslessDownloadIsStreamedForAnAccountOfCompatibleSoundTheSameWay() {
        val (badge, crossfade) = startOfALosslessDownload(compatible = true)

        assertEquals("the stream's badge: the file would be silent", context.getString(org.tegro.yamp.R.string.quality_stream, "MP3", 192), badge)
        assertTrue("started as any pick", crossfade)
    }

    @Test
    fun aLosslessDownloadPlaysFromTheFileForAnAccountOfBestSound() {
        val (badge, crossfade) = startOfALosslessDownload(compatible = false)

        assertEquals(context.getString(org.tegro.yamp.R.string.quality_offline), badge)
        assertTrue(crossfade)
    }

    @Test
    fun aDownloadedFileOfALockedAccountDoesNotPlay() {
        val controller = controller()
        val tracks = playlist("1", "2")
        resolver.copies += "1"
        signInGate.lock(anna)

        controller.playFromCar(anna, tracks, "1", PlaylistSource.SEARCH)
        controller.settle()

        assertTrue(engine.calls.none { it.name in setOf("playTrack", "resume", "prepareNextTrack") })
    }

    @Test
    fun aTrackPlayingWhenItsTokenIsRejectedStops() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        assertTrue(engine.isPlaying.value)

        signInGate.lock(anna)
        controller.settle()

        assertFalse(engine.isPlaying.value)
        assertEquals("2", controller.currentTrack.value?.ref?.id)
        assertEquals(anna, signInGate.told.firstOrNull())
    }

    @Test
    fun aHistoryRowOfALockedAccountIsNotPlayedByAnotherOne() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        val rock = org.tegro.yamp.domain.account.AccountId.yandex("2002")
        signInGate.lock(rock)

        controller.playNowKeepQueue(playlist("9").single(), rock)
        controller.settle()

        assertTrue(engine.calls.none { it.name in setOf("playTrack", "resume", "prepareNextTrack") })
        assertEquals(listOf(rock), signInGate.told.toList())
    }

    // endregion

    // region Ask before playing (D125)

    @Test
    fun playInTheSeveralAccountsSheetPlays() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val controller = controller()
        val request = StartRequest.list(
            listOf(StartList(anna, playlist("1", "2")), StartList(rockId, playlist("3"))), false, PlaylistSource.SEARCH, "Found"
        )
        val question = controller.asked(request)
        assertTrue(question.options.all { it.answer == StartAnswer.Play })

        controller.chose(StartChoice.Play, rockId)

        assertNull(controller.startQuestion.value)
        assertEquals(listOf("3"), controller.activeIds())
        assertEquals(resolver.url("3"), engine.played.last().url)
    }

    private fun songStart(tracks: List<Track>, id: String, account: org.tegro.yamp.domain.account.AccountId = anna) =
        StartRequest.song(account, tracks, tracks.first { it.idString == id }, PlaylistSource.SEARCH)

    private fun listStart(tracks: List<Track>, shuffle: Boolean = false, account: org.tegro.yamp.domain.account.AccountId = anna) =
        StartRequest.list(listOf(StartList(account, tracks)), shuffle, PlaylistSource.LIBRARY, "Night Drive")

    private fun PlaybackController.activeIds() = activeQueue.value!!.tracks.map { it.ref.id }

    private fun PlaybackController.asked(request: StartRequest): StartQuestion {
        requestStart(request)
        settle()
        return checkNotNull(startQuestion.value) { "no question" }
    }

    private fun PlaybackController.chose(choice: StartChoice, account: org.tegro.yamp.domain.account.AccountId = anna) {
        chooseStart(account, choice)
        settle()
    }

    @Test
    fun aSongTapWithNoQueueStartsThatSongAloneWithoutAQuestion() {
        val controller = controller()

        controller.requestStart(songStart(playlist("1", "2", "3"), "2"))
        controller.settle()

        assertNull(controller.startQuestion.value)
        assertEquals(listOf("2"), controller.activeIds())
        assertEquals(resolver.url("2"), engine.played.last().url)
        assertTrue("the player may open", playRequests.starts.value != null)
    }

    @Test
    fun cancelWritesNothingAndOpensNoPlayer() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        val before = controller.activeQueue.value
        val queues = controller.queues.value

        assertTrue(controller.asked(songStart(playlist("7", "8"), "8")).option.answer is StartAnswer.Here)
        controller.cancelStart()
        controller.settle()

        assertNull(controller.startQuestion.value)
        assertEquals(before, controller.activeQueue.value)
        assertEquals(queues, controller.queues.value)
        assertTrue(engine.calls.none { it.name == "playTrack" })
        assertNull(playRequests.starts.value)
    }

    @Test
    fun playNowKeepsEveryOldEntryAndAddsOnlyTheTappedSong() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))

        controller.asked(songStart(playlist("7", "8"), "8"))
        controller.chose(StartChoice.PlayNow)

        assertEquals(listOf("1", "2", "8", "3"), controller.activeIds())
        assertEquals("8", controller.currentTrack.value?.ref?.id)
        assertTrue(playRequests.starts.value != null)
    }

    @Test
    fun replaceLeavesOnlyTheTappedSong() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        val id = controller.activeQueue.value!!.queue.id

        controller.asked(songStart(playlist("7", "8"), "8"))
        controller.chose(StartChoice.Replace)

        assertEquals(id, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("8"), controller.activeIds())
    }

    @Test
    fun theSameListIsPlayedFromTheTappedSongWithNothingAdded() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        val entries = controller.activeQueue.value!!.entries

        controller.requestStart(songStart(playlist("1", "2", "3"), "3"))
        controller.settle()

        assertNull(controller.startQuestion.value)
        assertEquals(entries, controller.activeQueue.value!!.entries)
        assertEquals("3", controller.currentTrack.value?.ref?.id)
    }

    @Test
    fun aShuffleOfTheSameListShufflesItInPlace() {
        val controller = controller()
        val tracks = playlist("1", "2", "3", "4", "5")
        controller.playing("2", tracks)
        val ids = controller.activeQueue.value!!.entries.map { it.entryId }.toSet()

        controller.requestStart(listStart(tracks, shuffle = true))
        controller.settle()

        assertNull(controller.startQuestion.value)
        val now = controller.activeQueue.value!!
        assertEquals(ids, now.entries.map { it.entryId }.toSet())
        assertEquals(now.entries.first().entryId, now.cursorEntry?.entryId)
        assertFalse("the queue's mode is not changed", now.queue.shuffle)
        assertEquals("the order they went in stays", tracks.map { it.ref }, now.entries.sortedBy { it.originalPosition }.map { it.ref })
    }

    @Test
    fun aWaveCannotTakeItSoItAsksAndANewQueueTakesTheListsName() {
        val queues = manager()
        val controller = controller(queueManager = queues)
        controller.playMyVibeOf(anna)
        controller.settle()
        val wave = controller.activeQueue.value!!.queue
        assertEquals(QueueKind.WAVE, wave.kind)
        await { queues.appendFetched(wave.id, playlist("w1", "w2")) }

        val question = controller.asked(listStart(playlist("7", "8")))
        assertEquals(StartWhy.WAVE, (question.option.answer as StartAnswer.Elsewhere).why)
        controller.chose(StartChoice.NewQueue)

        assertEquals("Night Drive", controller.activeQueue.value!!.queue.name)
        assertEquals(listOf("7", "8"), controller.activeIds())
        assertEquals("the wave keeps its tracks", listOf("w1", "w2"), controller.contentsOf(wave.id))
    }

    @Test
    fun theQuestionClosesWhenTheCurrentQueueChanges() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        controller.asked(songStart(playlist("7"), "7"))

        controller.createQueue("Other", anna.value)
        controller.settle()
        assertTrue("another queue made: the current one is the same", controller.startQuestion.value != null)
        controller.switchQueue(controller.queues.value.first { it.queue.name == "Other" }.queue.id)
        controller.settle()

        assertNull(controller.startQuestion.value)
    }

    @Test
    fun theQuestionClosesWhenItsAccountSignsOut() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        controller.asked(songStart(playlist("7"), "7"))

        controller.leaveAccount(anna)

        assertNull(controller.startQuestion.value)
        controller.accountLeft(anna)
    }

    @Test
    fun anAccountLockedWhileTheSheetIsOpenStartsNothingAtTheChoice() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        controller.pause()
        controller.asked(songStart(playlist("7"), "7"))
        engine.calls.clear()
        signInGate.lock(anna)

        controller.chose(StartChoice.Replace)

        assertEquals(listOf("1", "2", "3"), controller.activeIds())
        assertTrue(engine.calls.none { it.name == "playTrack" })
    }

    // endregion

    @Test
    fun aChartStartIsTheFirstYandexAccountsAndAListIsNotAskedAboutWithNoQueue() {
        val controller = controller()

        controller.requestChartStart(playlist("1", "2"), song = null, shuffle = false, name = "Hits")
        controller.settle()

        assertEquals(anna.value, controller.activeQueue.value!!.queue.account)
        assertEquals(listOf("1", "2"), controller.activeIds())
    }

    @Test
    fun playInPutsTheSongAfterThatQueuesPlaceAndMakesItCurrent() {
        val queues = manager()
        val controller = controller(queueManager = queues)
        val own = await { queues.create("Solo", account = anna.value) }
        await { queues.appendTo(own.id, playlist("1", "2")) }
        controller.playMyVibeOf(anna)
        controller.settle()
        await { queues.appendFetched(controller.activeQueue.value!!.queue.id, playlist("w1")) }

        val question = controller.asked(songStart(playlist("7"), "7"))
        assertEquals(listOf(own.id), (question.option.answer as StartAnswer.Elsewhere).queues.map { it.queueId })
        controller.chose(StartChoice.PlayIn(own.id))

        assertEquals(own.id, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("7", "1", "2"), controller.activeIds())
        assertEquals("7", controller.currentTrack.value?.ref?.id)
    }

    // region The car queue (§4.4)

    @Test
    fun aCarStartReplacesTheCurrentOwnQueueOfTheSameAccount() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        val id = controller.activeQueue.value!!.queue.id

        controller.playFromCar(anna, playlist("7", "8"), "8", PlaylistSource.SEARCH)
        controller.settle()

        assertEquals(id, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("7", "8"), controller.activeIds())
        assertEquals(1, controller.queues.value.size)
    }

    @Test
    fun aCarStartThatTheCurrentQueueCannotTakeUsesOneCarQueueAndTouchesNoOther() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        val own = controller.activeQueue.value!!.queue.id
        controller.playMyVibeOf(anna)
        controller.settle()

        controller.playFromCar(anna, playlist("7", "8"), null, PlaylistSource.SEARCH)
        controller.settle()
        val car = controller.activeQueue.value!!.queue
        assertEquals(context.getString(R.string.queue_car_name), car.name)
        controller.playMyVibeOf(anna)
        controller.settle()
        controller.playFromCar(anna, playlist("9"), null, PlaylistSource.SEARCH)
        controller.settle()

        assertEquals("the car queue again", car.id, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("9"), controller.activeIds())
        assertEquals(listOf("1", "2", "3"), controller.contentsOf(own))
    }

    @Test
    fun eachEditReleasesTheCarQueue() {
        val edits: List<Pair<String, (PlaybackController, Long) -> Unit>> = listOf(
            "rename" to { c, id -> c.renameQueue(id, "Mine") },
            "add to queue" to { c, id -> c.addToQueue(id, playlist("5"), anna) },
            "add to end" to { c, _ -> c.addToEnd(playlist("5"), anna); Unit },
            "play next" to { c, _ -> c.enqueueNext(track("5"), anna) },
            "remove" to { c, _ -> c.removeEntry(c.activeQueue.value!!.entries.last().entryId) },
            "reorder" to { c, _ -> c.activeQueue.value!!.entries.let { c.moveEntry(it[2].entryId, it[1].entryId) } },
            "clear" to { c, id -> c.clearQueue(id) },
            "replace from a screen" to { c, _ -> c.asked(songStart(playlist("5"), "5")); c.chose(StartChoice.Replace) },
            "play now from a screen" to { c, _ -> c.asked(songStart(playlist("5"), "5")); c.chose(StartChoice.PlayNow) }
        )
        for ((name, edit) in edits) {
            val queues = manager()
            val controller = controller(queueManager = queues)
            controller.playMyVibeOf(anna)
            controller.settle()
            controller.playFromCar(anna, playlist("1", "2", "3"), null, PlaylistSource.SEARCH)
            controller.settle()
            val car = controller.activeQueue.value!!.queue.id
            assertEquals(name, car, await { queues.carQueue(anna.value, "Car") })

            edit(controller, car)
            controller.settle()

            assertNull(name, await { RoomQueueStore(db).carQueueId(anna.value) })
        }
    }

    @Test
    fun playingShufflingAndRepeatAreNotEdits() {
        val queues = manager()
        val controller = controller(queueManager = queues)
        controller.playFromCar(anna, playlist("1", "2", "3"), null, PlaylistSource.SEARCH)
        controller.settle()
        controller.playMyVibeOf(anna)
        controller.settle()
        controller.playFromCar(anna, playlist("4", "5"), null, PlaylistSource.SEARCH)
        controller.settle()
        val car = controller.activeQueue.value!!.queue.id

        controller.setShuffle(true)
        controller.setRepeat(RepeatMode.ONE)
        controller.playNext()
        controller.settle()

        assertEquals(car, await { RoomQueueStore(db).carQueueId(anna.value) })
    }

    @Test
    fun playNextOfAListWithNoCurrentQueueNeverOverwritesOne() {
        val queues = manager()
        val full = await { queues.create("Full", account = anna.value) }
        await { queues.appendTo(full.id, playlist("1", "2")) }
        val controller = controller(queueManager = queues)
        await { queues.leave(null) }

        await { controller.playNextTracks(playlist("7"), anna).await() }
        controller.settle()

        assertNotEquals(full.id, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("1", "2"), controller.contentsOf(full.id))
    }

    // endregion

    /** The signed-in account's answer from the server: no Plus. */
    private fun withoutPlus() {
        val driver = auth.allAccounts.value.first().copy(hasPlus = false, plusCheckedAt = 5_000L)
        auth.allAccounts.value = listOf(driver)
    }

    @After
    fun tearDown() {
        // Nothing may still touch Dispatchers.Main while it is reset
        await { controllers.forEach { it.shutdown() } }
        // The cache database outlives a test: the lists a test saved for the two accounts are not the next one's
        forgetSavedLists()
        managerScopes.forEach { it.cancel() }
        db.close()
        Dispatchers.resetMain()
    }

    /** A queue manager over this test's database, as the controller and the tests see the queues. */
    private fun manager(): QueueManager {
        val scope = CoroutineScope(SupervisorJob() + dispatcher).also { managerScopes += it }
        return QueueManager(RoomQueueStore(db), QueueTrackBridge(db.dao(), json), scope, dispatchers)
    }

    /** The listening history over this test's database, written as the controller reports sound. */
    private val history by lazy {
        val scope = CoroutineScope(SupervisorJob() + dispatcher).also { managerScopes += it }
        ListeningHistory(db.historyDao(), QueueTrackBridge(db.dao(), json), settings, scope, dispatchers) { 1_700_000_000_000L }
    }

    /** The user's account order (D90), as Settings → Accounts keeps it. Its file is opened here: [SignedInAccounts]
     * may still write on its own thread after the test's Context is gone. */
    private val accountOrderPrefs = context.getSharedPreferences("controller_account_order", android.content.Context.MODE_PRIVATE)
    private val accountOrder = org.tegro.yamp.data.account.AccountOrderStore { accountOrderPrefs }

    private fun noJellyfin() = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
        context.getSharedPreferences("controller_no_jellyfin", android.content.Context.MODE_PRIVATE)
    }

    /** A controller on the real stores of this test's app, with its saved session (if any) already loaded. */
    private fun controller(
        engine: FakePlayerRepository = this.engine,
        queueManager: QueueManager = manager(),
        clients: org.tegro.yamp.data.network.YandexClients = FixedYandexClients(api),
        journal: PlaybackJournal = PlaybackJournal(now = { 0L }),
        jellyfin: org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore? = null,
        otherStreams: (org.tegro.yamp.domain.account.AccountId) -> org.tegro.yamp.domain.provider.StreamResolver? = { null },
        audioRouter: AudioRouterWatch = AudioRouterWatch.None,
        local: org.tegro.yamp.data.provider.local.LocalAccountStore? = null,
        localPlayback: LocalPlayback = LocalPlayback.None,
        plusGate: org.tegro.yamp.data.account.PlusGate = this.plusGate,
        ahead: AheadCache = AheadCache.None,
        offlineDownloads: org.tegro.yamp.data.download.OfflineDownloads = this.downloaded,
        signInGate: org.tegro.yamp.data.account.SignInGate = this.signInGate
    ): PlaybackController {
        val legacyImport = LegacySessionImport(store, cacheManager, RoomQueueStore(db), QueueTrackBridge(db.dao(), json))
        val signedIn = org.tegro.yamp.data.account.SignedInAccounts(auth, jellyfin ?: noJellyfin(), accountOrder, local)
        val controller = PlaybackController(
            context, clients, auth, engine,
            TrackDownloadManager(context, HttpOnlyClients(client)), resolver, cacheManager, org.tegro.yamp.data.provider.radio.FmRadio(context, RadioRepository(context)),
            queueManager, legacyImport, db.dao(),
            settings, NetworkMonitor(context), cache,
            journal, DiagnosticLog(context, settings), history,
            org.tegro.yamp.data.account.AccountContext(auth, queueManager, jellyfin, local, signedIn, plusGate, signInGate),
            signedIn,
            playRequests,
            org.tegro.yamp.data.provider.StreamResolvers { account ->
                account?.let(otherStreams) ?: org.tegro.yamp.data.provider.yandex.YandexStreamResolver(resolver, dispatchers, { null }, account)
            },
            nextFetch,
            audioRouter,
            localPlayback,
            plusGate,
            ahead,
            offlineDownloads,
            signInGate
        )
        controllers += controller
        await { controller.awaitRestoredSession() }
        return controller
    }

    private fun <T> await(block: suspend () -> T): T = dispatcher.await(block = block)

    /** The queue operations asked for so far have run: the engine calls and the derived flows are settled. */
    private fun PlaybackController.settle() = await { awaitQueueIdle() }

    private fun dto(id: String) = TrackDetailsDto(
        id = JsonPrimitive(id),
        title = "Track $id",
        artists = listOf(ArtistDto(id = JsonPrimitive("a$id"), name = "Artist $id")),
        durationMs = 200_000
    )

    private fun track(id: String): Track = dto(id).toTrack()

    /** Tracks by id, each with a stream link the resolver knows. */
    private fun playlist(vararg ids: String): List<Track> {
        ids.forEach { resolver.urls[it] = resolver.url(it) }
        return ids.map(::track)
    }

    /** Starts [id] from a library queue, lets it sound and forgets the engine calls so far. */
    private fun PlaybackController.playing(id: String, queue: List<Track>) {
        playTrack(id, queue, PlaylistSource.LIBRARY)
        settle()
        engine.sounds()
        engine.calls.clear()
    }

    private val List<Track>.ids get() = map { it.idString }

    @Test
    fun aJellyfinPagePlaysInItsAccountsQueueThroughItsOwnResolverAndYandexStaysAsItWas() {
        // step 23: the tracks of a Jellyfin page resolve through that account's resolver, in its own queue (D84)
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("controller_jellyfin", android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        val asked = mutableListOf<String>()
        val jellyfinStreams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> {
                asked += track.value
                return org.tegro.yamp.domain.provider.Outcome.Ok(
                    org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal", headers = mapOf("Authorization" to "MediaBrowser Token=\"t0k\""))
                )
            }
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
        }
        val controller = controller(jellyfin = store, otherStreams = { account -> jellyfinStreams.takeIf { account == home.id } })
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        val album = listOf("j1", "j2").map { id ->
            Track(ref = refs.track(id), title = "Song $id", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        }

        controller.playFromCar(home.id, album, "j1", PlaylistSource.SEARCH)
        controller.settle()

        assertEquals(listOf(refs.track("j1").value), asked.take(1))
        assertEquals("http://10.0.2.2:8096/Audio/j1/universal", engine.played.last().url)
        assertEquals("the page plays in the Jellyfin account's own queue", home.id.value, controller.activeQueue.value?.queue?.account)

        // A Yandex queue afterwards resolves through the Yandex resolver as before
        val yandex = playlist("1", "2")
        controller.playTrack("1", yandex, PlaylistSource.LIBRARY)
        controller.settle()
        assertEquals(resolver.url("1"), engine.played.last().url)
        assertNotEquals("Yandex tracks left the Jellyfin queue", home.id.value, controller.activeQueue.value?.queue?.account)
        assertTrue("no Yandex track was asked of the Jellyfin resolver", asked.all { it.startsWith("jellyfin@srv1:") })
    }


    // region The Plus gate (D101)

    @Test
    fun aQueueOfAnAccountWithoutPlusStartsNothingAndIsNotCleared() {
        withoutPlus()
        val journal = PlaybackJournal(now = { 0L })
        val refused = mutableListOf<String>()
        val controller = controller(journal = journal)
        CoroutineScope(SupervisorJob() + dispatcher).also { managerScopes += it }.launch { controller.plusRefused.collect { refused += it } }

        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        assertTrue("nothing was handed to the engine", engine.played.isEmpty())
        assertEquals("the message bar is told which account", listOf("driver"), refused)
        assertTrue(journal.state.value.events.any { it.kind == PlaybackJournal.Kind.STOP && it.detail == "no-plus" })
        // A refusal is not a failure: no skip, no retry
        assertFalse("next" in engine.names)

        controller.play()
        controller.settle()
        assertTrue("Play of a refused account starts nothing either", engine.played.isEmpty())
    }

    @Test
    fun theDeveloperOptionLiftsTheGateAndTurningItOffBringsItBack() {
        withoutPlus()
        settings.allowYandexWithoutPlus.value = true
        val controller = controller()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        assertEquals(listOf("1"), engine.played.map { it.trackId })

        engine.sounds()
        settings.allowYandexWithoutPlus.value = false
        assertTrue("the option off: what played pauses", "pause" in engine.names)
    }

    @Test
    fun anAnswerThatFlipsMidPlayPausesAndKeepsTheQueue() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        val list = playlist("1", "2", "3")
        controller.playing("2", list)

        auth.updatePlus("1001", hasPlus = false, checkedAt = 9_000L)

        assertEquals("paused where it was", listOf("pause"), engine.names)
        assertEquals("the queue is not cleared", list.ids, controller.currentPlaylist.value.ids)
        assertEquals("2", controller.currentTrack.value?.idString)
        assertTrue(journal.state.value.events.any { it.kind == PlaybackJournal.Kind.STOP && it.detail == "no-plus" })
    }

    @Test
    fun mediaSessionResumptionReturnsNothingForAnAccountWithoutPlus() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        engine.isPlaying.value = false
        assertTrue("with Plus it resumes", await { controller.prepareResumption(startPlayback = false) } != null)

        auth.updatePlus("1001", hasPlus = false, checkedAt = 9_000L)
        engine.calls.clear()

        assertNull(await { controller.prepareResumption(startPlayback = true) })
        assertTrue("and starts nothing", engine.played.isEmpty())
    }

    @Test
    fun jellyfinAndFmKeepPlayingWhileAYandexAccountHasNoPlusAndYandexMusicIsRefused() {
        withoutPlus()
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_plus")
        val station = org.tegro.yamp.data.provider.radio.FmRadio(context, RadioRepository(context)).stations().first()

        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        assertEquals("Jellyfin plays", "http://10.0.2.2:8096/Audio/j1/universal", engine.played.last().url)

        engine.calls.clear()
        controller.playRadioStation(station)
        controller.settle()
        assertEquals("FM plays: the active queue is Jellyfin's", station.streamUrl, engine.played.last().url)

        // A Yandex list moves to the Yandex account's own queue, which is refused
        engine.calls.clear()
        controller.playTrack("1", playlist("1"), PlaylistSource.LIBRARY)
        controller.settle()
        assertTrue("its music does not start", engine.played.isEmpty())
    }

    /** FM and the standby have no queue and no gate (D76, D101); with a blocked account's queue active they are refused. */
    @Test
    fun fmNeedsNoQueueAndNoGateButIsRefusedWhileABlockedAccountsQueueIsActive() {
        withoutPlus()
        val manager = manager()
        val controller = controller(queueManager = manager)
        val station = org.tegro.yamp.data.provider.radio.FmRadio(context, RadioRepository(context)).stations().first()

        controller.playRadioStation(station)
        controller.settle()
        assertEquals("no queue, no gate", station.streamUrl, engine.played.last().url)

        val queue = await { manager.create("Main", account = anna.value) }
        controller.switchQueue(queue.id)
        controller.settle()
        engine.calls.clear()
        controller.playRadioStation(station)
        controller.settle()

        assertTrue("the active queue's account is the gate", engine.played.isEmpty())
    }


    @Test
    fun aRefusedSkipChangesNothing() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        auth.updatePlus("1001", hasPlus = false, checkedAt = 9_000L)
        engine.calls.clear()

        controller.playNext()
        controller.settle()
        controller.playPrev()
        controller.settle()

        assertTrue("no fade, no stop, no start: ${engine.names}", engine.calls.isEmpty())
        assertEquals("2", controller.currentTrack.value?.idString)
        assertFalse("not 'loading'", controller.isStarting.value)
    }

    @Test
    fun aListPlayedFromOneAccountsWaveNeverReplacesAnotherAccountsQueue() {
        val rockWithoutPlus = second.copy(hasPlus = false, plusCheckedAt = 5_000L)
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), rockWithoutPlus)
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.ensureWaveQueue(anna)
        controller.settle()
        val rockQueue = await { manager.create("Rock", account = rockId.value) }
        controller.addToQueue(rockQueue.id, playlist("7", "8"), rockId)
        controller.settle()
        controller.switchQueue(controller.queues.value.single { it.queue.kind == QueueKind.WAVE && it.queue.account == anna.value }.queue.id)
        controller.settle()

        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals("the refused account's queue is untouched", listOf("7", "8"), await { controller.peekQueue(rockQueue.id) }!!.tracks.ids)
        assertEquals("1", controller.currentTrack.value?.idString)
        assertEquals("the list went to Anna's own queue", anna.value, controller.activeQueue.value?.queue?.account)
    }

    @Test
    fun aRefusedListLeavesTheQueueItWouldHaveReplacedAsItWas() {
        withoutPlus()
        val manager = manager()
        val controller = controller(queueManager = manager)
        val mine = await { manager.create("Mine", account = anna.value) }
        controller.addToQueue(mine.id, playlist("7", "8"), anna)
        controller.switchQueue(mine.id)
        controller.settle()

        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(listOf("7", "8"), await { controller.peekQueue(mine.id) }!!.tracks.ids)
        assertTrue(engine.played.isEmpty())
    }

    @Test
    fun aYandexRadioIsNeverOwnedByAnotherProvidersAccount() {
        withoutPlus()
        val (controller, home, _) = jellyfinSetup("controller_jellyfin_radio")

        controller.startNewRadio(radioSeed("1"), home.id, keepHistory = false, track = null)
        controller.settle()

        assertTrue("no radio of a Yandex seed under Jellyfin", controller.queues.value.none { it.queue.kind == QueueKind.RADIO })
        assertTrue(engine.played.isEmpty())
    }

    /** The settings of a cold start: the developer option has not been read yet. */
    private class ColdSettings(
        inner: org.tegro.yamp.domain.repository.SettingsRepository,
        override val allowYandexWithoutPlus: kotlinx.coroutines.flow.Flow<Boolean>
    ) : org.tegro.yamp.domain.repository.SettingsRepository by inner

    /** A saved session of a known no-Plus account, the way a power-on finds it, and a gate whose option is still being read. */
    private fun coldStart(): Triple<PlaybackController, FakePlayerRepository, kotlinx.coroutines.flow.MutableSharedFlow<Boolean>> {
        val first = controller()
        first.playing("2", playlist("1", "2", "3"))
        first.persistNow()
        first.settle()
        withoutPlus()
        val option = kotlinx.coroutines.flow.MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
        val gate = org.tegro.yamp.data.account.AccountPlusGate(auth, ColdSettings(settings, option))
        assertTrue("a known no-Plus account is refused from the first moment", gate.blocks(anna))
        assertFalse(gate.isReady)
        val coldEngine = FakePlayerRepository(context)
        return Triple(controller(coldEngine, plusGate = gate), coldEngine, option)
    }

    @Test
    fun aPlayBeforeTheOptionIsReadWaitsForItAndIsRefusedWhenItIsOff() {
        val (controller, coldEngine, option) = coldStart()

        // The Play waits in the queue (its settle would wait for the option too), so the engine is looked at directly
        controller.play()
        assertTrue("nothing starts while the option is unknown", coldEngine.played.isEmpty())

        option.tryEmit(false)
        controller.settle()
        assertTrue("the known no-Plus account is refused", coldEngine.played.isEmpty())
    }

    @Test
    fun aPlayBeforeTheOptionIsReadStartsOnceItIsOn() {
        val (controller, coldEngine, option) = coldStart()

        controller.play()
        option.tryEmit(true)
        controller.settle()
        passes(100)
        assertEquals(listOf("2"), coldEngine.played.map { it.trackId })
    }

    @Test
    fun resumptionOfAKnownNoPlusAccountReturnsNothingEvenBeforeTheOptionIsRead() {
        val (controller, _, option) = coldStart()
        option.tryEmit(false)

        assertNull(await { controller.prepareResumption(startPlayback = true) })
    }

    // endregion

    /** A Jellyfin account on server "srv1" and a controller that resolves its tracks (steps 23–25). */
    private fun jellyfinSetup(
        prefs: String,
        resolved: (org.tegro.yamp.domain.queue.TrackRef) -> org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> = { track ->
            org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal"))
        },
        queues: QueueManager = manager(),
        midTrack: (Int?) -> org.tegro.yamp.domain.provider.MidTrackAction = { org.tegro.yamp.domain.provider.MidTrackAction.RESTART }
    ): Triple<PlaybackController, org.tegro.yamp.data.provider.jellyfin.JellyfinAccount, List<Track>> {
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences(prefs, android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> = resolved(track)
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
            override fun midTrackAction(track: org.tegro.yamp.domain.queue.TrackRef, httpCode: Int?) = midTrack(httpCode)
        }
        val controller = controller(queueManager = queues, jellyfin = store, otherStreams = { account -> streams.takeIf { account == home.id } })
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        val tracks = listOf("j1", "j2").map { id ->
            Track(ref = refs.track(id), title = "Song $id", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        }
        return Triple(controller, home, tracks)
    }

    @Test
    fun anotherJellyfinUsersQueueTakesNothingOfThisOne() {
        // D124: one server, two users: their queues are apart
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_two_users")
        val manager = manager()
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val own = controller.activeQueue.value!!
        val other = org.tegro.yamp.domain.account.AccountId(home.id.value.substringBeforeLast('/') + "/somebody-else")

        controller.enqueueNext(jellyfinTracks[1], other)
        controller.addToQueue(own.queue.id, jellyfinTracks, other)

        assertEquals(0, await { controller.addToEnd(jellyfinTracks, other).await() })
        assertEquals(0, await { controller.playNextTracks(jellyfinTracks, other).await() })
        controller.settle()
        assertEquals(own.tracks.ids, controller.activeQueue.value!!.tracks.ids)
    }

    @Test
    fun anOfflineMixTakesNoEditAndIsNotTheFallback() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val mix = mixQueue(manager, anna.value, playlist("7"))
        controller.settle()

        controller.enqueueNext(track("9"), anna)
        controller.addToQueue(mix, playlist("8"), anna)

        assertEquals(0, await { controller.addToEnd(playlist("8"), anna).await() })
        assertEquals(0, await { controller.playNextTracks(playlist("8"), anna).await() })
        controller.settle()
        assertEquals(listOf("7"), await { controller.peekQueue(mix) }!!.tracks.ids)
    }

    @Test
    fun aQueueNeverTakesAnotherAccountsTracks() {
        // D84 (step 25): "Add to queue…", "Play next" and "Add to end" keep a queue to its own account's tracks
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_fit")
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        val yandexQueue = controller.activeQueue.value!!.queue.id

        controller.enqueueNext(jellyfinTracks[0], home.id)
        controller.addToEnd(jellyfinTracks, home.id)
        controller.addToQueue(yandexQueue, jellyfinTracks, home.id)
        controller.settle()
        assertEquals("a Yandex queue took no Jellyfin track", listOf("1", "2"), controller.activeQueue.value!!.tracks.map { it.ref.id })

        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id
        controller.addToQueue(jellyfinQueue, listOf(track("3")), anna)
        controller.enqueueNext(track("3"), anna)
        controller.settle()
        assertEquals("the Jellyfin queue took no Yandex track", listOf("j1", "j2"), controller.activeQueue.value!!.tracks.map { it.ref.id })
    }

    /** The connection goes: Robolectric's network loses its internet capability. */
    private fun goOffline() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, ShadowNetworkCapabilities.newInstance())
    }

    @Test
    fun offlineAJellyfinTrackAllInTheDiskCachePlaysAndOneNotThereIsPassedOver() {
        // gap (b): with no connection, a fully cached Jellyfin stream plays by its key; a track not on the device is skipped
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_offline")
        cache.put(home.id.value, "j2", "direct", url = "http://10.0.2.2:8096/Audio/j2/universal")
        goOffline()

        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()

        assertEquals("http://10.0.2.2:8096/Audio/j2/universal", engine.played.lastOrNull()?.url)
        assertEquals("by its own key: the cache reads the disk, not the link", cache.key(home.id.value, "j2"), engine.played.lastOrNull()?.key)
        assertTrue("j1 is not on the device: never handed to the engine", engine.played.none { it.url?.endsWith("/j1/universal") == true })
    }

    @Test
    fun offlineAJellyfinCopyWithNoStoredStreamPlaysThroughTheResolverAndKeepsItsEntry() {
        // After a restart a Jellyfin entry has no stored stream (its headers are not kept): the resolver rebuilds it from the key on disk
        lateinit var key: String
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_rebuilt", resolved = { track ->
            org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal", cacheKey = key))
        })
        key = cache.put(home.id.value, "j2", "direct", keepStream = false).key
        goOffline()

        controller.playFromCar(home.id, jellyfinTracks, "j2", PlaylistSource.SEARCH)
        controller.settle()

        assertEquals("it starts, by its own key", key, engine.played.lastOrNull()?.key)
        assertTrue("and its entry is kept", cache.removed.isEmpty())
    }

    @Test
    fun offlineAJellyfinCopyWhoseResolverGivesAnotherKeyIsRemovedAndTheNextOnTheDevicePlays() {
        offlineACopyTheResolverCannotRebuild { track ->
            org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal", cacheKey = "other|${track.id}|lossy-192"))
        }
    }

    @Test
    fun offlineAJellyfinCopyWhoseResolverFailsIsRemovedAndTheNextOnTheDevicePlays() {
        offlineACopyTheResolverCannotRebuild {
            org.tegro.yamp.domain.provider.Outcome.Err(org.tegro.yamp.domain.provider.ProviderError.Unavailable("offline, not on the device"))
        }
    }

    private fun offlineACopyTheResolverCannotRebuild(answer: (org.tegro.yamp.domain.queue.TrackRef) -> org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream>) {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_not_rebuilt", resolved = answer)
        val first = cache.put(home.id.value, "j1", "direct", keepStream = false)
        val second = cache.put(home.id.value, "j2", "direct")
        goOffline()

        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        // The queue operation is over before the playback job has resolved, dropped the copy and moved on
        until("the next track starts") { engine.played.lastOrNull()?.key == second.key }

        assertEquals("the entry that cannot start goes", listOf(first.key), cache.removed.toList())
        assertEquals("the next track on the device plays", second.key, engine.played.lastOrNull()?.key)
    }

    @Test
    fun aJellyfinTrackTappedInMergedSearchOrHistoryPlaysInItsOwnAccountsQueue() {
        // Search mixes providers and History keeps every track (step 24/25): a Jellyfin one plays under its account
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_tap")
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        controller.playTrack("j2", playlist("5") + jellyfinTracks, PlaylistSource.SEARCH)
        controller.settle()
        assertEquals(home.id.value, controller.activeQueue.value?.queue?.account)
        assertEquals("only the tapped track's service went into the queue", listOf("j1", "j2"), controller.activeQueue.value!!.tracks.map { it.ref.id })
        assertEquals("http://10.0.2.2:8096/Audio/j2/universal", engine.played.last().url)

        val jellyfinQueue = controller.activeQueue.value!!.queue.id
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        val yandexQueue = controller.activeQueue.value!!.queue.id
        controller.playNowKeepQueue(jellyfinTracks[0], home.id)
        controller.settle()
        assertEquals("History's Jellyfin row plays in its account's queue", home.id.value, controller.activeQueue.value?.queue?.account)
        assertEquals("http://10.0.2.2:8096/Audio/j1/universal", engine.played.last().url)
        assertEquals(jellyfinQueue, controller.activeQueue.value?.queue?.id)
        assertEquals("the queue keeps its tracks and gains the tapped one after its cursor", listOf("j1", "j2", "j1"), controller.contentsOf(jellyfinQueue))
        assertEquals("the queue left is as it was", listOf("1", "2"), controller.contentsOf(yandexQueue))
    }

    @Test
    fun playingATrackStreamsItsLinkAndWarmsUpWhatFollows() {
        val controller = controller()
        val queue = playlist("1", "2", "3", "4", "5")

        controller.playTrack("1", queue, PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(listOf(Call("playTrack", "1", resolver.url("1"), 0L)), engine.played)
        assertEquals("1", controller.currentTrack.value?.idString)
        assertEquals(queue.ids, controller.currentPlaylist.value.ids)
        assertEquals(PlaylistSource.LIBRARY, controller.currentSource.value)
        assertEquals("the next three links are warmed", listOf(listOf("2", "3", "4")), resolver.preloaded)
        assertEquals("the next track stands by in the engine", listOf("2"), engine.prepared)
        assertTrue("starting until the sound renders", controller.isStarting.value)
        engine.sounds()
        assertFalse(controller.isStarting.value)
        assertTrue(controller.isPlaying.value)
    }

    /** D80/D86: the next track loads right after the current one starts, its file goes to disk, then it is ready. */
    @Test
    fun theNextTrackIsFetchedEarlyAndReadyOnceItsFileIsOnDisk() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(org.tegro.yamp.domain.player.NextTrack.Loading("2"), controller.nextTrack.value)
        assertEquals("the whole file goes to disk", listOf("2"), nextFetch.prefetched)

        nextFetch.finish("2", NextTrackFetch.Outcome.WRITTEN)
        controller.settle()
        assertEquals(org.tegro.yamp.domain.player.NextTrack.Ready("2", onDisk = true), controller.nextTrack.value)
    }

    /** A Jellyfin account whose tracks are converted streams (D91): no length, downloaded whole. */
    private fun convertedSetup(prefs: String): Pair<PlaybackController, List<Track>> {
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences(prefs, android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        val links = mutableMapOf<String, org.tegro.yamp.domain.provider.ResolvedStream>()
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef) = links[track.value]
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> =
                org.tegro.yamp.domain.provider.Outcome.Ok(
                    org.tegro.yamp.domain.provider.ResolvedStream(
                        "http://10.0.2.2:8096/Audio/${track.id}/universal", cacheKey = "jf|${track.id}|lossy-320", progressive = true
                    ).also { links[track.value] = it }
                )
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) {
                links.remove(track.value)
            }
        }
        val controller = controller(jellyfin = store, otherStreams = { account -> streams.takeIf { account == home.id } })
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        val tracks = listOf("j1", "j2", "j3").map { id ->
            Track(ref = refs.track(id), title = "Song $id", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        }
        controller.playFromCar(home.id, tracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        return controller to tracks
    }

    /** D91 error table: 6 s with no data on a converted stream is a link check only — no copy, no restart of the track. */
    @Test
    fun aStallOnAConvertedStreamOnlyChecksTheLink() {
        val (controller, _) = convertedSetup("controller_converted_stall")
        engine.calls.clear()
        passes(7_000)
        assertEquals("nothing restarted", emptyList<Call>(), engine.played)
        assertEquals("j1", controller.currentTrack.value?.idString)
    }

    /** D91 error table: while a reopen waits for a restarted download, its written bytes count as data — no pause. */
    @Test
    fun aMovingDownloadNeverPausesAndAStillOnePausesAfter20s() {
        val (controller, _) = convertedSetup("controller_converted_moving")
        engine.calls.clear()
        repeat(40) {
            engine.written += 64_000
            passes(1_000)
        }
        assertFalse("never paused", "pause" in engine.names)
        assertTrue(controller.isPlaying.value)

        passes(21_000)
        assertTrue("no bytes for 20 s: paused", "pause" in engine.names)
        assertEquals("never skipped", emptyList<Call>(), engine.played)
    }

    /**
     * D91 error policy with D67: a download that broke on slowness (timeouts with bytes on the way) and used its restarts
     * pauses at once — no RETRY, never a skip; Play then loads it anew from where it stopped.
     */
    @Test
    fun aDownloadThatTimedOutPausesAndPlayLoadsItAgain() {
        val (controller, _) = convertedSetup("controller_converted_slow")
        engine.sounds()
        engine.calls.clear()
        val reason = androidx.media3.common.PlaybackException.getErrorCodeName(
            ProgressiveDownloadException.of(org.tegro.yamp.data.player.fakes.FeedServer.timeout(), broughtBytes = true).reason
        )
        engine.fail("j1", 30_000L, reason, download = true)
        controller.settle()
        assertTrue("paused", "pause" in engine.names)
        assertEquals("no RETRY, no skip", emptyList<Call>(), engine.played)
        assertEquals("j1", controller.currentTrack.value?.idString)

        // Play on a failed player: the engine reports it idle, the controller loads the track again at the position
        engine.fail("j1", 30_000L, "RESUME_IDLE")
        controller.settle()
        assertEquals(listOf(Call("playTrack", "j1", "http://10.0.2.2:8096/Audio/j1/universal", 30_000L)), engine.played)
    }

    /** D91 error policy: a download the server refused goes RETRY with a new link, then skip. */
    @Test
    fun aRefusedDownloadIsRetriedOnceThenSkipped() {
        val (controller, _) = convertedSetup("controller_converted_failed")
        engine.sounds()
        engine.calls.clear()
        val reason = androidx.media3.common.PlaybackException.getErrorCodeName(
            ProgressiveDownloadException.of(org.tegro.yamp.data.player.fakes.FeedServer.refused(403), broughtBytes = true).reason
        )
        engine.fail("j1", 30_000L, reason, download = true)
        controller.settle()
        assertEquals("RETRY: the same track, a new link, from where it broke", listOf(Call("playTrack", "j1", "http://10.0.2.2:8096/Audio/j1/universal", 30_000L)), engine.played)

        engine.fail("j1", 30_000L, reason, download = true)
        controller.settle()
        assertEquals("then skip", listOf("j1", "j2"), engine.played.map { it.trackId })
        assertFalse("never paused", "pause" in engine.names)
    }

    /** D91: the downloads hear the controller's link — a restart is held while there is none. */
    @Test
    fun theDownloadsHearTheLink() {
        controller()
        assertEquals(true, nextFetch.links.lastOrNull())
    }

    /** D91: before anything is read there is no share to show — the message says so without a percent. */
    @Test
    fun aSeekRefusedWithNothingToEstimateHasNoPercent() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { controller.messages.collect { messages += it } }
        engine.seekLock.value = 0f
        controller.seekTo(42_000L)
        controller.settle()
        assertEquals(listOf(ApplicationProvider.getApplicationContext<Application>().getString(org.tegro.yamp.R.string.seek_locked_message_no_percent)), messages.toList())
        collecting.cancel()
    }

    /**
     * b85 checkpoint: a next track already on disk (the one just left by a skip back) is ready at once — even while the
     * engine is still settling, when the preload itself waits. The cache index says so, from memory (5a-1, step 3).
     */
    @Test
    fun aNextTrackAlreadyOnDiskIsReadyAtOnceAfterASkipBack() {
        val controller = controller()
        val tracks = playlist("1", "2", "3")
        controller.playing("2", tracks)
        cache.put(account, "2", "mp3-192")
        engine.unsettled = true

        controller.playPrev()
        controller.settle()

        assertEquals("1", controller.currentTrack.value?.idString)
        assertEquals(org.tegro.yamp.domain.player.NextTrack.Ready("2", onDisk = true), controller.nextTrack.value)
    }

    // --- The Playback cache decides where a track's bytes come from (5a-1, step 3; docs/playback-cache.md) ---

    /** The signed-in Yandex account's key (`yandex:<uid>`): what a stream and its cache entry are kept under. */
    private val account = "yandex:1001"

    /** A wait past the controller's link-stall watchdog (6 s). */
    private val LINK_STALL_PLUS = 7_000L

    private fun snapshot(id: String) = TrackSnapshot("yandex:track:$id", "Track $id", "Artist $id", durationMs = 200_000L)

    @Test
    fun offlineACachedYandexTrackPlaysFromTheCacheByItsOwnKeyWithNoLink() {
        val controller = controller()
        val tracks = playlist("1", "2")
        val copy = cache.put(account, "1", "mp3-192")
        goOffline()

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        val played = engine.played.single()
        assertEquals("1", played.trackId)
        assertEquals("its own key: the cache reads the disk, never the link kept with it", copy.key, played.key)
        assertTrue("no link was asked for", resolver.fetched.isEmpty())
        assertEquals("from the start of the track", 0L, played.positionMs)
    }

    @Test
    fun theColdOfflineStartReadsTheStreamKeptWithTheEntryOffTheMainThreadAndPlaysIt() {
        val controller = controller()
        val tracks = playlist("1")
        val copy = cache.put(account, "1", "mp3-192")
        cache.inMemory = false
        goOffline()

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        // the read hops to the real IO dispatcher: wait for it to land rather than for virtual time
        await { while (engine.played.isEmpty()) kotlinx.coroutines.delay(5) }
        controller.settle()

        assertEquals("the stream was read from the cache's database once", 1, cache.storedReads.get())
        assertEquals(copy.key, engine.played.single().key)
    }

    @Test
    fun offlineATrackNotInTheCacheIsPassedOverToTheNextOneThatIs() {
        val controller = controller()
        val tracks = playlist("1", "2")
        val second = cache.put(account, "2", "mp3-192")
        goOffline()

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(listOf("2"), engine.played.map { it.trackId })
        assertEquals(second.key, engine.played.single().key)
    }

    @Test
    fun theCacheIsOffAndNothingIsOnTheDevice() {
        val controller = controller()
        val tracks = playlist("1")
        goOffline()

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        assertTrue("nothing to play, nothing handed to the engine", engine.played.isEmpty())
    }

    @Test
    fun onlineACompleteCopyOfAnotherKeyAsGoodOrBetterPlaysInsteadOfTheStream() {
        val controller = controller()
        val tracks = playlist("1")
        // The stream of the account's quality now is MP3 192; the cache holds the MP3 320 (saved on Wi-Fi)
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 192)
        val copy = cache.put(account, "1", "mp3-320")

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(copy.key, engine.played.single().key)
    }

    @Test
    fun onlineAWorseCopyIsNoReasonToSkipTheStream() {
        val controller = controller()
        val tracks = playlist("1")
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("flac", 1411)
        cache.put(account, "1", "mp3-320")

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        val played = engine.played.single()
        assertEquals(resolver.url("1"), played.url)
        assertEquals("the stream's own key, which the cache replaces the worse copy under", "$account|1|flac-1411", played.key)
    }

    @Test
    fun onlineACompleteCopyOfTheStreamsOwnKeyIsReadByTheStreamWithNoReopen() {
        val controller = controller()
        val tracks = playlist("1")
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 192)
        cache.put(account, "1", "mp3-192")

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        val played = engine.played.single()
        assertEquals("the resolved stream: route 1 of the cache reads its key from disk", resolver.url("1"), played.url)
        assertEquals("$account|1|mp3-192", played.key)
    }

    @Test
    fun aLosslessCopyIsNotOfferedInCompatibleSound() {
        val controller = controller()
        val tracks = playlist("1")
        resolver.compatibleSound = true
        cache.put(account, "1", "flac-1411")
        goOffline()

        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        assertTrue("it would play silent: not on the device", engine.played.isEmpty())
    }

    @Test
    fun aStreamThatFailsOnTheNetworkContinuesFromTheSameSecondFromTheCopyOfAnotherKey() {
        val controller = controller()
        val tracks = playlist("1", "2")
        // Streaming the account's best (FLAC); only the economy copy (saved on mobile data) is in the cache
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 128)
        controller.playing("1", tracks)
        val copy = cache.put(account, "1", "mp3-320")
        engine.progress.value = 42_000L

        engine.fail("1", 42_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        val resumed = engine.played.single()
        assertEquals(copy.key, resumed.key)
        assertEquals("from the same second", 42_000L, resumed.positionMs)
    }

    @Test
    fun aStallWithTheCopyOfAnotherKeyReopensFromItAndOneOnTheKeyItReadsDoesNot() {
        val controller = controller()
        val tracks = playlist("1", "2")
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 128)
        resolver.qualities["2"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 128)
        controller.playing("1", tracks)
        // The playing key is complete: it reads the disk, a stall is not the link and a reopen would only restart it
        cache.put(account, "1", "mp3-128")
        engine.progress.value = 20_000L
        engine.isBuffering.value = true
        controller.settle()
        passes(LINK_STALL_PLUS)
        assertTrue("no reopen", engine.played.isEmpty())
        engine.isBuffering.value = false
        controller.settle()

        // Another key is complete: the stall reopens from it at the second the music stood still
        cache.put(account, "1", "mp3-320")
        engine.isBuffering.value = true
        controller.settle()
        passes(LINK_STALL_PLUS)

        val reopened = engine.played.single()
        assertEquals("$account|1|mp3-320", reopened.key)
        assertEquals(20_000L, reopened.positionMs)
    }

    @Test
    fun aCachedCopyThatDoesNotPlayIsRemovedFromTheCache() {
        val controller = controller()
        val tracks = playlist("1", "2")
        val copy = cache.put(account, "1", "mp3-192")
        goOffline()
        controller.playTrack("1", tracks, PlaylistSource.LIBRARY)
        controller.settle()
        engine.sounds()

        engine.fail("1", 3_000L, "ERROR_CODE_DECODING_FAILED")
        controller.settle()

        assertEquals(listOf(copy.key), cache.removed)
    }

    // region The offline mix, one per account (5a-6, docs/downloads.md)

    /** The messages the controller shows from now on. */
    private fun PlaybackController.collectMessages(): java.util.concurrent.CopyOnWriteArrayList<String> {
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { this@collectMessages.messages.collect { messages += it } }
        return messages
    }

    /** A second Yandex account, "passenger" (`yandex:1002`), signed in beside the driver. */
    private fun signInPassenger(): String {
        auth.allAccounts.value = auth.allAccounts.value + org.tegro.yamp.domain.model.UserAccount(uid = "1002", login = "passenger", token = "token2")
        return "yandex:1002"
    }

    /** The mix queues now, each with the account that owns it. */
    private fun PlaybackController.mixQueues() = queues.value.filter { it.queue.origin == PlaybackController.OFFLINE_MIX_ORIGIN }

    @Test
    fun offlineTheMixOfAnAccountHoldsOnlyItsOwnCacheAndDownloadsAndPlaysThroughItsOwnKey() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_mix_accounts")
        val passenger = signInPassenger()
        // The driver's: 5 cached (also by the passenger), 7 with no name; the passenger's: 5, 6; the server account's: j1
        cache.put(account, "5", "mp3-192", snapshot("5"))
        cache.put(account, "7", "mp3-192")
        cache.put(passenger, "5", "mp3-192", snapshot("5"))
        cache.put(passenger, "6", "mp3-192", snapshot("6"))
        cache.put(home.id.value, "j1", "direct", TrackSnapshot(jellyfinTracks[0].ref.value, "Song j1", "", durationMs = 180_000L), url = "http://10.0.2.2:8096/Audio/j1/universal")
        downloaded.tracks[account] = playlist("d1")
        downloaded.tracks[passenger] = playlist("d2", "d3")
        resolver.copies += setOf("d1", "d2", "d3")
        goOffline()

        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        val driversMix = controller.activeQueue.value!!
        assertEquals(PlaybackController.OFFLINE_MIX_ORIGIN, driversMix.queue.origin)
        assertEquals("the mix is the driver's: its own cache, then its own downloads", listOf("5", "d1"), driversMix.tracks.map { it.ref.id })
        assertEquals(account, driversMix.queue.account)
        assertEquals("the cached track plays through the driver's own key", cache.key(account, "5"), engine.played.last().key)

        // The passenger's queue falls back to the passenger's own mix, in a queue of its own
        controller.createQueue("Passenger", passenger)
        controller.settle()
        controller.switchQueue(controller.queues.value.first { it.queue.name == "Passenger" }.queue.id)
        controller.settle()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        val passengersMix = controller.activeQueue.value!!
        assertEquals(PlaybackController.OFFLINE_MIX_ORIGIN, passengersMix.queue.origin)
        assertEquals(passenger, passengersMix.queue.account)
        assertEquals(setOf("5", "6", "d2", "d3"), passengersMix.tracks.map { it.ref.id }.toSet())
        assertEquals("the cached ones first", setOf("5", "6"), passengersMix.tracks.take(2).map { it.ref.id }.toSet())
        assertNotEquals("one queue per account", driversMix.queue.id, passengersMix.queue.id)
        assertEquals("two mix queues, one each", 2, controller.mixQueues().size)
        assertEquals("the driver's mix was not touched", listOf("5", "d1"), await { controller.peekQueue(driversMix.queue.id) }!!.tracks.map { it.ref.id })
    }

    @Test
    fun offlineAJellyfinAccountsMixIsItsOwnAndTwoUsersOfOneServerStayApart() {
        val first = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media", userId = "u1", userName = "alex", token = "t1"
        )
        val second = first.copy(userId = "u2", userName = "sam", token = "t2")
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("controller_mix_two_users", android.content.Context.MODE_PRIVATE)
        }.apply { add(first); add(second) }
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> =
                org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal"))
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
        }
        val controller = controller(jellyfin = store, otherStreams = { who -> streams.takeIf { who == first.id || who == second.id } })
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        fun song(id: String) = Track(ref = refs.track(id), title = "Song $id", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        fun snap(id: String) = TrackSnapshot(refs.track(id).value, "Song $id", "", durationMs = 180_000L)
        cache.put(first.id.value, "j9", "direct", snap("j9"), url = "http://10.0.2.2:8096/Audio/j9/universal")
        cache.put(second.id.value, "j8", "direct", snap("j8"), url = "http://10.0.2.2:8096/Audio/j8/universal")
        // The file of a download is the server's; whose it is depends on the account that holds it
        downloaded.tracks[first.id.value] = listOf(song("dj1"))
        downloaded.tracks[second.id.value] = listOf(song("dj2"))
        resolver.copies += setOf("dj1", "dj2")
        goOffline()

        controller.playFromCar(first.id, listOf(song("j1"), song("j2")), "j1", PlaylistSource.SEARCH)
        controller.settle()

        val firstMix = controller.activeQueue.value!!
        assertEquals(PlaybackController.OFFLINE_MIX_ORIGIN, firstMix.queue.origin)
        assertEquals(first.id.value, firstMix.queue.account)
        assertEquals(listOf("j9", "dj1"), firstMix.tracks.map { it.ref.id })
        assertEquals("plays under its own user's key, not the other user of the server's", cache.key(first.id.value, "j9"), engine.played.last().key)

        controller.playFromCar(second.id, listOf(song("j1"), song("j2")), "j1", PlaylistSource.SEARCH)
        controller.settle()

        val secondMix = controller.activeQueue.value!!
        assertEquals(second.id.value, secondMix.queue.account)
        assertEquals(listOf("j8", "dj2"), secondMix.tracks.map { it.ref.id })
        assertNotEquals(firstMix.queue.id, secondMix.queue.id)
        assertEquals(cache.key(second.id.value, "j8"), engine.played.last().key)
    }

    @Test
    fun theFallbackSaysWhoseMixPlaysButTheBannerAndTheRowDoNot() {
        val controller = controller()
        val messages = controller.collectMessages()
        cache.put(account, "5", "mp3-192", snapshot("5"))
        resolver.urls["5"] = resolver.url("5")
        goOffline()

        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(PlaybackController.OFFLINE_MIX_ORIGIN, controller.activeQueue.value!!.queue.origin)
        assertEquals(listOf(context.getString(R.string.msg_offline_mix_playing, "driver")), messages.toList())
        assertEquals("No connection — playing driver's offline mix", messages.single())

        // The banner's «Скачанные» on the mix that plays, and a tap on the account's row: no message of their own
        messages.clear()
        controller.playOfflineMix()
        controller.settle()
        controller.playOfflineMixOf(org.tegro.yamp.domain.account.AccountId(account))
        controller.settle()
        assertTrue("asked for, so not announced: $messages", messages.isEmpty())
    }

    @Test
    fun anAccountWithNothingOfflineGetsTheMessageAndSilenceNeverAnotherAccountsMusic() {
        val controller = controller()
        val passenger = signInPassenger()
        // Only the other account has something, in the cache and as a download
        cache.put(passenger, "6", "mp3-192", snapshot("6"))
        downloaded.tracks[passenger] = playlist("d2")
        resolver.copies += "d2"
        val messages = controller.collectMessages()
        goOffline()

        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        assertEquals(listOf("No offline music for this account"), messages.toList())
        assertTrue("nothing of the other account plays", engine.played.none { it.trackId == "6" || it.trackId == "d2" })
        assertTrue("no mix was made", controller.mixQueues().isEmpty())
        assertTrue("the queue stays where it was", controller.activeQueue.value!!.tracks.map { it.ref.id } == listOf("1", "2"))
    }

    @Test
    fun aNetworkFailureMidTrackUsesTheMixOfTheAccountOfThePlayingQueue() {
        val controller = controller()
        val passenger = signInPassenger()
        cache.put(account, "5", "mp3-192", snapshot("5"))
        cache.put(passenger, "6", "mp3-192", snapshot("6"))
        controller.createQueue("Passenger", passenger)
        controller.settle()
        controller.switchQueue(controller.queues.value.first { it.queue.name == "Passenger" }.queue.id)
        controller.settle()
        controller.playing("1", playlist("1", "2"))

        engine.fail("1", 8_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        val mix = controller.activeQueue.value!!
        assertEquals(passenger, mix.queue.account)
        assertEquals("the passenger's queue fell back to the passenger's music only", listOf("6"), mix.tracks.map { it.ref.id })
    }

    @Test
    fun anOlderSharedMixQueueIsTheMixOfItsOwnerAndTheOthersGetTheirOwn() {
        val queues = manager()
        val passenger = signInPassenger()
        // The one app-wide mix queue of an older build: made under the driver, holding the driver's and the passenger's tracks
        val old = await {
            val made = queues.create("Что есть на устройстве", account = account)
            queues.switchTo(made.id, null)
            queues.replaceActive(listOf(track("5"), track("6")), PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", account)
            queues.leave(null)
            made
        }
        val controller = controller(queueManager = queues)
        cache.put(account, "5", "mp3-192", snapshot("5"))
        cache.put(passenger, "6", "mp3-192", snapshot("6"))
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        goOffline()

        engine.fail("1", 8_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        val mix = controller.activeQueue.value!!
        assertEquals("the driver's own fallback reuses the old queue", old.id, mix.queue.id)
        assertEquals("and refills it with the driver's tracks only", listOf("5"), mix.tracks.map { it.ref.id })

        controller.createQueue("Passenger", passenger)
        controller.settle()
        controller.switchQueue(controller.queues.value.first { it.queue.name == "Passenger" }.queue.id)
        controller.settle()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        assertNotEquals("the passenger gets a mix of its own", old.id, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("6"), controller.activeQueue.value!!.tracks.map { it.ref.id })
    }

    @Test
    fun anEntryOfAnOlderMixQueueThatItsAccountCannotHoldKeepsItsPerTrackAccount() {
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media", userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("controller_old_mix_entry", android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        val j1 = Track(ref = refs.track("j1"), title = "Song j1", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        val queues = manager()
        // An older mix queue of the driver that still holds a Jellyfin track cached under the server account
        await {
            val made = queues.create("Что есть на устройстве", account = account)
            queues.switchTo(made.id, null)
            queues.replaceActive(listOf(j1), PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", account)
        }
        cache.put(home.id.value, "j1", "direct", url = "http://10.0.2.2:8096/Audio/j1/universal")
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> =
                org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal"))
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
        }
        goOffline()
        val controller = controller(queueManager = queues, jellyfin = store, otherStreams = { who -> streams.takeIf { who == home.id } })

        controller.play()
        controller.settle()

        assertEquals("through the server account's key, as the queue's own account cannot hold it", cache.key(home.id.value, "j1"), engine.played.last().key)
    }

    @Test
    fun theOfflineMixQueueIsRenamedOnceUnlessTheUserNamedIt() {
        val queues = manager()
        val passenger = signInPassenger()
        val (legacy, own, plain) = await {
            val a = queues.create(OfflineMixMigration.LEGACY_NAME, account = account).also {
                queues.switchTo(it.id, null)
                queues.replaceActive(listOf(track("5")), PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", account)
            }
            val b = queues.create("My drive mix", account = passenger).also {
                queues.switchTo(it.id, null)
                queues.replaceActive(listOf(track("6")), PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", passenger)
            }
            // A queue of the user's that happens to carry the old words but is no mix
            val c = queues.create(OfflineMixMigration.LEGACY_NAME, account = account)
            Triple(a, b, c)
        }
        var done = false
        val migration = OfflineMixMigration(queues, { "Offline mix" }, { done }, { done = true })

        assertTrue(await { migration.run() })
        val names = queues.queues.value.associate { it.queue.id to it.queue.name }
        assertEquals("Offline mix", names[legacy.id])
        assertEquals("a name of the user's own stays", "My drive mix", names[own.id])
        assertEquals("only mix queues are renamed", OfflineMixMigration.LEGACY_NAME, names[plain.id])

        // Once: renamed back by the user, it is left alone at the next start
        await { queues.rename(legacy.id, OfflineMixMigration.LEGACY_NAME) }
        assertFalse(await { migration.run() })
        assertEquals(OfflineMixMigration.LEGACY_NAME, queues.queues.value.first { it.queue.id == legacy.id }.queue.name)
    }

    @Test
    fun aMixPickedFromTheListStaysAndOneEnteredByTheFallbackReturnsToTheQueueItLeft() {
        val controller = controller()
        cache.put(account, "5", "mp3-192", snapshot("5"))
        cache.put(account, "6", "mp3-192", snapshot("6"))
        resolver.urls["5"] = resolver.url("5")
        resolver.urls["6"] = resolver.url("6")
        val left = playlist("1", "2")

        // The row: no place to go back to; with the link good a track end moves on inside the mix
        controller.playing("1", left)
        controller.playOfflineMixOf(org.tegro.yamp.domain.account.AccountId(account))
        controller.settle()
        val mixId = controller.activeQueue.value!!.queue.id
        assertEquals(PlaybackController.OFFLINE_MIX_ORIGIN, controller.activeQueue.value!!.queue.origin)
        engine.sounds()
        controller.playNext()
        controller.settle()
        assertEquals("a mix picked from the list stays", mixId, controller.activeQueue.value!!.queue.id)

        // The fallback: the music left a queue, and goes back to it once the link is good
        controller.switchQueue(controller.queues.value.first { it.queue.origin != PlaybackController.OFFLINE_MIX_ORIGIN }.queue.id)
        controller.settle()
        val leftId = controller.activeQueue.value!!.queue.id
        controller.playOfflineMix()
        controller.settle()
        assertEquals(mixId, controller.activeQueue.value!!.queue.id)
        engine.sounds()
        controller.playNext()
        controller.settle()
        assertEquals("the banner's mix returns to the queue it left", leftId, controller.activeQueue.value!!.queue.id)
    }

    // endregion

    @Test
    fun aNetworkFailureWithNothingCachedOfTheTrackGoesToTheMixOfWhatIsCachedElsewhere() {
        val controller = controller()
        val tracks = playlist("1", "2")
        resolver.urls["9"] = resolver.url("9")
        cache.put(account, "9", "mp3-192", snapshot("9"))
        controller.playing("1", tracks)

        engine.fail("1", 8_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        assertEquals(PlaybackController.OFFLINE_MIX_ORIGIN, controller.activeQueue.value!!.queue.origin)
        assertEquals("9", engine.played.last().trackId)
        assertEquals("the copy plays (as good as the stream's own key)", cache.key(account, "9"), engine.played.last().key)
    }

    @Test
    fun aNetworkFailureWithNothingCachedAtAllIsRetriedAsBefore() {
        val controller = controller()
        val tracks = playlist("1", "2")
        controller.playing("1", tracks)

        engine.fail("1", 8_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        assertTrue("no mix: nothing is cached", controller.activeQueue.value!!.queue.origin != PlaybackController.OFFLINE_MIX_ORIGIN)
    }

    @Test
    fun theCacheIsToldWhatPlaysWhatComesNextAndWhatToKeep() {
        val controller = controller()
        val tracks = playlist("1", "2", "3")

        controller.playTrack("2", tracks, PlaylistSource.LIBRARY)
        controller.settle()

        val prefix = { id: String -> org.tegro.yamp.data.player.StreamCache.keyPrefix(account, id) }
        assertEquals("the playing track and the ones after it, in order: none of them is given up", listOf(prefix("2"), prefix("3")), cache.pushedUpcoming)
        assertEquals("the track that starts is marked played", listOf(prefix("2")), cache.played)
        assertEquals("and named, so the offline mix can show it", "Track 2", cache.snapshots[prefix("2")]?.title)
        assertEquals("yandex:track:2", cache.snapshots[prefix("2")]?.ref)
    }

    @Test
    fun theNextTrackIsNamedInTheCacheWhenItIsReadied() {
        val controller = controller()
        val tracks = playlist("1", "2")
        controller.playing("1", tracks)
        engine.progress.value = 5_000L

        engine.prepareNextTrackEvent.tryEmit(Unit)
        controller.settle()
        passes(1_000L)

        val key = org.tegro.yamp.data.player.StreamCache.keyPrefix(account, "2")
        assertEquals("Track 2", cache.snapshots[key]?.title)
        assertTrue("not marked played before it plays", key !in cache.played)
    }

    @Test
    fun theStandbyOfferedOfflineIsTheCachedCopyByItsOwnKey() {
        val controller = controller()
        val tracks = playlist("1", "2")
        val next = cache.put(account, "2", "mp3-192")
        controller.playing("1", tracks)
        goOffline()
        resolver.fetched.clear()
        engine.calls.clear()

        engine.prepareNextTrackEvent.tryEmit(Unit)
        controller.settle()
        passes(1_000L)

        val standby = engine.calls.last { it.name == "prepareNextTrack" }
        assertEquals("2", standby.trackId)
        assertEquals(next.key, standby.key)
        assertTrue("no link was asked for", resolver.fetched.none { it == "2" })
    }

    /**
     * Local files (docs/phase-4d-local-files.md §4, D96): tracks on volume "SD" and on a stick "USB"; [absent] are the
     * volumes not mounted. The resolver answers as the real one does — "volume" for a track on an absent volume.
     */
    private inner class LocalFiles(prefs: String) {
        val absent = mutableSetOf<String>()
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val store = org.tegro.yamp.data.provider.local.LocalAccountStore(
            { context.getSharedPreferences(prefs, android.content.Context.MODE_PRIVATE) }, { "This device" }
        ).apply { set(true) }
        private fun volumeOf(ref: org.tegro.yamp.domain.queue.TrackRef) = ref.id.substringBefore('/')
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> =
                if (volumeOf(track) in absent) org.tegro.yamp.domain.provider.Outcome.Err(org.tegro.yamp.domain.provider.ProviderError.Unavailable("volume"))
                else org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("file:///storage/${track.id}", localFile = true))
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
        }
        val playback = object : LocalPlayback {
            override fun isAvailable(track: org.tegro.yamp.domain.queue.TrackRef) = volumeOf(track) !in absent
            override fun volumeName(track: org.tegro.yamp.domain.queue.TrackRef) = "USB “${volumeOf(track)}”"
            override val changes: kotlinx.coroutines.flow.Flow<Unit> = this@LocalFiles.changes
        }

        fun controller(engine: FakePlayerRepository = this@PlaybackControllerTest.engine) = controller(
            engine = engine, local = store, localPlayback = playback,
            otherStreams = { account -> streams.takeIf { account == org.tegro.yamp.domain.account.AccountId.local() } }
        )

        fun track(path: String) = Track(
            ref = org.tegro.yamp.domain.queue.TrackRef.of("local", path), title = path.substringAfterLast('/'), artists = emptyList(),
            album = null, durationMs = 180_000L, cover = null, explicit = false
        )

        /** Mounts (or unmounts) [volume], as the volume monitor reports it. */
        fun mount(volume: String, mounted: Boolean) {
            if (mounted) absent -= volume else absent += volume
            check(changes.tryEmit(Unit))
        }
    }

    @Test
    fun aTrackOnAnAbsentVolumeIsSkippedAtOnceDuringPlayback() {
        val local = LocalFiles("controller_local_skip")
        val controller = local.controller()
        val tracks = listOf(local.track("SD/Music/01.mp3"), local.track("USB/Music/02.mp3"), local.track("SD/Music/03.mp3"))
        controller.playFromCar(org.tegro.yamp.domain.account.AccountId.local(), tracks, "SD/Music/01.mp3", PlaylistSource.SEARCH)
        controller.settle()
        engine.sounds()
        assertEquals("the queue is This device's (D84)", org.tegro.yamp.domain.account.AccountId.local().value, controller.activeQueue.value?.queue?.account)
        assertEquals("file:///storage/SD/Music/01.mp3", engine.played.last().url)

        local.mount("USB", mounted = false)
        controller.playNext(isAuto = true)
        controller.settle()
        assertEquals("02 is on the stick: passed over, no wait (it is not the network)", "SD/Music/03.mp3", engine.played.last().trackId)
        assertTrue(engine.played.none { it.trackId == "USB/Music/02.mp3" })

        // A tap on a dimmed entry: it can't play, the next one that can does
        controller.playEntry(controller.activeQueue.value!!.entries[1].entryId)
        controller.settle()
        assertEquals("SD/Music/03.mp3", engine.played.last().trackId)
    }

    @Test
    fun withEveryRemainingTrackUnavailablePlaybackPausesWithTheMessageNoSkipLoop() {
        val local = LocalFiles("controller_local_all")
        val controller = local.controller()
        val tracks = listOf(local.track("SD/Music/01.mp3"), local.track("USB/Music/02.mp3"), local.track("USB/Music/03.mp3"))
        controller.playFromCar(org.tegro.yamp.domain.account.AccountId.local(), tracks, "SD/Music/01.mp3", PlaylistSource.SEARCH)
        controller.settle()
        engine.sounds()
        val starts = engine.played.size

        // Both volumes go: the playing file fails, nothing else can play
        local.mount("USB", mounted = false)
        local.mount("SD", mounted = false)
        engine.fail("SD/Music/01.mp3", 30_000, "ERROR_CODE_IO_FILE_NOT_FOUND")
        controller.settle()
        assertEquals("nothing else was started", starts, engine.played.size)
        assertEquals("the cursor stays", "SD/Music/01.mp3", controller.currentTrack.value?.idString)
        assertFalse(controller.isPlaying.value)
        assertTrue("paused with the message", engine.names.contains("pause"))
    }

    @Test
    fun atRestoreTheQueueWaitsForItsStickAndPlaysOnWhenItMounts() {
        val local = LocalFiles("controller_local_restore")
        val first = local.controller()
        val tracks = listOf(local.track("USB/Music/01.mp3"), local.track("SD/Music/02.mp3"))
        first.playFromCar(org.tegro.yamp.domain.account.AccountId.local(), tracks, "USB/Music/01.mp3", PlaylistSource.SEARCH)
        first.settle()
        engine.sounds()
        engine.progress.value = 61_000
        first.persistNow()
        first.settle()

        // Cold boot: the stick mounts late
        local.absent += "USB"
        val engineAfterBoot = FakePlayerRepository(context)
        val restored = local.controller(engineAfterBoot)
        assertEquals("USB/Music/01.mp3", await { restored.currentTrack.first { it != null } }?.idString)
        restored.play() // auto-resume
        restored.settle()
        assertTrue("it waits — no skip to the SD track", engineAfterBoot.played.isEmpty())
        assertEquals("cursor unchanged", "USB/Music/01.mp3", restored.currentTrack.value?.idString)

        local.mount("USB", mounted = true)
        restored.settle()
        assertEquals("the stick is there: it plays on from where it was", "USB/Music/01.mp3", engineAfterBoot.played.single().trackId)
        assertEquals(61_000L, engineAfterBoot.played.single().positionMs)
    }

    /** Startup paths (first start, Jellyfin only): which queue is active once the saved session is restored. */
    @Test
    fun withNoAccountNoQueueIsActive() {
        auth.allAccounts.value = emptyList()
        val controller = controller()
        assertNull(controller.activeQueue.value)
    }

    @Test
    fun withJellyfinOnlyItsDefaultQueueIsActiveAtStart() {
        auth.allAccounts.value = emptyList()
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("startup_jellyfin_only", android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }

        val controller = controller(jellyfin = store)
        controller.settle()

        val active = controller.activeQueue.value
        assertEquals("no My Wave: the Jellyfin default queue is the way in (D83)", home.id.value, active?.queue?.account)
        assertEquals(org.tegro.yamp.domain.queue.QueueKind.STATIC, active?.queue?.kind)
        assertEquals("Home Media", active?.queue?.name)
        assertTrue(active?.entries.orEmpty().isEmpty())
    }

    @Test
    fun withYandexOnlyOrBothNothingIsMadeActiveBeforeTheSignInEntersMyWave() {
        assertNull("Yandex only: as before, the status refresh enters My Wave", controller().activeQueue.value)

        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("startup_both", android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        assertNull("both: Yandex's first start is unchanged", controller(jellyfin = store).activeQueue.value)
    }

    /** The last Yandex account leaving while Jellyfin stays: playback falls back to the Jellyfin default queue. */
    @Test
    fun signingOutTheLastYandexAccountFallsBackToJellyfin() {
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("fallback_jellyfin", android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        val controller = controller(jellyfin = store)
        controller.playing("1", playlist("1", "2"))
        val yandex = org.tegro.yamp.domain.account.AccountId.yandex("1001")

        controller.leaveAccount(yandex)
        controller.settle()

        assertEquals(home.id.value, controller.activeQueue.value?.queue?.account)
    }

    /** D80: a warm standby makes the next track ready even before its file is all on disk. */
    @Test
    fun aWarmStandbyMakesTheNextTrackReady() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        engine.warmTrackId.value = "2"
        controller.settle()

        assertEquals(org.tegro.yamp.domain.player.NextTrack.Ready("2", onDisk = false), controller.nextTrack.value)
    }

    /** D80/D81: a standby failing on the next track shows "failed"; a skip starts afresh and stops the write. */
    @Test
    fun aFailedNextTrackShowsFailedAndASkipStartsAfresh() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()

        engine.standbyFailedEvent.tryEmit("2" to "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()
        assertEquals(org.tegro.yamp.domain.player.NextTrack.Failed("2", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"), controller.nextTrack.value)

        val cancelsBefore = nextFetch.cancels
        controller.playTrack("3", controller.currentPlaylist.value, PlaylistSource.LIBRARY)
        controller.settle()
        assertTrue("the write for another track stops", nextFetch.cancels > cancelsBefore)
        assertEquals("nothing after the last track", org.tegro.yamp.domain.player.NextTrack.None, controller.nextTrack.value)
    }

    /** D81: Next on a failed next track is its retry — the spent link is dropped and the skip loads it afresh. */
    @Test
    fun nextOnAFailedNextTrackRetriesWithAFreshLink() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.standbyFailedEvent.tryEmit("2" to "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()
        val evictedBefore = resolver.evicted.count { it == "2" }

        controller.playNext()
        controller.settle()

        assertTrue("the failed link is dropped", resolver.evicted.count { it == "2" } > evictedBefore)
        assertEquals("the skip goes to the failed track (load-first)", "2", controller.currentTrack.value?.idString)
    }

    /** D81: a track played from a file on disk shows its bar full. */
    @Test
    fun aTrackFromDiskReportsItsWholeFileAsBuffered() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.bufferedProgress.value = 12_000L
        controller.settle()
        assertEquals(12_000L, controller.bufferedProgress.value)

        nextFetch.finish("2", NextTrackFetch.Outcome.WRITTEN)
        controller.settle()
        controller.playNext()
        controller.settle()
        assertEquals("on disk: the whole bar", Long.MAX_VALUE, controller.bufferedProgress.value)
    }

    /** F4/D80: during a burst of skips nothing is prepared for a passing track. */
    @Test
    fun nothingIsPreparedUntilTheEngineIsSettled() {
        val controller = controller()
        engine.unsettled = true
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        assertTrue("held back during the burst", engine.prepared.isEmpty())
        assertTrue(nextFetch.prefetched.isEmpty())
    }

    /** Phase 2a step 4: a stream is resolved under a named account — the active one until queues carry theirs. */
    @Test
    fun aTracksLinkIsResolvedForTheActiveAccount() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()

        // The playing track and the one standing by
        assertEquals(listOf("1", "2"), resolver.fetched)
        assertEquals(List(2) { org.tegro.yamp.domain.account.AccountId.yandex("1001") }, resolver.fetchedFor)
    }

    /** F6: the user's next / prev / pick taps are journal lines, so a dropout can be tied to a tap. */
    @Test
    fun nextPrevAndPickTapsAreJournalled() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        val queue = playlist("1", "2", "3")
        controller.playTrack("2", queue, PlaylistSource.LIBRARY)
        controller.settle()
        engine.sounds()
        controller.playNext()
        controller.settle()
        controller.playPrev()
        controller.settle()
        controller.playNext(isAuto = true)
        controller.settle()

        val taps = journal.state.value.events.filter { it.kind == PlaybackJournal.Kind.TAP }.map { it.detail to it.title }
        assertEquals(listOf("pick" to "Track 2", "next" to "Track 2", "prev" to "Track 3"), taps)
    }

    /** D67: a start that brings no data at all for 20 s pauses — it is not skipped, and the track stays. */
    @Test
    fun aLoadWithNoDataPausesAfter20sAndNeverSkips() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.calls.clear()

        passes(19_000)
        assertFalse("still loading at 19 s", "pause" in engine.names)
        passes(2_000)

        assertTrue("paused", "pause" in engine.names)
        assertEquals("not skipped", emptyList<Call>(), engine.played)
        assertEquals("1", controller.currentTrack.value?.idString)
        val pause = journal.state.value.events.last { it.kind == PlaybackJournal.Kind.PAUSE }
        assertEquals("no data 20 s", pause.detail)
    }

    /** D67: slowness never gives up — a trickle of data keeps the load going well past any old limit. */
    @Test
    fun aSlowLoadThatStillBringsDataKeepsLoading() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.calls.clear()

        repeat(40) {
            engine.buffered += 100
            passes(1_000)
        }

        assertFalse("never paused", "pause" in engine.names)
        assertEquals(emptyList<Call>(), engine.played)
        assertTrue(controller.isPlaying.value)
    }

    /** D67: the engine's "no data" for a transition pauses on the new track — no going back, no skip. */
    @Test
    fun theEnginesNoDataReportPausesWithoutSkipping() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        check(engine.playbackErrorEvent.tryEmit(PlaybackFailure("1", 0L, PlaybackFailure.NO_DATA)))
        controller.settle()

        assertEquals(listOf("pause"), engine.names.filter { it == "pause" || it == "playTrack" })
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    /** D67: a network timeout after its retry pauses; a broken track (HTTP error) still skips. */
    @Test
    fun aNetworkTimeoutPausesAfterItsRetryInsteadOfSkipping() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        engine.fail("1", 5_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT")
        controller.settle()
        // The fresh link times out too, before any sound
        engine.fail("1", 5_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT")
        controller.settle()

        assertEquals("one retry of the same track, no skip", listOf("1"), engine.played.map { it.trackId })
        assertEquals("pause", engine.names.last())
    }

    /** R4: an output that stood still once in the run (media3's ERROR_CODE_TIMEOUT) stops the early standby for good. */
    @Test
    fun aStuckOutputTurnsTheEarlyStandbyOffForTheRestOfTheRun() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))

        // While the run is healthy the next track is readied beside the playing one
        engine.prepareNextTrackEvent.tryEmit(Unit)
        controller.settle()
        assertEquals("the next track is readied beside the playing one", listOf("2"), engine.prepared)
        engine.calls.clear()

        engine.fail("1", 5_000L, PlaybackController.STUCK_OUTPUT)
        controller.settle()
        assertTrue("the readied next track is dropped", "dropStandby" in engine.names)

        // On to the next track: nothing is readied beside it any more
        engine.sounds()
        controller.playNext()
        controller.settle()
        assertEquals("2", controller.currentTrack.value?.idString)
        assertEquals("no early standby for the rest of the run", emptyList<String?>(), engine.prepared)
    }

    /** History's tap: the track goes right after the cursor and plays; the queue goes on after it (D35). */
    @Test
    fun playNowKeepQueuePutsTheTrackAfterTheCursorAndPlaysIt() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        val nine = playlist("9").single()

        controller.playNowKeepQueue(nine, anna)
        controller.settle()

        assertEquals(listOf("1", "9", "2", "3"), controller.currentPlaylist.value.ids)
        assertEquals(listOf("9"), engine.played.map { it.trackId })
        assertEquals("9", controller.currentTrack.value?.idString)
        assertEquals("the queue goes on after it", listOf("2"), engine.prepared)
    }

    /** With no queue at all the track starts one of its own, as "play next" does. */
    @Test
    fun playNowKeepQueueWithoutAQueueStartsOne() {
        val controller = controller()
        val nine = playlist("9").single()

        controller.playNowKeepQueue(nine, anna)
        controller.settle()

        assertEquals(listOf("9"), controller.currentPlaylist.value.ids)
        assertEquals(listOf("9"), engine.played.map { it.trackId })
        assertEquals(anna.value, controller.activeQueue.value?.queue?.account)
    }

    // region History's tap on a track the playing queue cannot take (D35, D84): another queue gains it, none is replaced

    private fun PlaybackController.contentsOf(queueId: Long): List<String> = await { peekQueue(queueId) }!!.tracks.map { it.ref.id }

    /** A queue of [account] holding [tracks], not made active. */
    private fun PlaybackController.queueWith(manager: QueueManager, account: String, tracks: List<Track>): Long {
        val queue = await { manager.create("Queue of $account", account = account) }
        addToQueue(queue.id, tracks, org.tegro.yamp.domain.account.AccountId(account))
        settle()
        return queue.id
    }

    private fun PlaybackController.switchedTo(queueId: Long) {
        switchQueue(queueId)
        settle()
    }

    private fun jellyfinTrack(id: String) = Track(
        ref = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1").track(id), title = "Song $id", artists = emptyList(),
        album = null, durationMs = 180_000L, cover = null, explicit = false
    )

    @Test
    fun aHistoryJellyfinRowOnAYandexQueueIsInsertedIntoTheJellyfinQueue() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_jellyfin")
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        val yandexQueue = controller.activeQueue.value!!.queue.id

        controller.playNowKeepQueue(jellyfinTrack("j3"), home.id)
        controller.settle()

        assertEquals(jellyfinQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j1", "j3", "j2"), controller.contentsOf(jellyfinQueue))
        assertEquals("j3", controller.currentTrack.value?.ref?.id)
        assertEquals("http://10.0.2.2:8096/Audio/j3/universal", engine.played.last().url)
        assertEquals(listOf("1", "2"), controller.contentsOf(yandexQueue))
    }

    @Test
    fun aHistoryYandexRowOnAJellyfinQueueIsInsertedIntoTheYandexQueue() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_yandex")
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        val yandexQueue = controller.activeQueue.value!!.queue.id
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals(yandexQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("1", "9", "2"), controller.contentsOf(yandexQueue))
        assertEquals(resolver.url("9"), engine.played.last().url)
        assertEquals(listOf("j1", "j2"), controller.contentsOf(jellyfinQueue))
    }

    @Test
    fun aHistoryThisDeviceRowOnAYandexQueueIsInsertedIntoThisDevicesQueue() {
        val local = LocalFiles("controller_history_local")
        val controller = local.controller()
        val device = org.tegro.yamp.domain.account.AccountId.local()
        controller.playFromCar(device, listOf(local.track("SD/01.mp3"), local.track("SD/02.mp3")), "SD/01.mp3", PlaylistSource.SEARCH)
        controller.settle()
        val deviceQueue = controller.activeQueue.value!!.queue.id
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        val yandexQueue = controller.activeQueue.value!!.queue.id

        controller.playNowKeepQueue(local.track("SD/03.mp3"), device)
        controller.settle()

        assertEquals(deviceQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("SD/01.mp3", "SD/03.mp3", "SD/02.mp3"), controller.contentsOf(deviceQueue))
        assertEquals("file:///storage/SD/03.mp3", engine.played.last().url)
        assertEquals(listOf("1", "2"), controller.contentsOf(yandexQueue))
    }

    @Test
    fun aHistoryRowOfOneOfTwoJellyfinUsersGoesToThatUsersQueue() {
        val alex = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media", userId = "u1", userName = "alex", token = "t1"
        )
        val sam = alex.copy(userId = "u2", userName = "sam", token = "t2")
        val accounts = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("controller_history_two_users", android.content.Context.MODE_PRIVATE)
        }.apply { add(alex); add(sam) }
        val manager = manager()
        val controller = controller(queueManager = manager, jellyfin = accounts)
        val alexQueue = controller.queueWith(manager, alex.id.value, listOf(jellyfinTrack("a1"), jellyfinTrack("a2")))
        val samQueue = controller.queueWith(manager, sam.id.value, listOf(jellyfinTrack("s1"), jellyfinTrack("s2")))
        val yandexQueue = controller.queueWith(manager, anna.value, playlist("1", "2"))
        controller.switchedTo(yandexQueue)

        controller.playNowKeepQueue(jellyfinTrack("j9"), sam.id)
        controller.settle()

        assertEquals(samQueue, controller.activeQueue.value?.queue?.id)
        // Never played, so no cursor: the tapped track goes first and the queue's own tracks follow it
        assertEquals(listOf("j9", "s1", "s2"), controller.contentsOf(samQueue))
        assertEquals("j9", controller.currentTrack.value?.ref?.id)
        assertEquals(listOf("a1", "a2"), controller.contentsOf(alexQueue))
        assertEquals(listOf("1", "2"), controller.contentsOf(yandexQueue))

        // A row that recorded no account: the track's own server decides (its first signed-in user)
        controller.switchedTo(yandexQueue)
        controller.playNowKeepQueue(jellyfinTrack("j8"), null)
        controller.settle()

        assertEquals(alexQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j8", "a1", "a2"), controller.contentsOf(alexQueue))
        assertEquals(listOf("j9", "s1", "s2"), controller.contentsOf(samQueue))
    }

    @Test
    fun aHistoryRowOfTheOtherYandexAccountOnAJellyfinQueueGoesToThatAccountsQueue() {
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_two_yandex")
        val drivers = controller.playFromCar(anna, playlist("1", "2"), "1", PlaylistSource.SEARCH).let { controller.settle(); controller.activeQueue.value!!.queue.id }
        controller.playFromCar(passenger, playlist("7", "8"), "7", PlaylistSource.SEARCH)
        controller.settle()
        val passengers = controller.activeQueue.value!!.queue.id
        controller.switchedTo(drivers) // the driver is the last used Yandex account
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id

        controller.playNowKeepQueue(playlist("9").single(), passenger)
        controller.settle()

        assertEquals(passengers, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("7", "9", "8"), controller.contentsOf(passengers))
        assertEquals("9", controller.currentTrack.value?.idString)
        assertEquals(listOf("1", "2"), controller.contentsOf(drivers))
        assertEquals(listOf("j1", "j2"), controller.contentsOf(jellyfinQueue))
    }

    @Test
    fun aHistoryYandexRowOfNoSignedInAccountGoesToTheLastUsedYandexAccount() {
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_last_used")
        controller.playFromCar(anna, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.settle()
        val drivers = controller.activeQueue.value!!.queue.id
        controller.playFromCar(passenger, playlist("7", "8"), "7", PlaylistSource.SEARCH)
        controller.settle()
        val passengers = controller.activeQueue.value!!.queue.id
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id

        controller.playNowKeepQueue(playlist("9").single(), org.tegro.yamp.domain.account.AccountId.yandex("999")) // signed out
        controller.settle()

        assertEquals(passengers, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("7", "9", "8"), controller.contentsOf(passengers))

        controller.switchedTo(jellyfinQueue)
        controller.playNowKeepQueue(playlist("6").single(), null) // no account recorded
        controller.settle()

        assertEquals(listOf("7", "9", "6", "8"), controller.contentsOf(passengers))
        assertEquals(listOf("1", "2"), controller.contentsOf(drivers))
    }

    @Test
    fun aHistoryRowWhoseAccountHasOnlyAnEmptyQueuePlaysInIt() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_empty")
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val empty = controller.createQueue("Empty", anna.value).let { controller.settle(); controller.queues.value.single { it.queue.name == "Empty" }.queue.id }

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals(empty, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("9"), controller.contentsOf(empty))
        assertEquals("9", controller.currentTrack.value?.idString)
        assertEquals(resolver.url("9"), engine.played.last().url)
    }

    @Test
    fun aHistoryRowWhoseAccountHasOnlyMyWaveGetsAQueueOfItsOwn() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_wave_only")
        controller.ensureWaveQueue(anna)
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val wave = controller.queues.value.single { it.queue.kind == QueueKind.WAVE }.queue.id

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        val own = controller.activeQueue.value!!.queue
        assertEquals(QueueKind.STATIC, own.kind)
        assertEquals(anna.value, own.account)
        assertEquals(listOf("9"), controller.contentsOf(own.id))
        assertEquals("the wave is the app's", emptyList<String>(), controller.contentsOf(wave))
        assertEquals(resolver.url("9"), engine.played.last().url)
    }

    // region A start in an account takes only an ordinary queue of the user's: never its wave, a radio or its offline mix

    /** A queue's `updatedAt` is in milliseconds: what is written next is later. */
    private fun tick() = Thread.sleep(5)

    /** [account]'s offline mix holding [tracks], made active and the latest updated. */
    private fun mixQueue(manager: QueueManager, account: String, tracks: List<Track>): Long = await {
        val queue = manager.create("Offline mix", account = account)
        manager.switchTo(queue.id, null)
        manager.replaceActive(tracks, PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", account)
        queue.id
    }

    @Test
    fun aPageOfAnAccountWithOnlyMyWaveGetsAQueueOfItsOwnAndTheWaveStays() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val wave = await { manager.waveQueue(passenger.value, "My Wave").id }
        controller.addToQueue(wave, playlist("7", "8"), passenger)
        controller.settle()

        controller.playFromCar(passenger, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.settle()

        val own = controller.activeQueue.value!!.queue
        assertNotEquals(wave, own.id)
        assertEquals(QueueKind.STATIC, own.kind)
        assertEquals(passenger.value, own.account)
        assertEquals(listOf("1", "2"), controller.contentsOf(own.id))
        assertEquals(listOf("7", "8"), controller.contentsOf(wave))
    }

    @Test
    fun aPageNeverReplacesTheRadioThatPlaysOrIsTheAccountsOnlyQueue() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val seed = playlist("7")
        val radio = await {
            manager.startRadio(RadioTarget.New, "yandex:track:7", "Radio", false, seed, account = passenger.value)
                .also { manager.switchTo(it.id, null) }.id
        }

        controller.playFromCar(passenger, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.settle()

        assertNotEquals(radio, controller.activeQueue.value!!.queue.id)
        assertEquals(QueueKind.STATIC, controller.activeQueue.value!!.queue.kind)
        assertEquals(listOf("7"), controller.contentsOf(radio))
    }

    @Test
    fun aCarStartNeverReplacesAnOfflineMixWhetherItPlaysOrNot() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val own = controller.queueWith(manager, anna.value, playlist("1", "2"))
        tick()
        val mix = mixQueue(manager, anna.value, playlist("5", "6"))

        // The mix is what plays: the car queue takes the list
        controller.playFromCar(anna, playlist("3", "4"), "3", PlaylistSource.SEARCH)
        controller.settle()
        val car = controller.activeQueue.value!!.queue.id
        assertTrue(car !in listOf(own, mix))
        assertEquals(listOf("3", "4"), controller.contentsOf(car))

        // Another account's queue plays: the car queue again, never the mix or a queue with music
        controller.queueWith(manager, passenger.value, playlist("8")).also { controller.switchedTo(it) }
        controller.playFromCar(anna, playlist("9"), "9", PlaylistSource.SEARCH)
        controller.settle()

        assertEquals(car, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("9"), controller.contentsOf(car))
        assertEquals(listOf("1", "2"), controller.contentsOf(own))
        assertEquals(listOf("5", "6"), controller.contentsOf(mix))
    }

    @Test
    fun anAccountWithOnlyAnOfflineMixGetsAQueueOfItsOwn() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val mix = mixQueue(manager, anna.value, playlist("5", "6"))

        controller.playFromCar(anna, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.settle()

        assertNotEquals(mix, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("5", "6"), controller.contentsOf(mix))
        assertEquals(listOf("1", "2"), controller.contentsOf(controller.activeQueue.value!!.queue.id))
    }

    @Test
    fun aHistoryTapNeverAddsIntoAnOfflineMix() {
        val manager = manager()
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_mix")
        val own = controller.queueWith(manager(), anna.value, playlist("1", "2"))
        tick()
        val mix = mixQueue(manager(), anna.value, playlist("5", "6"))
        val passengersMix = mixQueue(manager(), passenger.value, playlist("7"))
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals(own, controller.activeQueue.value!!.queue.id)
        assertEquals(listOf("9", "1", "2"), controller.contentsOf(own))
        assertEquals(listOf("5", "6"), controller.contentsOf(mix))

        // An account whose only queue is its mix: a new queue gets the track
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        controller.playNowKeepQueue(playlist("3").single(), passenger)
        controller.settle()

        assertEquals(passenger.value, controller.activeQueue.value!!.queue.account)
        assertEquals(listOf("3"), controller.contentsOf(controller.activeQueue.value!!.queue.id))
        assertEquals(listOf("7"), controller.contentsOf(passengersMix))
    }

    // region B1: a History tap goes into the playing queue only when [queueTakesRow] says so

    /** Alex's and Sam's queues (two users of one server, each holding two tracks), Alex's on the screen, never played. */
    private class TwoUsersQueues(val users: TwoUsers, val alexQueue: Long, val samQueue: Long)

    private fun PlaybackController.twoUsersQueues(users: TwoUsers, manager: QueueManager, active: org.tegro.yamp.domain.account.AccountId): TwoUsersQueues {
        val alexQueue = queueWith(manager, users.alex.value, listOf(jellyfinTrack("a1"), jellyfinTrack("a2")))
        val samQueue = queueWith(manager, users.sam.value, listOf(jellyfinTrack("s1"), jellyfinTrack("s2")))
        switchedTo(if (active == users.alex) alexQueue else samQueue)
        return TwoUsersQueues(users, alexQueue, samQueue)
    }

    @Test
    fun aHistoryRowOfSamNeverGoesIntoAlexsQueue() {
        val manager = manager()
        val users = twoJellyfinUsers("controller_b1_sam_row", manager)
        val controller = users.controller
        val q = controller.twoUsersQueues(users, manager, users.alex)

        controller.playNowKeepQueue(jellyfinTrack("j9"), users.sam)
        controller.settle()
        engine.sounds()

        assertEquals("Sam's queue is active", q.samQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j9", "s1", "s2"), controller.contentsOf(q.samQueue))
        assertEquals("the track is the cursor", 0, controller.activeQueue.value?.cursorIndex)
        assertEquals("Alex's queue is untouched", listOf("a1", "a2"), controller.contentsOf(q.alexQueue))
        assertEquals("http://10.0.2.2:8096/Audio/j9/universal", engine.played.last().url)
        assertEquals("the heart and the screen follow Sam", users.sam, controller.playingAccount)
        assertEquals(users.sam, controller.playingAccountFlow.value)
        val row = await {
            history.awaitIdle()
            db.historyDao().recent(listOf(users.sam.value), 10).first()
        }
        assertEquals("reported under Sam", users.sam.value, row.first().account)
    }

    @Test
    fun aHistoryRowOfAlexNeverGoesIntoSamsQueue() {
        val manager = manager()
        val users = twoJellyfinUsers("controller_b1_alex_row", manager)
        val controller = users.controller
        val q = controller.twoUsersQueues(users, manager, users.sam)

        controller.playNowKeepQueue(jellyfinTrack("j9"), users.alex)
        controller.settle()

        assertEquals(q.alexQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j9", "a1", "a2"), controller.contentsOf(q.alexQueue))
        assertEquals(listOf("s1", "s2"), controller.contentsOf(q.samQueue))
        assertEquals(users.alex, controller.playingAccount)
    }

    @Test
    fun aHistoryRowOfTheQueuesOwnUserIsInsertedWithoutASwitch() {
        val manager = manager()
        val users = twoJellyfinUsers("controller_b1_same_user", manager)
        val controller = users.controller
        val q = controller.twoUsersQueues(users, manager, users.alex)

        controller.playNowKeepQueue(jellyfinTrack("j9"), users.alex)
        controller.settle()

        assertEquals(q.alexQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j9", "a1", "a2"), controller.contentsOf(q.alexQueue))
        assertEquals(listOf("s1", "s2"), controller.contentsOf(q.samQueue))
        assertEquals("j9", controller.currentTrack.value?.ref?.id)
    }

    @Test
    fun aLegacyHistoryRowWithNoRecordedUserLeavesItToTheServer() {
        val manager = manager()
        val users = twoJellyfinUsers("controller_b1_legacy", manager)
        val controller = users.controller
        val q = controller.twoUsersQueues(users, manager, users.sam)

        // The playing queue is on the server: it takes the track, whoever its user is
        controller.playNowKeepQueue(jellyfinTrack("j9"), null)
        controller.settle()
        assertEquals(q.samQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j9", "s1", "s2"), controller.contentsOf(q.samQueue))

        // A queue of another service: the server's first user
        val yandex = controller.queueWith(manager, anna.value, playlist("1", "2"))
        controller.switchedTo(yandex)
        controller.playNowKeepQueue(jellyfinTrack("j8"), null)
        controller.settle()
        assertEquals(q.alexQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("j8", "a1", "a2"), controller.contentsOf(q.alexQueue))
    }

    @Test
    fun aHistoryRowOfAnotherServerStartsNothing() {
        val manager = manager()
        val users = twoJellyfinUsers("controller_b1_gone", manager)
        val controller = users.controller
        val q = controller.twoUsersQueues(users, manager, users.alex)
        val otherServer = Track(
            ref = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv2").track("x1"), title = "Song x1", artists = emptyList(),
            album = null, durationMs = 180_000L, cover = null, explicit = false
        )
        engine.calls.clear()

        controller.playNowKeepQueue(otherServer, users.alex)
        controller.playNowKeepQueue(otherServer, null)
        controller.settle()

        assertEquals(q.alexQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("a1", "a2"), controller.contentsOf(q.alexQueue))
        assertEquals(listOf("s1", "s2"), controller.contentsOf(q.samQueue))
        assertTrue("nothing was asked of the engine: ${engine.names}", engine.calls.isEmpty())
    }

    @Test
    fun aHistoryRowOfARemovedUserWhoseServerHasNoOtherUserStartsNothing() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        engine.calls.clear()
        val removed = org.tegro.yamp.domain.account.AccountId.jellyfin("srv1", "u2")

        controller.playNowKeepQueue(jellyfinTrack("j9"), removed)
        controller.settle()

        assertEquals(listOf("1", "2"), controller.currentPlaylist.value.ids)
        assertEquals("1", controller.currentTrack.value?.idString)
        assertTrue("nothing was asked of the engine: ${engine.names}", engine.calls.isEmpty())
    }

    @Test
    fun aHistoryYandexRowOnAnotherYandexAccountsQueueIsInsertedThere() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val own = controller.activeQueue.value!!.queue.id

        controller.playNowKeepQueue(playlist("9").single(), passenger)
        controller.settle()

        assertEquals("any Yandex queue takes a Yandex row (D57)", own, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("1", "9", "2"), controller.contentsOf(own))
    }

    @Test
    fun aHistoryYandexRowNeverGoesIntoMyWave() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("1", playlist("1", "2"))
        val own = controller.activeQueue.value!!.queue.id
        controller.ensureWaveQueue(anna)
        controller.settle()
        val wave = controller.queues.value.single { it.queue.kind == QueueKind.WAVE }.queue.id
        controller.switchedTo(wave)

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals("the account's ordinary queue", own, controller.activeQueue.value?.queue?.id)
        assertEquals(QueueKind.STATIC, controller.activeQueue.value?.queue?.kind)
        assertEquals(listOf("9"), controller.contentsOf(own).filter { it == "9" })
        assertEquals("the wave is the app's", emptyList<String>(), controller.contentsOf(wave))
        assertEquals(resolver.url("9"), engine.played.last().url)
    }

    @Test
    fun aHistoryYandexRowNeverGoesIntoARadio() {
        val controller = controller()
        val library = playlist("1", "2", "3")
        controller.playing("1", library)
        val own = controller.activeQueue.value!!.queue.id
        stations["track:1"] = ArrayDeque(listOf(listOf("r1", "r2", "r3")))
        controller.startNewRadio(radioSeed("1"), anna, keepHistory = false, track = library[0])
        controller.awaitPlaylist(4)
        val radio = controller.queues.value.single { it.queue.kind == QueueKind.RADIO }.queue.id
        val radioBefore = controller.contentsOf(radio)

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals(own, controller.activeQueue.value?.queue?.id)
        assertTrue("9" in controller.contentsOf(own))
        assertEquals("the radio's list is its station's", radioBefore, controller.contentsOf(radio))
    }

    @Test
    fun aHistoryYandexRowNeverGoesIntoTheOfflineMix() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val own = controller.queueWith(manager, anna.value, playlist("1", "2"))
        tick()
        val mix = mixQueue(manager, anna.value, playlist("5", "6"))
        controller.settle()
        assertEquals("the mix is what plays", mix, controller.activeQueue.value?.queue?.id)

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals(own, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("9", "1", "2"), controller.contentsOf(own))
        assertEquals(listOf("5", "6"), controller.contentsOf(mix))
    }

    @Test
    fun aHistoryRowOfAnAccountWithoutPlusSwitchesAwayFromNothingWhileMyWavePlays() {
        auth.allAccounts.value = auth.allAccounts.value + second.copy(hasPlus = false, plusCheckedAt = 5_000L)
        val manager = manager()
        val controller = controller(queueManager = manager)
        val wave = await { manager.waveQueue(anna.value, "My Wave").id }
        controller.switchedTo(wave)
        engine.calls.clear()

        controller.playNowKeepQueue(playlist("9").single(), rockId)
        controller.settle()

        assertEquals("the refusal: nothing is switched", wave, controller.activeQueue.value?.queue?.id)
        assertEquals(emptyList<String>(), controller.contentsOf(wave))
        assertTrue("nothing was asked of the engine: ${engine.names}", engine.calls.isEmpty())
    }

    // endregion

    // region B2: "Add to end" / "Play next" answer how many tracks really went in

    @Test
    fun addToEndAfterSwitchingToAJellyfinQueueInsertsNoYandexTrackAndAnswersZero() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_b2_switched")
        controller.playTrack("1", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.settle()
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id

        assertEquals(0, await { controller.addToEnd(playlist("7", "8"), anna).await() })
        assertEquals(0, await { controller.playNextTracks(playlist("7", "8"), anna).await() })

        assertEquals(listOf("j1", "j2"), controller.contentsOf(jellyfinQueue))
        assertEquals(jellyfinQueue, controller.activeQueue.value?.queue?.id)
    }

    @Test
    fun addToEndAnswersTheRealCountOfAPartialFit() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_b2_partial")
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val mixed = listOf(jellyfinTrack("j3"), track("7"), jellyfinTrack("j4"))

        assertEquals(2, await { controller.addToEnd(mixed, home.id).await() })
        assertEquals(listOf("j1", "j2", "j3", "j4"), controller.activeQueue.value!!.tracks.map { it.ref.id })
        assertEquals(1, await { controller.playNextTracks(listOf(jellyfinTrack("j5"), track("8")), home.id).await() })
        assertEquals(listOf("j1", "j5", "j2", "j3", "j4"), controller.activeQueue.value!!.tracks.map { it.ref.id })
        assertEquals("all of a list that fits", 2, await { controller.addToEnd(listOf(jellyfinTrack("j6"), jellyfinTrack("j7")), home.id).await() })
    }

    @Test
    fun aJellyfinAlbumAddedWithNoQueueCreatesAQueueOfItsOwnAccount() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_b2_no_queue")

        assertEquals(2, await { controller.addToEnd(jellyfinTracks, home.id).await() })

        val queue = controller.activeQueue.value!!
        assertEquals("not the last used Yandex account's queue (D84)", home.id.value, queue.queue.account)
        assertEquals("Home Media", queue.queue.name)
        assertEquals(listOf("j1", "j2"), queue.tracks.map { it.ref.id })
    }

    @Test
    fun aJellyfinAlbumPlayedNextWithNoQueueStartsInItsOwnAccountsQueue() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_b2_next_no_queue")

        assertEquals(2, await { controller.playNextTracks(jellyfinTracks, home.id).await() })
        controller.settle()

        assertEquals(home.id.value, controller.activeQueue.value?.queue?.account)
        assertEquals(listOf("j1", "j2"), controller.activeQueue.value!!.tracks.map { it.ref.id })
        assertEquals("http://10.0.2.2:8096/Audio/j1/universal", engine.played.last().url)
    }

    @Test
    fun aYandexListAddedWithNoQueueGoesToTheTargetsAccountsQueue() {
        val controller = controller()
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())

        assertEquals(2, await { controller.addToEnd(playlist("7", "8"), passenger).await() })

        assertEquals(passenger.value, controller.activeQueue.value?.queue?.account)
        assertEquals(listOf("7", "8"), controller.activeQueue.value!!.tracks.map { it.ref.id })
    }

    // endregion

    @Test
    fun aListThatLeavesTheWaveNeverLandsOnAnOfflineMix() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val own = controller.queueWith(manager, anna.value, playlist("1"))
        tick()
        val mix = mixQueue(manager, anna.value, playlist("5", "6"))
        val wave = await { manager.waveQueue(anna.value, "My Wave").id }
        controller.switchedTo(wave)

        controller.playTrack("2", playlist("2", "3"), PlaylistSource.SEARCH)
        controller.settle()

        // Neither the mix nor the own queue with music is taken (D125)
        assertTrue(controller.activeQueue.value!!.queue.id !in listOf(own, mix, wave))
        assertEquals(listOf("1"), controller.contentsOf(own))
        assertEquals(listOf("5", "6"), controller.contentsOf(mix))
    }

    @Test
    fun aSecondTapInTheSameListMovesTheCursorAndKeepsTheQueue() {
        val controller = controller()
        controller.playFromCar(anna, playlist("1", "2", "3"), "1", PlaylistSource.LIBRARY)
        controller.settle()
        val before = controller.activeQueue.value!!

        controller.playFromCar(anna, playlist("1", "2", "3"), "3", PlaylistSource.SEARCH)
        controller.settle()

        val after = controller.activeQueue.value!!
        assertEquals("the same entries, not written again", before.entries.map { it.entryId }, after.entries.map { it.entryId })
        assertEquals("and the source it had", before.queue.origin, after.queue.origin)
        assertEquals("3", controller.currentTrack.value?.idString)
        assertEquals("3", engine.played.last().trackId)
    }

    // endregion

    @Test
    fun aHistoryRowNoSignedInAccountCanTakeStartsNothing() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        controller.playing("1", playlist("1", "2"))

        controller.playNowKeepQueue(jellyfinTrack("j9"), null) // its server is signed out
        controller.settle()

        assertEquals(listOf("1", "2"), controller.currentPlaylist.value.ids)
        assertEquals("1", controller.currentTrack.value?.idString)
        assertTrue("nothing was asked of the engine: ${engine.names}", engine.calls.isEmpty())
        assertTrue(journal.state.value.events.any { it.kind == PlaybackJournal.Kind.STOP && it.detail == "no-account" })
    }

    @Test
    fun aHistoryRowOfAnAccountWithoutPlusSwitchesNothing() {
        auth.allAccounts.value = auth.allAccounts.value + second.copy(hasPlus = false, plusCheckedAt = 5_000L)
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_no_plus")
        val manager = manager()
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val jellyfinQueue = controller.activeQueue.value!!.queue.id
        val refused = await { manager.create("Rock", account = rockId.value) }
        controller.addToQueue(refused.id, playlist("7", "8"), rockId)
        controller.settle()
        engine.sounds()
        engine.calls.clear()

        controller.playNowKeepQueue(playlist("9").single(), rockId)
        controller.settle()

        assertEquals(jellyfinQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(listOf("7", "8"), controller.contentsOf(refused.id))
        assertTrue("what played plays on: ${engine.names}", engine.calls.isEmpty())
    }

    /** With no active queue the row's account decides too: a Jellyfin track never starts a Yandex queue (D84). */
    @Test
    fun aHistoryJellyfinRowWithoutAQueueStartsOneOfItsAccount() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_history_no_queue")

        controller.playNowKeepQueue(jellyfinTracks[0], home.id)
        controller.settle()

        assertEquals(home.id.value, controller.activeQueue.value?.queue?.account)
        assertEquals("a default queue is named after the server (D83)", "Home Media", controller.activeQueue.value?.queue?.name)
        assertEquals(listOf("j1"), controller.activeQueue.value!!.tracks.map { it.ref.id })
        assertEquals("http://10.0.2.2:8096/Audio/j1/universal", engine.played.last().url)
    }

    // endregion

    /** The history records what sounded, with its queue; a track skipped before it sounded is not listed. */
    @Test
    fun theHistoryListsTheTracksThatSoundedWithTheirQueue() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        controller.playNext()
        controller.settle()
        controller.playNext() // "2" never rendered audio
        controller.settle()
        engine.sounds()

        val rows = await {
            history.awaitIdle()
            db.historyDao().recent(auth.getAllAccounts().map { it.accountId().value }, 10).first()
        }
        assertEquals(listOf("3", "1"), rows.map { it.trackId })
        assertEquals(context.getString(R.string.queue_main_name), rows[0].queueName)
        assertEquals(controller.activeQueue.value?.queue?.id, rows[0].queueId)
    }

    @Test
    fun nextToAWarmTrackStartsAtOnceEvenWhenItsLinkIsNoLongerCached() {
        // 2026-11-15 head-unit log: "skip→request 1257 ms" after a skip to a warm next track — the old track
        // faded out at once, then the controller fetched the link again before handing the track to the engine
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        engine.warm += "2"
        resolver.pending = CompletableDeferred() // a slow link: never answers in this test
        resolver.fetched.clear()

        controller.playNext()
        controller.settle()

        assertEquals("the engine gets the warm track without waiting for a link", listOf("2"), engine.played.map { it.trackId })
        assertFalse("no link fetch for the warm track", "2" in resolver.fetched)
        resolver.pending!!.complete(Unit)
    }

    @Test
    fun nextFadesTheOldTrackOutAndPreviousGoesBackOnlyWithinTheFirstThreeSeconds() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        engine.warm += "2"

        controller.playNext()
        controller.settle()

        assertEquals("the next track is ready: the old one fades out now", "fadeOutForSkip", engine.names.first())
        assertEquals(listOf("2"), engine.played.map { it.trackId })
        assertFalse(engine.played.single().pick)

        engine.progress.value = PlaybackQueue.RESTART_ON_PREV_THRESHOLD_MS - 1
        engine.calls.clear()
        controller.playPrev()
        controller.settle()
        assertEquals("fadeOutForSkip", engine.names.first())
        assertEquals(listOf("1"), engine.played.map { it.trackId })

        engine.progress.value = 5_000
        engine.calls.clear()
        controller.playPrev()
        controller.settle()
        assertEquals(listOf(Call("seekTo", positionMs = 0L)), engine.calls)
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    // --- playPreviousTrack: a swipe right on the cover is ALWAYS the previous track (Phase 11-a, C) ---

    @Test
    fun aSwipeToThePreviousTrackIgnoresTheThreeSecondRestartWhilePrevKeepsIt() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        engine.progress.value = PlaybackQueue.RESTART_ON_PREV_THRESHOLD_MS + 2_000

        controller.playPrev()
        controller.settle()
        assertEquals("the Prev button restarts after three seconds", listOf(Call("seekTo", positionMs = 0L)), engine.calls)
        assertEquals("2", controller.currentTrack.value?.idString)

        engine.calls.clear()
        controller.playPreviousTrack()
        controller.settle()
        assertEquals("the swipe goes back as Prev does within three seconds: overlap fade, then the entry", "fadeOutForSkip", engine.names.first())
        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertFalse(engine.played.single().pick)
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    @Test
    fun aSwipeToThePreviousTrackWithinThreeSecondsGoesBackToo() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        engine.progress.value = 1_000

        controller.playPreviousTrack()
        controller.settle()

        assertEquals(listOf("1"), engine.played.map { it.trackId })
    }

    @Test
    fun aSwipeToThePreviousTrackOnTheFirstEntryRestartsItFromTheStart() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        engine.progress.value = 5_000

        controller.playPreviousTrack()
        controller.settle()

        assertEquals(listOf(Call("seekTo", positionMs = 0L)), engine.calls)
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    @Test
    fun aShuffledQueueHasNoPreviousTrackSoTheSwipeRestartsTheCurrentOne() {
        val controller = controller()
        controller.playing("3", playlist("1", "2", "3", "4", "5"))
        controller.setShuffle(true)
        controller.settle()
        assertEquals("the current track leads the new order", 0, controller.activeQueue.value!!.cursorIndex)
        engine.progress.value = 5_000
        engine.calls.clear()

        controller.playPreviousTrack()
        controller.settle()

        assertEquals(listOf(Call("seekTo", positionMs = 0L)), engine.calls)
        assertEquals("3", controller.currentTrack.value?.idString)
    }

    @Test
    fun aSwipeToThePreviousTrackPassesOverAnExplicitTrackWhenSkippingExplicitIsOn() {
        val controller = controller()
        resolver.urls["2"] = resolver.url("2")
        val tracks = playlist("1", "3").let { listOf(it[0], dto("2").copy(contentWarning = "explicit").toTrack(), it[1]) }
        settings.skipExplicit.value = true
        controller.playing("3", tracks)
        engine.progress.value = 5_000

        controller.playPreviousTrack()
        controller.settle()

        assertEquals("the explicit 2 is passed over", listOf("1"), engine.played.map { it.trackId })
    }

    @Test
    fun withOnlyAnExplicitTrackBeforeItAndSkippingOnTheSwipeRestartsTheCurrentTrack() {
        val controller = controller()
        val tracks = listOf(dto("1").copy(contentWarning = "explicit").toTrack(), track("2"))
        tracks.forEach { resolver.urls[it.idString] = resolver.url(it.idString) }
        settings.skipExplicit.value = true
        controller.playing("2", tracks)
        engine.progress.value = 5_000

        controller.playPreviousTrack()
        controller.settle()

        assertEquals(listOf(Call("seekTo", positionMs = 0L)), engine.calls)
    }

    @Test
    fun aSwipeToThePreviousTrackPassesOverATrackOnAnAbsentVolume() {
        val local = LocalFiles("controller_local_swipe_prev")
        val controller = local.controller()
        val tracks = listOf(local.track("SD/Music/01.mp3"), local.track("USB/Music/02.mp3"), local.track("SD/Music/03.mp3"))
        controller.playFromCar(org.tegro.yamp.domain.account.AccountId.local(), tracks, "SD/Music/03.mp3", PlaylistSource.SEARCH)
        controller.settle()
        engine.sounds()
        local.mount("USB", mounted = false)
        engine.progress.value = 5_000
        engine.calls.clear()

        controller.playPreviousTrack()
        controller.settle()

        assertEquals("02 is on the stick that is gone: passed over", listOf("SD/Music/01.mp3"), engine.played.map { it.trackId })
    }

    @Test
    fun aSwipeToThePreviousTrackOnAnFmStationStepsBackToTheStationBefore() {
        val controller = controller()
        val stations = org.tegro.yamp.data.provider.radio.FmRadio(context, RadioRepository(context)).stations()
        assertTrue(stations.size >= 2)
        controller.playRadioStation(stations[1])
        controller.settle()
        engine.sounds()
        engine.progress.value = 5_000
        engine.calls.clear()

        controller.playPreviousTrack()
        controller.settle()

        assertEquals("fadeOutForSkip", engine.names.first())
        assertEquals(stations[0].streamUrl, engine.played.last().url)
    }

    @Test
    fun aRefusedSwipeToThePreviousTrackChangesNothing() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3"))
        auth.updatePlus("1001", hasPlus = false, checkedAt = 9_000L)
        engine.calls.clear()

        controller.playPreviousTrack()
        controller.settle()

        assertTrue("no fade, no stop, no start: ${engine.names}", engine.calls.isEmpty())
        assertEquals("2", controller.currentTrack.value?.idString)
        assertFalse("not 'loading'", controller.isStarting.value)
    }

    @Test
    fun aSwipeToThePreviousTrackIsAJournalledTap() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        controller.playTrack("2", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.sounds()

        controller.playPreviousTrack()
        controller.settle()

        val taps = journal.state.value.events.filter { it.kind == PlaybackJournal.Kind.TAP }.map { it.detail to it.title }
        assertEquals(listOf("pick" to "Track 2", "prev (swipe)" to "Track 2"), taps)
    }

    @Test
    fun nextToATrackStillToLoadKeepsTheOldOnePlayingUntilItIsReady() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))

        controller.playNext()
        controller.settle()

        assertFalse("no fade into silence while the next one loads", "fadeOutForSkip" in engine.names)
        assertEquals(listOf(Call("playTrack", "2", resolver.url("2"), 0L, pick = true)), engine.played)
    }

    @Test
    fun aTrackPickedWhileOneSoundsLoadsFirstAndLeavesTheCurrentOneAlone() {
        val controller = controller()
        val list = playlist("1", "2", "3")
        controller.playing("1", list)

        // The car's next-track artwork, a queue row, a list: the user picks a track while one plays
        controller.playTrack("3", list, PlaylistSource.LIBRARY)
        controller.settle()

        assertFalse("the current track is not touched before the pick is ready", "fadeOutForSkip" in engine.names)
        assertEquals(listOf(Call("playTrack", "3", resolver.url("3"), 0L, pick = true)), engine.played)
    }

    @Test
    fun aPickThatFailsGoesBackToTheTrackThatPlaysOn() {
        val controller = controller()
        val list = playlist("1", "2", "3")
        controller.playing("1", list)
        controller.playTrack("3", list, PlaylistSource.LIBRARY)
        controller.settle()
        engine.calls.clear()

        // The engine gave the pick up and plays "1" on
        engine.currentTrackId.value = "1"
        check(engine.playbackErrorEvent.tryEmit(PlaybackFailure("3", 0L, PlaybackFailure.PICK_FAILED)))
        controller.settle()

        assertEquals("1", controller.currentTrack.value?.idString)
        assertTrue("no retry, no skip", engine.played.isEmpty())
    }

    @Test
    fun aTrackPickedWhilePausedIsAnOrdinaryStart() {
        val controller = controller()
        val list = playlist("1", "2", "3")
        controller.playing("1", list)
        engine.isPlaying.value = false

        controller.playTrack("2", list, PlaylistSource.LIBRARY)
        controller.settle()

        assertFalse("fadeOutForSkip" in engine.names)
        assertEquals(listOf(Call("playTrack", "2", resolver.url("2"), 0L, pick = false)), engine.played)
    }

    @Test
    fun theEndOfALibraryQueueLoopsToItsStartWithoutAFade() {
        val controller = controller()
        controller.playing("3", playlist("1", "2", "3"))

        controller.playNext(isAuto = true)
        controller.settle()

        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertFalse("an automatic transition keeps the crossfade", "fadeOutForSkip" in engine.names)
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    @Test
    fun withRepeatOffTheQueueEndsAtItsLastTrack() {
        val controller = controller()
        controller.playing("2", playlist("1", "2"))
        controller.setRepeat(RepeatMode.OFF)
        controller.settle()

        controller.playNext(isAuto = true)
        controller.settle()

        assertTrue("nothing else starts", engine.played.isEmpty())
        assertTrue("the engine is stopped", "stop" in engine.names)
        assertEquals("the last track stays on screen", "2", controller.currentTrack.value?.idString)
        assertFalse(controller.isPlaying.value)
    }

    @Test
    fun aSavedSessionComesBackPausedAtItsPosition() {
        val first = controller()
        first.playing("2", playlist("1", "2", "3"))
        engine.progress.value = 42_000
        first.persistNow()
        first.settle()

        val engineAfterRestart = FakePlayerRepository(context)
        val second = controller(engineAfterRestart)

        // The restore ran on an IO thread; the mirrored flows settle a moment after the session is back
        assertEquals("2", await { second.currentTrack.first { it != null } }?.idString)
        assertEquals(listOf("1", "2", "3"), second.currentPlaylist.value.ids)
        assertEquals(PlaylistSource.LIBRARY, second.currentSource.value)
        assertEquals(42_000L, await { second.progress.first { it == 42_000L } })
        assertTrue("restored paused: the engine is not started", engineAfterRestart.played.isEmpty())
        assertFalse(second.isPlaying.value)
        assertNull("the session lives in the queue table, not in the json file", await { store.load() })
    }

    @Test
    fun theOldSessionFileBecomesTheMainQueueOnFirstStart() {
        val queue = playlist("1", "2", "3")
        await { store.save(PlaybackSnapshot(userFolder = "driver", source = "LIBRARY", queue = queue.map { it.toYandexTrack() }, currentTrackId = "2", positionMs = 7_000L)) }

        val controller = controller()

        assertEquals("2", await { controller.currentTrack.first { it != null } }?.idString)
        assertEquals(context.getString(R.string.queue_main_name), controller.activeQueue.value?.queue?.name)
        assertEquals(listOf("1", "2", "3"), controller.currentPlaylist.value.ids)
        assertEquals(PlaylistSource.LIBRARY, controller.currentSource.value)
        assertEquals(7_000L, await { controller.progress.first { it == 7_000L } })
        assertTrue("shown paused", engine.played.isEmpty())
        assertNull("imported once: the file is gone", await { store.load() })
    }

    @Test
    fun pausingWhileTheLinkIsStillBeingResolvedCancelsTheStart() {
        val controller = controller()
        val queue = playlist("1", "2")
        resolver.pending = CompletableDeferred()

        controller.playTrack("1", queue, PlaylistSource.LIBRARY)
        controller.settle()
        assertTrue(controller.isStarting.value)
        assertTrue("no link yet, nothing to play", engine.played.isEmpty())

        controller.pause()
        assertFalse(controller.isStarting.value)
        assertTrue("pause" in engine.names)

        resolver.pending!!.complete(Unit)
        assertTrue("the link arriving after the pause starts nothing", engine.played.isEmpty())
        assertFalse(controller.isPlaying.value)
        assertEquals("the track stays on screen", "1", controller.currentTrack.value?.idString)
    }

    @Test
    fun aFailedStreamIsRetriedOnceWithAFreshLinkThenSkipped() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.calls.clear()

        engine.fail("1", positionMs = 30_000)

        assertEquals("the old link is forgotten", listOf("1"), resolver.evicted)
        assertEquals("the same track again, from where it broke", listOf(Call("playTrack", "1", resolver.url("1"), 30_000L)), engine.played)

        engine.calls.clear()
        engine.fail("1", positionMs = 30_000)
        controller.settle()

        // recoveryFor: already retried, one failed track in a row, no copy, good link → SKIP
        assertEquals(listOf("2"), engine.played.map { it.trackId })
        assertEquals("2", controller.currentTrack.value?.idString)
    }

    /** The provider says the link is gone (HTTP 404): no second try of the same track, the next one plays. */
    @Test
    fun aTrackTheServerSaysIsGoneIsSkippedWithoutARetry() {
        val controller = controller()
        controller.playTrack("1", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.calls.clear()

        engine.fail("1", positionMs = 30_000, httpCode = 404)
        controller.settle()

        assertEquals(listOf("2"), engine.played.map { it.trackId })
    }

    /** A refused session (Jellyfin 401) stops playback with a message: never a retry, never a skip loop. */
    @Test
    fun aRefusedSessionStopsPlaybackInsteadOfSkipping() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_jellyfin_fatal") {
            if (it == 401) org.tegro.yamp.domain.provider.MidTrackAction.FATAL else org.tegro.yamp.domain.provider.MidTrackAction.RESTART
        }
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        engine.calls.clear()

        engine.fail("j1", positionMs = 30_000, httpCode = 401)
        controller.settle()

        assertEquals("no retry, no next track", emptyList<String>(), engine.played.map { it.trackId })
        assertTrue("stopped", "stop" in engine.names)
        assertEquals("the track stays on screen", "j1", controller.currentTrack.value?.idString)
    }

    @Test
    fun aStreamThatBrokeOnTheStandbyIsAskedAfreshNextTime() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))

        // The engine never resolves (D74): it reports the spent link and the controller forgets it
        engine.staleStreamEvent.tryEmit("2")
        controller.settle()

        assertEquals(listOf("2"), resolver.evicted)
    }

    @Test
    fun aDownloadedTrackWhoseCopyIsGoneStreamsInstead() {
        val controller = controller()
        val queue = playlist("1", "2")
        resolver.copies += "1" // counted as downloaded, but its file is gone (the card was taken out)

        controller.playTrack("1", queue, PlaylistSource.LIBRARY)
        controller.settle()

        // The controller resolves (the engine used to): the network link, not an empty start
        assertEquals(listOf(Call("playTrack", "1", resolver.url("1"), 0L)), engine.played)
    }

    @Test
    fun removingTheNextTrackPreparesTheOneAfterIt() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3", "4"))

        controller.removeFromQueue("2")
        controller.settle()

        assertEquals(listOf("1", "3", "4"), controller.currentPlaylist.value.ids)
        assertEquals(listOf("3"), engine.prepared)
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    @Test
    fun undoingADislikeOfAQueuedTrackPutsItBackInItsPlace() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3", "4"))

        val undo = controller.onTrackDisliked("3", playingOnly = false)
        controller.settle()
        assertEquals(listOf("1", "2", "4"), controller.currentPlaylist.value.ids)

        controller.undoDislike(undo)
        controller.settle()
        assertEquals(listOf("1", "2", "3", "4"), controller.currentPlaylist.value.ids)
        assertEquals("the playing track is not touched", "1", controller.currentTrack.value?.idString)
    }

    @Test
    fun undoingADislikeOfThePlayingTrackBringsItBackAndPlaysItAgain() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3", "4"))

        val undo = controller.onTrackDisliked("2", playingOnly = false)
        controller.settle()
        assertEquals("the next one plays", "3", controller.currentTrack.value?.idString)
        assertEquals(listOf("1", "3", "4"), controller.currentPlaylist.value.ids)

        controller.undoDislike(undo)
        controller.settle()
        assertEquals("back in its place", listOf("1", "2", "3", "4"), controller.currentPlaylist.value.ids)
        assertEquals("and current again", "2", controller.currentTrack.value?.idString)
    }

    // region Dislike with nothing to skip to (Phase 11-a B-1): the playing entry always leaves the queue

    private val PlaybackController.cursorIndexNow get() = activeQueue.value?.cursorIndex

    @Test
    fun dislikingTheOnlyEntryLeavesAnEmptyActiveQueueAndStopsAndUndoPlaysItAgain() {
        val controller = controller()
        controller.playing("1", playlist("1"))
        val queueId = controller.activeQueue.value!!.queue.id
        engine.progress.value = 42_000

        val undo = controller.onTrackDisliked("1", playingOnly = false)
        controller.settle()

        assertEquals("the queue stays the active one", queueId, controller.activeQueue.value?.queue?.id)
        assertEquals("and is empty, like a new one", emptyList<String>(), controller.currentPlaylist.value.ids)
        assertNull("no current track", controller.currentTrack.value)
        assertTrue("the engine stops", "stop" in engine.names)
        assertTrue("nothing else starts", engine.played.isEmpty())
        assertFalse(controller.isPlaying.value)
        assertEquals("the entry is in the undo", 1, undo.removed.size)

        controller.undoDislike(undo)
        controller.settle()
        assertEquals(listOf("1"), controller.currentPlaylist.value.ids)
        assertEquals("1", controller.currentTrack.value?.idString)
        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertEquals("plays again from where it was", 42_000L, engine.played.single().positionMs)
    }

    @Test
    fun dislikingTheOnlyEntryWithRepeatOffIsTheSame() {
        val controller = controller()
        controller.playing("1", playlist("1"))
        controller.setRepeat(RepeatMode.OFF)
        controller.settle()

        controller.onTrackDisliked("1", playingOnly = false)
        controller.settle()

        assertEquals(emptyList<String>(), controller.currentPlaylist.value.ids)
        assertNull(controller.currentTrack.value)
        assertTrue("stop" in engine.names)
    }

    @Test
    fun dislikingTheLastOfSeveralWithRepeatOffStopsAndShowsTheNewLastPausedAndUndoPlaysItAgain() {
        val controller = controller()
        controller.playing("3", playlist("1", "2", "3"))
        controller.setRepeat(RepeatMode.OFF)
        controller.settle()
        engine.progress.value = 30_000

        val undo = controller.onTrackDisliked("3", playingOnly = false)
        controller.settle()

        assertEquals(listOf("1", "2"), controller.currentPlaylist.value.ids)
        assertEquals("the new last entry is the current track", "2", controller.currentTrack.value?.idString)
        assertEquals(1, controller.cursorIndexNow)
        assertTrue("the engine stops", "stop" in engine.names)
        assertTrue("nothing starts", engine.played.isEmpty())
        assertFalse("paused", controller.isPlaying.value)

        controller.undoDislike(undo)
        controller.settle()
        assertEquals(listOf("1", "2", "3"), controller.currentPlaylist.value.ids)
        assertEquals("3", controller.currentTrack.value?.idString)
        assertEquals(listOf("3"), engine.played.map { it.trackId })
        assertEquals(30_000L, engine.played.single().positionMs)
    }

    @Test
    fun dislikingTheLastOfSeveralWithRepeatAllSkipsToTheFirstAsBefore() {
        val controller = controller()
        controller.playing("3", playlist("1", "2", "3"))
        controller.setRepeat(RepeatMode.ALL)
        controller.settle()

        controller.onTrackDisliked("3", playingOnly = false)
        controller.settle()

        assertEquals(listOf("1", "2"), controller.currentPlaylist.value.ids)
        assertEquals("1", controller.currentTrack.value?.idString)
        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertFalse("stop" in engine.names)
    }

    @Test
    fun dislikingAMiddleEntryPlaysTheNextRemovesItAndUndoPutsItBackAtItsIndex() {
        val controller = controller()
        controller.playing("2", playlist("1", "2", "3", "4"))

        val undo = controller.onTrackDisliked("2", playingOnly = false)
        controller.settle()
        assertEquals(listOf("3"), engine.played.map { it.trackId })
        assertFalse("a skip, not a stop", "stop" in engine.names)
        assertEquals(listOf("1", "3", "4"), controller.currentPlaylist.value.ids)

        controller.undoDislike(undo)
        controller.settle()
        assertEquals(listOf("1", "2", "3", "4"), controller.currentPlaylist.value.ids)
        assertEquals("2", controller.currentTrack.value?.idString)
    }

    @Test
    fun aSecondDislikeOfTheSameTrackChangesNothingAndUndoesNothing() {
        val controller = controller()
        controller.playing("3", playlist("1", "2", "3"))
        controller.setRepeat(RepeatMode.OFF)
        controller.settle()

        controller.onTrackDisliked("3", playingOnly = false)
        val second = controller.onTrackDisliked("3", playingOnly = false)
        controller.settle()

        assertEquals(listOf("1", "2"), controller.currentPlaylist.value.ids)
        assertEquals("2", controller.currentTrack.value?.idString)
        assertEquals("one stop only", 1, engine.names.count { it == "stop" })
        assertEquals("no entry left to bring back", emptyList<Int>(), second.removed.map { it.index })

        controller.undoDislike(second)
        controller.settle()
        assertEquals("a stray Undo adds no duplicate", listOf("1", "2"), controller.currentPlaylist.value.ids)
    }

    @Test
    fun aDislikeThatComesAfterANextOnlyRemovesTheEntry() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))

        controller.playNext()
        val undo = controller.onTrackDisliked("1", playingOnly = false)
        controller.settle()

        assertEquals(listOf("2", "3"), controller.currentPlaylist.value.ids)
        assertEquals("the Next's track keeps playing", "2", controller.currentTrack.value?.idString)
        assertEquals(listOf("2"), engine.played.map { it.trackId })
        assertEquals(1, undo.removed.size)
        assertEquals("it was not playing: no resume", null, undo.cursorEntryId)
    }

    @Test
    fun aNextAskedAfterADislikeOfTheLastGoesFromTheNewLastOne() {
        val controller = controller()
        controller.playing("3", playlist("1", "2", "3"))
        controller.setRepeat(RepeatMode.OFF)
        controller.settle()

        controller.onTrackDisliked("3", playingOnly = false)
        controller.playNext()
        controller.settle()

        assertEquals(listOf("1", "2"), controller.currentPlaylist.value.ids)
        assertEquals("nothing follows 2: it stays shown", "2", controller.currentTrack.value?.idString)
        assertTrue("nothing starts", engine.played.isEmpty())
    }

    @Test
    fun otherCopiesOfTheDislikedTrackAreRemovedAndNeverSkippedTo() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "1", "3"))

        val undo = controller.onTrackDisliked("1", playingOnly = false)
        controller.settle()

        assertEquals(listOf("2", "3"), controller.currentPlaylist.value.ids)
        assertEquals("2", controller.currentTrack.value?.idString)
        assertEquals(listOf("2"), engine.played.map { it.trackId })

        controller.undoDislike(undo)
        controller.settle()
        assertEquals(listOf("1", "2", "1", "3"), controller.currentPlaylist.value.ids)
        assertEquals("1", controller.currentTrack.value?.idString)
    }

    @Test
    fun dislikingTheLastEntryWhoseOnlyOtherCopyIsInTheQueueEmptiesIt() {
        val controller = controller()
        controller.playing("1", playlist("1", "1"))

        controller.onTrackDisliked("1", playingOnly = false)
        controller.settle()

        assertEquals(emptyList<String>(), controller.currentPlaylist.value.ids)
        assertNull(controller.currentTrack.value)
        assertTrue(engine.played.isEmpty())
    }

    @Test
    fun dislikingTheTrackOfAWaveKeepsFetchingInsteadOfStopping() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("1", playlist("1", "2"))
        val wave = await { manager.waveQueue(anna.value, "My Wave") }
        await { manager.appendFetched(wave.id, playlist("w1")) }
        controller.switchQueue(wave.id, play = true)
        controller.settle()
        engine.sounds()
        engine.calls.clear()

        val undo = controller.onTrackDisliked("w1", playingOnly = false)
        controller.settle()

        assertFalse("a wave does not stop at its end: it fetches more", "stop" in engine.names)
        assertEquals("the entry stays until the batch arrives", listOf("w1"), controller.currentPlaylist.value.ids)
        assertEquals("so Undo has nothing to put back (no duplicate)", emptyList<Int>(), undo.removed.map { it.index })
    }

    // endregion

    // region R2-12: an account being signed out is gone for every start

    /** Anna plays her queue and Rock has one of his own; answers both ids. */
    private fun PlaybackController.playingWithRockBeside(manager: QueueManager): Pair<Long, Long> {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        playing("1", playlist("1", "2"))
        val annas = activeQueue.value!!.queue.id
        val rock = await { manager.create("Rock", account = rockId.value) }
        addToQueue(rock.id, playlist("7", "8"), rockId)
        settle()
        return annas to rock.id
    }

    @Test
    fun aPlayOrASwitchDuringASignOutDoesNotBringTheLeavingQueueBack() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val (annas, rock) = controller.playingWithRockBeside(manager)

        // The record is still there: the sign-out removes it last
        controller.leaveAccount(anna)
        controller.playFromCar(anna, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.switchQueue(annas)
        controller.settle()

        assertEquals(rock, controller.activeQueue.value!!.queue.id)
    }

    @Test
    fun aPauseDuringASignOutDoesNotCancelTheLeave() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val (_, rock) = controller.playingWithRockBeside(manager)

        controller.leaveAccount(anna)
        controller.pause()
        controller.settle()

        assertEquals(rock, controller.activeQueue.value!!.queue.id)
    }

    @Test
    fun aStartAskedForBeforeAnotherAccountLeavesStillRuns() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        val (annas, rock) = controller.playingWithRockBeside(manager)

        controller.switchQueue(annas)
        controller.playTrack("2", playlist("1", "2"), PlaylistSource.LIBRARY)
        controller.leaveAccount(rockId)
        controller.settle()

        assertEquals(annas, controller.activeQueue.value!!.queue.id)
        assertEquals("2", controller.currentTrack.value?.idString)
        controller.switchQueue(rock)
        controller.settle()
        assertEquals("the leaving queue is not switched to", annas, controller.activeQueue.value!!.queue.id)

        controller.accountLeft(rockId)
        controller.switchQueue(rock)
        controller.settle()
        assertEquals("a sign-out that is over holds nothing back", rock, controller.activeQueue.value!!.queue.id)
    }

    @Test
    fun aHistoryRowOfALeavingAccountStartsNothing() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playingWithRockBeside(manager)
        // Rock's wave takes no row, so the tap has to look for another queue: that of the row's account
        val wave = await { manager.waveQueue(rockId.value, "My Wave") }.id
        controller.switchQueue(wave)
        controller.leaveAccount(anna)
        controller.settle()

        controller.playNowKeepQueue(playlist("9").single(), anna)
        controller.settle()

        assertEquals(wave, controller.activeQueue.value!!.queue.id)
    }

    // endregion

    @Test
    fun enqueueNextPutsTheTrackRightAfterTheCurrentOne() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        resolver.urls["9"] = resolver.url("9")

        controller.enqueueNext(track("9"), anna)
        controller.settle()

        assertEquals(listOf("1", "9", "2", "3"), controller.currentPlaylist.value.ids)
        // enqueueNext changes the queue only: the engine keeps "2" standing by until the track ends
        assertEquals(emptyList<Call>(), engine.calls)
    }

    @Test
    fun anAlbumPlayedNextGoesRightAfterTheCurrentTrackInOrderAndAddedToEndGoesLast() {
        // Album / artist actions: "Play next" and "Add to end" take the whole list in one queue operation
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))

        controller.playNextTracks(listOf(track("7"), track("8")), anna)
        controller.settle()
        assertEquals(listOf("1", "7", "8", "2", "3"), controller.currentPlaylist.value.ids)

        controller.addToEnd(listOf(track("20"), track("21")), anna)
        controller.settle()
        assertEquals(listOf("1", "7", "8", "2", "3", "20", "21"), controller.currentPlaylist.value.ids)
    }

    @Test
    fun movingATrackToTheNextSlotPreparesIt() {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3", "4"))

        controller.moveInQueue("4", "2")
        controller.settle()

        assertEquals(listOf("1", "4", "2", "3"), controller.currentPlaylist.value.ids)
        assertEquals(listOf("4"), engine.prepared)

        engine.calls.clear()
        controller.moveInQueue("3", "1")
        controller.settle()
        assertEquals("the current track never moves", listOf("1", "4", "2", "3"), controller.currentPlaylist.value.ids)
        assertEquals(emptyList<Call>(), engine.calls)
    }

    @Test
    fun nextAfterADuplicateFollowsThatEntryNotTheFirstOccurrence() {
        val controller = controller()
        // "a" twice: the second one is played by its entry, as the queue sheet will
        controller.playing("b", playlist("a", "b", "a", "c"))

        controller.playEntry(controller.activeQueue.value!!.entries[2].entryId)
        controller.settle()
        assertEquals(listOf("a"), engine.played.map { it.trackId })
        assertEquals("the cursor is that entry", 2, controller.activeQueue.value?.cursorIndex)
        assertEquals("the warm-up counts from that entry", listOf("c"), resolver.preloaded.last())
        engine.calls.clear()

        controller.playNext()
        controller.settle()

        assertEquals("next after the second \"a\" is \"c\"", listOf("c"), engine.played.map { it.trackId })
    }

    /** The user's pause, play and seek are the smooth ones; a focus loss, a call and "no data" pause at once. */
    @Test
    fun theUsersPausePlayAndSeekAreSmoothAFocusLossIsNot() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        controller.settle()
        engine.smoothCalls.clear()

        controller.pause()
        controller.play()
        controller.seekTo(42_000L)
        controller.pause(reason = "audio focus lost")
        controller.settle()

        assertEquals(listOf("pause", "resume", "seek"), engine.smoothCalls.toList())
        assertEquals("the focus loss used the plain pause", 2, engine.names.count { it == "pause" })
    }

    // region A removed account starts no queue (round 3: B7, REV-1)

    private fun removedAccount() = org.tegro.yamp.domain.account.AccountId.jellyfin("srv1", "gone")

    private fun removedTrack(id: String) = Track(
        ref = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1").track(id), title = "Song $id", artists = emptyList(),
        album = null, durationMs = 180_000L, cover = null, explicit = false
    )

    /** A Yandex queue plays; then something still names an account that is no longer signed in. */
    private fun assertNothingFor(act: PlaybackController.() -> Unit) {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val queue = controller.activeQueue.value!!.queue.id
        val queues = controller.queues.value.size

        controller.act()
        controller.settle()

        assertEquals("the queue in force stays", queue, controller.activeQueue.value!!.queue.id)
        assertEquals("no queue is made for it", queues, controller.queues.value.size)
        assertEquals("nothing starts", emptyList<String>(), engine.played.drop(1).map { it.trackId })
        assertFalse("no spinner left", controller.isStarting.value)
    }

    @Test
    fun aLibraryReadThatEndsAfterItsAccountWasRemovedPlaysNothing() =
        assertNothingFor { playFromCar(removedAccount(), listOf(removedTrack("j1")), "j1", PlaylistSource.SEARCH) }

    @Test
    fun aRemovedAccountsQueueTakesNoHistoryRowWhileItIsStillActive() {
        val queues = manager()
        val controller = controller(queueManager = queues)
        val ghost = await { queues.create("Gone", account = removedAccount().value) }.id
        controller.switchQueue(ghost)
        controller.settle()
        assertEquals(ghost, controller.activeQueue.value?.queue?.id)

        controller.playNowKeepQueue(removedTrack("j9"), removedAccount())
        controller.settle()

        assertEquals("the queue takes nothing", emptyList<String>(), controller.activeQueue.value!!.tracks.map { it.ref.id })
        assertEquals("nothing starts", emptyList<String>(), engine.played.map { it.trackId })
    }

    @Test
    fun addToEndWithNoQueueForARemovedAccountAddsNothing() {
        val controller = controller()

        val added = await { controller.addToEnd(listOf(removedTrack("j1")), removedAccount()).await() }

        assertEquals(0, added)
        assertEquals(null, controller.activeQueue.value)
    }

    // endregion

    // region The start-up claim's silent clip (kb/hu-silent-resume.md)

    /** A process that survived: the track played, the user paused, the app was opened again and the claim ran. */
    private fun claimedAfterAPause(): PlaybackController {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        controller.pause()
        controller.settle()
        engine.claimResult = org.tegro.yamp.domain.repository.ClaimResult(true, 120L, "played after 120 ms")
        await { controller.claimSessionAtStart() }
        assertTrue("the claim left the engine holding the clip", engine.holdsClaimedSilence.value)
        assertEquals("…while the engine still names the old track", "1", engine.currentTrackId.value)
        engine.calls.clear()
        engine.smoothCalls.clear()
        return controller
    }

    @Test
    fun aPlayOverTheClaimedClipLoadsTheRealTrackWithTheRiseAndNeverResumesTheClip() {
        val controller = claimedAfterAPause()
        val rises = engine.riseOnNextStartCalls

        controller.play()
        controller.settle()

        assertEquals("the real stream starts", listOf("1"), engine.played.map { it.trackId })
        assertEquals(resolver.url("1"), engine.played.single().url)
        assertEquals("the restored position", 0L, engine.played.single().positionMs)
        assertEquals("with the Play rise, as a cold Play", rises + 1, engine.riseOnNextStartCalls)
        assertFalse("the clip is never resumed", "resume" in engine.smoothCalls || "resume" in engine.names)
        assertFalse("a real start clears the marker", engine.holdsClaimedSilence.value)
    }

    @Test
    fun theButtonPressedWhileTheClaimStillSoundsPlaysInsteadOfPausing() {
        // The claim's clip reports "playing" until the claim pauses it, so the screen shows Pause for that moment
        val controller = claimedAfterAPause()
        engine.isPlaying.value = true

        controller.togglePlayPause()
        controller.settle()

        assertEquals("the real stream starts", listOf("1"), engine.played.map { it.trackId })
    }

    @Test
    fun aPlayOverTheClaimedClipIsJournaled() {
        settings.diagnosticLog.value = true
        val controller = claimedAfterAPause()

        controller.play()
        controller.settle()

        val log = java.io.File(context.filesDir, "logs/yamp.log")
        val deadline = System.currentTimeMillis() + 3_000L
        while ((!log.exists() || "play over claimed silence: loading the real track at 0 s" !in log.readText()) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("CLAIM line in the log: ${if (log.exists()) log.readText() else "no file"}", log.exists() && log.readLines().any { "CLAIM" in it && "play over claimed silence: loading the real track at 0 s" in it })
    }

    @Test
    fun theMediaButtonTheToggleAndAResumptionTakeTheSamePathOverTheClaimedClip() {
        // togglePlayPause: what the app's button, the Home knob and the widget end in
        val toggled = claimedAfterAPause()
        toggled.togglePlayPause()
        toggled.settle()
        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertFalse("resume" in engine.smoothCalls)
        assertFalse(engine.holdsClaimedSilence.value)

        // prepareResumption(startPlayback): a headset, the system card, Android Auto's Play after the claim
        engine.pause()
        await { toggled.claimSessionAtStart() }
        assertTrue(engine.holdsClaimedSilence.value)
        engine.calls.clear()
        engine.smoothCalls.clear()
        await { toggled.prepareResumption(startPlayback = true) }
        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertFalse("resume" in engine.smoothCalls)
        assertFalse(engine.holdsClaimedSilence.value)
    }

    @Test
    fun aSeekOverTheClaimedClipDoesNotTouchTheClipAndThePlayThatFollowsStartsThere() {
        val controller = claimedAfterAPause()

        controller.seekTo(42_000L)

        assertTrue("the clip was not seeked", "seek" !in engine.smoothCalls && "seekTo" !in engine.names)
        assertEquals("the bar shows the new position", 42_000L, controller.progress.value)
        assertTrue("the clip still waits", engine.holdsClaimedSilence.value)

        controller.play()
        controller.settle()
        assertEquals(42_000L, engine.played.single().positionMs)
        assertFalse("resume" in engine.smoothCalls)
    }

    @Test
    fun theClaimParksTheClipAtTheRealPositionAndThePlayAfterItContinuesThere() {
        // Played to 2:00 and paused: the restored position is still the old start (0:00)
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        engine.progress.value = 120_000L
        controller.pause()
        controller.settle()
        assertEquals(120_000L, controller.progress.value)

        await { controller.claimSessionAtStart() }

        assertEquals("the clip is parked at the real position", 120_000L, engine.calls.last { it.name == "claim" }.positionMs)
        assertEquals("the bar shows it", 120_000L, controller.progress.value)
        engine.calls.clear()
        engine.smoothCalls.clear()

        controller.play()
        controller.settle()

        assertEquals(listOf("1"), engine.played.map { it.trackId })
        assertEquals("the real track continues from 2:00, not from the old restored place", 120_000L, engine.played.single().positionMs)
        assertFalse("resume" in engine.smoothCalls)
    }

    @Test
    fun theClaimInAFreshProcessStillUsesTheRestoredPosition() {
        val first = controller()
        first.playing("2", playlist("1", "2", "3"))
        engine.progress.value = 42_000L
        first.persistNow()
        first.settle()

        val freshEngine = FakePlayerRepository(context)
        val second = controller(freshEngine)
        assertEquals(42_000L, await { second.progress.first { it == 42_000L } })
        assertNull("a fresh process holds no track", freshEngine.currentTrackId.value)

        await { second.claimSessionAtStart() }

        assertEquals(42_000L, freshEngine.calls.last { it.name == "claim" }.positionMs)
        assertTrue(freshEngine.holdsClaimedSilence.value)
        second.play()
        second.settle()
        assertEquals(42_000L, freshEngine.played.single().positionMs)
    }

    @Test
    fun aSkipOverTheClaimedClipStartsTheNextTrackAndClearsTheMarker() {
        val controller = claimedAfterAPause()

        controller.playNext()
        controller.settle()

        assertEquals(listOf("2"), engine.played.map { it.trackId })
        assertFalse(engine.holdsClaimedSilence.value)
        // After a real start the Play is the ordinary one again
        engine.sounds()
        controller.pause()
        engine.smoothCalls.clear()
        controller.play()
        assertEquals(listOf("resume"), engine.smoothCalls.toList())
    }

    @Test
    fun aPlayWithNoClaimStillResumesSmoothlyAsBefore() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        controller.pause()
        controller.settle()
        engine.calls.clear()
        engine.smoothCalls.clear()
        val rises = engine.riseOnNextStartCalls

        controller.play()
        controller.settle()

        assertEquals(listOf("resume"), engine.smoothCalls.toList())
        assertTrue("nothing is loaded afresh", engine.played.isEmpty())
        assertEquals("no extra rise request", rises, engine.riseOnNextStartCalls)
        controller.seekTo(9_000L)
        assertEquals(listOf("resume", "seek"), engine.smoothCalls.toList())
    }

    @Test
    fun aSkippedClaimSetsNoMarkerAndThePlayResumesAsBefore() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        controller.pause()
        controller.settle()
        engine.claimLoadsClip = false
        engine.claimResult = org.tegro.yamp.domain.repository.ClaimResult(false, 0L, "skipped: the player is busy")
        await { controller.claimSessionAtStart() }
        engine.calls.clear()
        engine.smoothCalls.clear()

        assertFalse(engine.holdsClaimedSilence.value)
        controller.play()
        controller.settle()
        assertEquals(listOf("resume"), engine.smoothCalls.toList())
        assertTrue(engine.played.isEmpty())
    }

    // endregion

    /**
     * Canvas 5e: a converted stream before its disk copy is complete can't seek — a seek is refused with the message
     * (the copy's share), once per attempt, not a queue of them; once the copy is there it seeks again.
     */
    @Test
    fun aSeekWhileTheCopyIsNotCompleteIsRefusedWithTheShareLoaded() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        controller.settle()
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { controller.messages.collect { messages += it } }
        engine.calls.clear()

        engine.seekLock.value = 0.63f
        controller.seekTo(42_000L)
        controller.seekTo(50_000L)
        controller.settle()

        assertTrue("the position stays", engine.names.none { it == "seekTo" })
        assertEquals("one message for the burst", listOf(ApplicationProvider.getApplicationContext<Application>().getString(org.tegro.yamp.R.string.seek_locked_message, 63)), messages.toList())

        engine.seekLock.value = null
        controller.seekTo(42_000L)
        controller.settle()
        assertEquals(listOf(Call("seekTo", positionMs = 42_000L)), engine.calls.filter { it.name == "seekTo" })
        collecting.cancel()
    }

    /** Play with nothing loaded (a restored session) starts the track rising, not at full volume. */
    @Test
    fun playWithNothingLoadedAsksTheStartToRise() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        controller.settle()
        engine.currentTrackId.value = null
        engine.riseOnNextStartCalls = 0

        controller.play()
        controller.settle()

        assertEquals(1, engine.riseOnNextStartCalls)
    }

    // region The Play rise after a failed first start (kb/hu-silent-resume.md, fix 2)

    /** The user presses Play with nothing loaded (a restored session): the start asks for the rise and has not sounded yet. */
    private fun PlaybackController.firstPlayNotYetSounding(tracks: List<Track>) {
        playing("1", tracks)
        engine.currentTrackId.value = null
        engine.calls.clear()
        play()
        settle()
        assertTrue("the first start asked for the rise", engine.played.single().rise)
        engine.calls.clear()
    }

    /** The journal's "play rise again" lines. */
    private fun PlaybackJournal.riseLines() = state.value.events
        .filter { it.kind == PlaybackJournal.Kind.FADE && "play rise again" in it.detail.orEmpty() }.map { it.detail.orEmpty() }

    @Test
    fun aRetryOfAFirstStartThatNeverSoundedCarriesThePlayRise() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        controller.firstPlayNotYetSounding(playlist("1", "2", "3"))

        engine.fail("1", positionMs = 0L)
        controller.settle()

        val retry = engine.played.single()
        assertEquals("the same track again", "1", retry.trackId)
        assertTrue("with the Play rise", retry.rise)
        assertTrue("the journal says so: ${journal.riseLines()}", journal.riseLines().any { "RETRY" in it })
    }

    @Test
    fun aRetryOfAStartThatHadSoundedKeepsTheRecoveryAsItWas() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        controller.firstPlayNotYetSounding(playlist("1", "2", "3"))
        engine.sounds()
        val rises = engine.riseOnNextStartCalls

        engine.fail("1", positionMs = 30_000L)
        controller.settle()

        val retry = engine.played.single()
        assertEquals("1", retry.trackId)
        assertFalse("no rise: the music was playing", retry.rise)
        assertEquals("no rise request", rises, engine.riseOnNextStartCalls)
        assertTrue(journal.riseLines().isEmpty())
    }

    @Test
    fun aRetryOfAStartWithoutTheRiseStaysWithoutIt() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        controller.playTrack("1", playlist("1", "2", "3"), PlaylistSource.LIBRARY)
        controller.settle()
        assertFalse("a tapped start has no rise", engine.played.single().rise)
        engine.calls.clear()
        val rises = engine.riseOnNextStartCalls

        engine.fail("1", positionMs = 0L)
        controller.settle()

        assertFalse(engine.played.single().rise)
        assertEquals(rises, engine.riseOnNextStartCalls)
    }

    @Test
    fun aFirstStartThatFailedOnTheNetworkResumesFromItsCopyWithTheRise() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 128)
        controller.firstPlayNotYetSounding(playlist("1", "2"))
        // The copy arrives while the first start loads (a download finishing)
        val copy = cache.put(account, "1", "mp3-320")

        engine.fail("1", 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        val resumed = engine.played.single()
        assertEquals("from the copy", copy.key, resumed.key)
        assertTrue("with the Play rise", resumed.rise)
        assertTrue(journal.riseLines().any { "RESUME_FROM_COPY" in it })
    }

    @Test
    fun aCopyResumeAfterTheMusicSoundedHasNoRise() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        resolver.qualities["1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("mp3", 128)
        controller.firstPlayNotYetSounding(playlist("1", "2"))
        // The copy arrives while the first start loads (a download finishing)
        val copy = cache.put(account, "1", "mp3-320")
        engine.sounds()

        engine.fail("1", 42_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        val resumed = engine.played.single()
        assertEquals(copy.key, resumed.key)
        assertFalse("mid-track recovery as before", resumed.rise)
    }

    @Test
    fun aFirstStartThatFailedOnTheNetworkContinuesOnTheDeviceWithTheRise() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        resolver.urls["9"] = resolver.url("9")
        cache.put(account, "9", "mp3-192", snapshot("9"))
        controller.firstPlayNotYetSounding(playlist("1", "2"))

        engine.fail("1", 0L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        assertEquals("the device's music plays", "9", engine.played.last().trackId)
        assertTrue("with the Play rise", engine.played.last().rise)
        assertTrue(journal.riseLines().any { "CONTINUE_OFFLINE" in it })
    }

    @Test
    fun aDeviceContinuationAfterTheMusicSoundedHasNoRise() {
        val journal = PlaybackJournal(now = { 0L })
        val controller = controller(journal = journal)
        resolver.urls["9"] = resolver.url("9")
        cache.put(account, "9", "mp3-192", snapshot("9"))
        controller.firstPlayNotYetSounding(playlist("1", "2"))
        engine.sounds()

        engine.fail("1", 8_000L, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        controller.settle()

        assertEquals("9", engine.played.last().trackId)
        assertFalse("mid-track recovery as before", engine.played.last().rise)
    }

    // endregion

    /** The user's empty queue is never swapped for My Wave by a Play or Next (found on the head unit). */
    @Test
    fun playOnAnEmptyOwnQueueStaysThereInsteadOfStartingTheWave() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("1", playlist("1", "2"))
        val empty = await { manager.create("RC") }
        controller.pause()
        controller.switchQueue(empty.id)
        controller.settle()
        engine.calls.clear()

        controller.play()
        controller.playNext()
        controller.settle()

        assertEquals("nothing played", emptyList<String>(), engine.played.map { it.trackId })
        assertEquals("still the empty queue", empty.id, controller.activeQueue.value?.queue?.id)
        assertEquals(org.tegro.yamp.domain.queue.QueueKind.STATIC, controller.activeQueue.value?.queue?.kind)
    }

    @Test
    fun switchingQueuesShowsTheTargetAtItsCursorAndKeepsPlayingIfItWas() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("2", playlist("1", "2", "3"))
        val mainId = controller.activeQueue.value!!.queue.id
        engine.progress.value = 10_000
        val trip = await { manager.create("Поездка") }
        controller.addToQueue(trip.id, playlist("7", "8"), anna)
        controller.settle()

        controller.switchQueue(trip.id)
        controller.settle()

        assertEquals("playing: the target starts at once", listOf("7"), engine.played.map { it.trackId })
        assertEquals(listOf("7", "8"), controller.currentPlaylist.value.ids)
        assertEquals("the position of the queue left is saved", 10_000L, await { db.queueDao().queue(mainId)!!.positionMs })
        engine.sounds()
        controller.pause()
        controller.settle()
        engine.calls.clear()

        controller.switchQueue(mainId)
        controller.settle()

        assertEquals("2", controller.currentTrack.value?.idString)
        assertEquals(listOf("1", "2", "3"), controller.currentPlaylist.value.ids)
        assertEquals(10_000L, await { controller.progress.first { it == 10_000L } })
        assertTrue("paused: shown at the cursor, not started", engine.played.isEmpty())
        assertFalse(controller.isPlaying.value)
    }

    @Test
    fun aQueueSwitchWhileSoundingCrossfadesIntoTheTargetInsteadOfStoppingFirst() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("2", playlist("1", "2", "3"))
        val trip = await { manager.create("Поездка") }
        controller.addToQueue(trip.id, playlist("7", "8"), anna)
        controller.settle()

        controller.switchQueue(trip.id)
        controller.settle()

        assertFalse("the sounding track is not cut", "stop" in engine.names)
        assertTrue("it is handed over like a skip's", "fadeOutForSkip" in engine.names)
        assertEquals(listOf("7"), engine.played.map { it.trackId })
        assertEquals(true, engine.played.single().crossfade)
    }

    @Test
    fun aQueueSwitchWhileSoundingToAnEmptyQueueFadesOut() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("1", playlist("1", "2"))
        val empty = await { manager.create("RC") }

        controller.switchQueue(empty.id)
        controller.settle()

        assertEquals(listOf("stop"), engine.smoothCalls)
        assertTrue(engine.played.isEmpty())
    }

    @Test
    fun shuffleKeepsTheCurrentTrackAndCanBeUndone() {
        val controller = controller()
        val queue = playlist("1", "2", "3", "4", "5", "6")
        controller.playing("3", queue)

        controller.setShuffle(true)
        controller.settle()

        val shuffled = controller.activeQueue.value!!
        assertTrue(shuffled.queue.shuffle)
        assertEquals("3", controller.currentTrack.value?.idString)
        assertEquals("the current track leads the new order", 0, shuffled.cursorIndex)
        assertEquals(queue.ids.toSet(), controller.currentPlaylist.value.ids.toSet())

        controller.setShuffle(false)
        controller.settle()

        assertEquals(queue.ids, controller.currentPlaylist.value.ids)
        assertEquals("3", controller.currentTrack.value?.idString)
        assertEquals(2, controller.activeQueue.value?.cursorIndex)
    }

    // ---- radios (docs/phase-2-radio.md §4)

    private fun radioSeed(id: String) = RadioSeed(MediaRef(MediaRef.PROVIDER_YANDEX, MediaRef.KIND_TRACK, id), "Track $id")

    private fun PlaybackController.awaitPlaylist(size: Int) =
        await { currentPlaylist.first { it.size >= size } }.also { settle() }

    private val rotorRequests get() = requests.filter { it.contains("rotor/station/track:") }

    /** A radio by the playing track: it plays on, and the station's tracks follow it in a new RADIO queue. */
    @Test
    fun aRadioByThePlayingTrackPlaysItOnAndTheStationFillsTheQueue() {
        val controller = controller()
        val library = playlist("1", "2", "3")
        controller.playing("1", library)
        stations["track:1"] = ArrayDeque(listOf(listOf("r1", "r2", "r3"), listOf("r4", "r5")))

        controller.startNewRadio(radioSeed("1"), anna, keepHistory = false, track = library[0])
        controller.awaitPlaylist(4)

        val radio = controller.queues.value.single { it.queue.kind == QueueKind.RADIO }
        assertTrue(radio.isActive)
        assertEquals("Radio: Track 1", radio.queue.name)
        assertEquals("yandex:track:1", radio.queue.seed)
        assertEquals("1", controller.currentPlaylist.value.first().idString)
        assertEquals("the seed track plays on, nothing restarts", emptyList<String>(), engine.played.map { it.trackId })
        assertTrue(controller.currentPlaylist.value.ids.containsAll(listOf("r1", "r2", "r3")))
    }

    /** Skipping in a radio tells its own station; an inactive radio is never asked for anything. */
    @Test
    fun aRadioSendsFeedbackToItsStationAndAnInactiveOneMakesNoRequests() {
        val controller = controller()
        val library = playlist("1", "2", "3")
        controller.playing("1", library)
        val libraryQueue = controller.queues.value.single { it.queue.kind == QueueKind.STATIC }.queue.id
        stations["track:1"] = ArrayDeque(List(5) { n -> List(5) { "r$n$it" } })
        controller.startNewRadio(radioSeed("1"), anna, keepHistory = false, track = library[0])
        controller.awaitPlaylist(4)

        controller.playNext()
        controller.settle()
        await { while (rotorRequests.none { it == "POST rotor/station/track:1/feedback" }) kotlinx.coroutines.delay(10) }

        controller.switchQueue(libraryQueue)
        controller.settle()
        requests.clear()
        controller.playNext()
        controller.settle()
        controller.playNext()
        controller.settle()
        await { kotlinx.coroutines.delay(200) }
        assertEquals("an inactive radio does nothing", emptyList<String>(), rotorRequests)
    }

    /** Re-seeding a radio keeps the queue and drops its tracks; the name follows the new seed (D51). */
    @Test
    fun reSeedingARadioReplacesItsTracksInTheSameQueue() {
        val controller = controller()
        val library = playlist("1", "2", "3")
        controller.playing("1", library)
        stations["track:1"] = ArrayDeque(listOf(listOf("r1", "r2", "r3")))
        controller.startNewRadio(radioSeed("1"), anna, keepHistory = false, track = library[0])
        controller.awaitPlaylist(4)
        val radioId = controller.queues.value.single { it.queue.kind == QueueKind.RADIO }.queue.id
        stations["track:2"] = ArrayDeque(listOf(listOf("s1", "s2", "s3")))

        controller.reseedRadio(radioId, radioSeed("2"), keepHistory = true, track = library[1])
        controller.settle()
        await { controller.currentPlaylist.first { "s1" in it.ids } }
        controller.settle()

        val radios = controller.queues.value.filter { it.queue.kind == QueueKind.RADIO }
        assertEquals(1, radios.size)
        assertEquals(radioId, radios.single().queue.id)
        assertEquals("Radio: Track 2", radios.single().queue.name)
        assertTrue(radios.single().queue.keepHistory)
        assertEquals("2", controller.currentPlaylist.value.first().idString)
        assertFalse("the old radio's tracks are gone", controller.currentPlaylist.value.ids.any { it.startsWith("r") })
    }

    // region Phase 2a: queues bound to accounts (D56, D57, D61, D63)

    private val second = org.tegro.yamp.domain.model.UserAccount(uid = "2002", login = "rock", token = "token2")

    /** Every account's calls reach the test server; which account asked is written down. */
    private inner class RecordingClients : org.tegro.yamp.data.network.YandexClients {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String?>()
        override fun api(account: org.tegro.yamp.domain.account.AccountId?): YandexMusicApi = api.also { asked += account?.value }
        override fun http(account: org.tegro.yamp.domain.account.AccountId?): okhttp3.OkHttpClient = client
        override fun evictCaches() = Unit
    }

    /** A queue made with no account given belongs to the account the user is in. */
    @Test
    fun aNewQueueIsBoundToTheAccountTheUserIsIn() {
        val controller = controller()
        controller.createQueue("Road")
        controller.settle()

        assertEquals("yandex:1001", controller.queues.value.single { it.queue.name == "Road" }.queue.account)
    }

    /** "New queue" with an account chosen in its selector binds the queue to that account (D57). */
    @Test
    fun aNewQueueTakesTheAccountChosenForIt() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val controller = controller()
        controller.createQueue("Rock", account = "yandex:2002")
        controller.createQueueWith("Rock 2", playlist("1"), anna, account = "yandex:2002")
        controller.settle()

        assertEquals("yandex:2002", controller.queues.value.single { it.queue.name == "Rock" }.queue.account)
        assertEquals("yandex:2002", controller.queues.value.single { it.queue.name == "Rock 2" }.queue.account)
    }

    /** "New radio" on the account chosen in the picker: the radio belongs to it, whatever plays now (D57). */
    @Test
    fun aNewRadioTakesTheAccountChosenForIt() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val controller = controller()
        val library = playlist("1", "2", "3")
        controller.playing("1", library)
        stations["track:1"] = ArrayDeque(listOf(listOf("r1", "r2", "r3")))

        controller.startNewRadio(radioSeed("1"), org.tegro.yamp.domain.account.AccountId.yandex("2002"), keepHistory = false, track = library[0])
        controller.settle()

        assertEquals("yandex:2002", controller.queues.value.single { it.queue.kind == QueueKind.RADIO }.queue.account)
    }

    /** The wave previews of both accounts, saved as a past run left them: "a1" for Anna, "r1" for Rock. */
    private fun savedWaves() = await {
        // The cache database outlives a test: what an earlier one saved for the two accounts is not this test's
        cacheManager.clearUserCache(anna.value)
        cacheManager.clearUserCache(rockId.value)
        cacheManager.saveWaveQueue(anna.value, listOf(dto("a1")))
        cacheManager.saveWaveQueue(rockId.value, listOf(dto("r1")))
    }

    /** Nothing saved for the two accounts: no wave, nothing heard. */
    private fun forgetSavedLists() = await {
        cacheManager.clearUserCache(anna.value)
        cacheManager.clearUserCache(rockId.value)
    }

    private fun PlaybackController.accountsEntered(): MutableList<org.tegro.yamp.domain.account.AccountId> {
        val entered = mutableListOf<org.tegro.yamp.domain.account.AccountId>()
        CoroutineScope(SupervisorJob() + dispatcher).also { managerScopes += it }.launch { accountEntered.collect { entered += it } }
        return entered
    }

    /**
     * Making a queue of another Yandex account active moves the wave state (the wave, what was heard, the tuning) to that
     * account by id, and tells the screens; no stored account is switched. Playback is not reset.
     */
    @Test
    fun switchingToAQueueOfAnotherAccountMovesTheWaveStateAndSwitchesNoStoredAccount() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        val manager = manager()
        val controller = controller(queueManager = manager)
        val entered = controller.accountsEntered()
        controller.playing("1", playlist("1", "2"))
        assertEquals("cold start with no queue: the first account in order owns the wave", listOf("a1"), controller.wavePreview.value.ids)
        val rock = await { manager.create("Rock", account = "yandex:2002") }

        controller.switchQueue(rock.id)
        controller.settle()

        assertEquals("the wave is Rock's now", listOf("r1"), controller.wavePreview.value.ids)
        assertEquals(listOf(rockId), entered)
        controller.switchQueue(controller.queues.value.single { it.queue.account == anna.value && it.queue.name != "Rock" }.queue.id)
        controller.settle()
        assertEquals("and Anna's again", listOf("a1"), controller.wavePreview.value.ids)
        assertEquals(listOf(rockId, anna), entered)
    }

    /** A Jellyfin queue changes nothing of the wave: it stays its last Yandex owner's. */
    @Test
    fun aJellyfinQueueLeavesTheWaveWithItsOwner() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        val (home, store) = jellyfinStore("wave_owner_jellyfin")
        val manager = manager()
        val controller = controller(queueManager = manager, jellyfin = store)
        val entered = controller.accountsEntered()
        val rock = await { manager.create("Rock", account = rockId.value) }
        controller.switchQueue(rock.id)
        controller.settle()
        val jellyfinQueue = await { manager.create("Home", account = home.id.value) }

        controller.switchQueue(jellyfinQueue.id)
        controller.settle()

        assertEquals(listOf("r1"), controller.wavePreview.value.ids)
        assertEquals("nothing entered by a Jellyfin queue", listOf(rockId), entered)
    }

    /** A radio refills under its own account, even when another account's queue was active before it. */
    @Test
    fun aRadioRefillsUnderItsOwnAccount() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val clients = RecordingClients()
        val manager = manager()
        val controller = controller(queueManager = manager, clients = clients)
        val library = playlist("1", "2", "3")
        controller.playing("1", library)
        stations["track:9"] = ArrayDeque(listOf(listOf("r1", "r2", "r3"), listOf("r4", "r5")))
        val radio = await { manager.startRadio(RadioTarget.New, "yandex:track:9", "Radio: Track 9", false, playlist("9"), account = "yandex:2002") }
        clients.asked.clear()

        controller.switchQueue(radio.id, play = true)
        controller.awaitPlaylist(4)

        assertTrue(rotorRequests.any { it.contains("rotor/station/track:9/tracks") })
        assertTrue("the radio asks as its account", clients.asked.contains("yandex:2002"))
        assertFalse("never as the account in force before it", clients.asked.contains("yandex:1001"))
    }

    /** Re-seeding a radio keeps its account (D61). */
    @Test
    fun reSeedingARadioKeepsItsAccount() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val manager = manager()
        controller(queueManager = manager)
        val radio = await { manager.startRadio(RadioTarget.New, "yandex:track:1", "Radio: Track 1", false, emptyList(), account = "yandex:2002") }

        val reSeeded = await { manager.startRadio(RadioTarget.Replace(radio.id), "yandex:track:2", "Radio: Track 2", false, emptyList(), account = "yandex:1001") }

        assertEquals("yandex:2002", reSeeded.account)
    }

    /** Signing in gives the account its My Wave queue and takes the user there; signing in again reuses it. */
    @Test
    fun enteringAnAccountMakesItsMyWaveQueueOnceAndActivatesIt() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val account = org.tegro.yamp.domain.account.AccountId.yandex("2002")

        controller.ensureWaveQueue(account)
        controller.enterAccount(account)
        controller.settle()
        controller.enterAccount(account)
        controller.settle()

        val waves = controller.queues.value.filter { it.queue.kind == QueueKind.WAVE && it.queue.account == "yandex:2002" }
        assertEquals(1, waves.size)
        assertTrue(waves.single().isActive)
    }

    /** A sign-in while another queue plays: the new account gets its My Wave queue, and what is active and playing stays (Phase 11 step 4). */
    @Test
    fun signingInASecondAccountWhileAQueuePlaysChangesNothingAboutTheActiveQueue() {
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val activeBefore = controller.activeQueue.value!!.queue.id
        val playingBefore = controller.isPlaying.value
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val account = org.tegro.yamp.domain.account.AccountId.yandex("2002")

        controller.accountSignedIn(account)
        controller.settle()

        assertEquals("the same queue stays active", activeBefore, controller.activeQueue.value!!.queue.id)
        assertEquals(playingBefore, controller.isPlaying.value)
        val waves = controller.queues.value.filter { it.queue.kind == QueueKind.WAVE && it.queue.account == "yandex:2002" }
        assertEquals("the new account has its My Wave queue", 1, waves.size)
        assertFalse("and it is not the active one", waves.single().isActive)
    }

    /** The first sign-in (or a start with no queue): the account's My Wave queue is entered, exactly as before. */
    @Test
    fun signingInWithNoQueueActiveEntersTheAccountsMyWave() {
        val controller = controller()
        val account = anna

        controller.accountSignedIn(account)
        controller.settle()

        val active = controller.activeQueue.value!!.queue
        assertEquals(QueueKind.WAVE, active.kind)
        assertEquals(account.value, active.account)
    }

    // endregion

    // region One page per section, step 4: the car's My Wave and the wave's feedback by account (5a-5)

    /** The test server behind one API per account: what feedback was sent as whom; sends wait while [gate] is closed. */
    private inner class PerAccountClients : org.tegro.yamp.data.network.YandexClients {
        /** "account type" per feedback request, in the order sent. */
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var gate = java.util.concurrent.CountDownLatch(0)
        @Volatile var failNext = false
        private val apis = java.util.concurrent.ConcurrentHashMap<String, YandexMusicApi>()

        override fun api(account: org.tegro.yamp.domain.account.AccountId?): YandexMusicApi = apis.computeIfAbsent(account?.value ?: "none") { key ->
            val http = client.newBuilder().apply {
                interceptors().add(0, Interceptor { chain ->
                    val request = chain.request()
                    if (!request.url.encodedPath.endsWith("/feedback")) return@Interceptor chain.proceed(request)
                    val body = okio.Buffer().also { request.body?.writeTo(it) }.readUtf8()
                    sent += "$key " + Regex(""""type":"(\w+)"""").find(body)?.groupValues?.get(1)
                    gate.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    if (failNext) {
                        failNext = false
                        throw java.io.IOException("no link")
                    }
                    chain.proceed(request)
                })
            }.build()
            Retrofit.Builder().baseUrl("https://api.music.yandex.net/").client(http)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build().create(YandexMusicApi::class.java)
        }

        override fun http(account: org.tegro.yamp.domain.account.AccountId?): OkHttpClient = client
        override fun evictCaches() = Unit

        fun awaitSent(count: Int) = await { while (sent.size < count) kotlinx.coroutines.delay(10) }
    }

    /**
     * Feedback still waiting to be sent when the user moves into another account goes out as the account it was heard
     * under; a failed send before it changes nothing. The other account's wave then reports as itself.
     */
    @Test
    fun waveFeedbackGoesWithTheAccountItWasHeardUnder() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val clients = PerAccountClients()
        val manager = manager()
        val controller = controller(queueManager = manager, clients = clients)
        stations["user:onyourwave"] = ArrayDeque(listOf(listOf("fa1", "fa2", "fa3")))
        clients.gate = java.util.concurrent.CountDownLatch(1)
        clients.failNext = true

        controller.playMyVibe()
        await { controller.currentTrack.first { it?.idString == "fa1" } }
        controller.settle()
        clients.awaitSent(1) // the first send hangs: the rest waits behind it
        controller.playNext()
        controller.settle()
        val rock = await { manager.create("Rock", account = "yandex:2002") }
        controller.switchQueue(rock.id)
        controller.settle()
        assertEquals(1, clients.sent.size)
        clients.gate.countDown()
        clients.awaitSent(4)

        assertEquals(
            listOf("radioStarted", "trackStarted", "skip", "trackStarted").map { "yandex:1001 $it" },
            clients.sent.toList()
        )

        clients.sent.clear()
        stations["user:onyourwave"] = ArrayDeque(listOf(listOf("fb1", "fb2", "fb3")))
        controller.playMyVibeOf(org.tegro.yamp.domain.account.AccountId.yandex("2002"))
        await { controller.currentTrack.first { it?.idString == "fb1" } }
        controller.settle()
        clients.awaitSent(2)
        assertEquals(listOf("yandex:2002 radioStarted", "yandex:2002 trackStarted"), clients.sent.toList())
    }

    /**
     * The wave's feedback goes as the account of the wave queue it was heard in (D57), whichever account the context rule
     * would name: Anna is first in the order and holds the newest queue, Rock's wave plays.
     */
    @Test
    fun waveFeedbackCarriesTheQueuesAccountNotTheContexts() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        forgetSavedLists()
        val clients = PerAccountClients()
        val manager = manager()
        val controller = controller(queueManager = manager, clients = clients)
        stations["user:onyourwave"] = ArrayDeque(listOf(listOf("fc1", "fc2", "fc3")))
        val annasQueue = await { manager.create("Main", account = anna.value) }
        touched(annasQueue.id, 3_000_000_000_000)

        controller.playMyVibeOf(rockId)
        controller.settle()
        await { controller.currentTrack.first { it?.idString == "fc1" } }
        clients.awaitSent(2)
        controller.playNext()
        controller.settle()
        clients.awaitSent(4)

        assertEquals(
            listOf("radioStarted", "trackStarted", "skip", "trackStarted").map { "yandex:2002 $it" },
            clients.sent.toList()
        )
    }

    /** A Jellyfin queue is active; My Wave (Home, the widget) starts the wave of the most recently updated Yandex queue's account. */
    @Test
    fun withAJellyfinQueueActiveMyWaveIsTheMostRecentYandexAccountsWave() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        playlist("r1", "a1")
        val (home, store) = jellyfinStore("my_wave_after_jellyfin")
        val manager = manager()
        val controller = controller(queueManager = manager, jellyfin = store)
        val annasQueue = await { manager.create("Main", account = anna.value) }
        val rocksQueue = await { manager.create("Rock", account = rockId.value) }
        val jellyfinQueue = await { manager.create("Home", account = home.id.value) }
        touched(annasQueue.id, 1_000_000_000_000)
        touched(rocksQueue.id, 2_000_000_000_000)
        controller.switchQueue(jellyfinQueue.id)
        controller.settle()
        assertEquals("Anna's wave, the first in order, until a Yandex queue says otherwise", listOf("a1"), controller.wavePreview.value.ids)

        controller.playMyVibe()
        controller.settle()

        val now = controller.activeQueue.value!!.queue
        assertEquals(QueueKind.WAVE, now.kind)
        assertEquals("the most recently updated Yandex queue's account", rockId.value, now.account)
        assertEquals("r1", engine.played.last().trackId)
    }

    /** The saved session is read first; the wave state is then the active queue's account's (a Yandex one's), silently. */
    @Test
    fun coldStartWithTwoYandexAccountsLoadsTheActiveQueuesAccountsWaveState() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        await {
            cacheManager.saveWaveQueue(rockId.value, listOf(dto("r1"), dto("r2")))
            cacheManager.saveRecentTrackIds(rockId.value, listOf("r1"))
        }
        val manager = manager()
        controller(queueManager = manager)
        val rocksQueue = await { manager.create("Rock", account = rockId.value) }
        await { manager.switchTo(rocksQueue.id, null) }

        val restarted = controller(FakePlayerRepository(context))

        assertEquals(rocksQueue.id, restarted.activeQueue.value?.queue?.id)
        // Rock's wave without what Rock heard lately; nothing of Anna's
        assertEquals(listOf("r2"), restarted.wavePreview.value.ids)
    }

    /** A Jellyfin queue is the saved one: the wave state still belongs to a Yandex account, the most recent one's, by rule. */
    @Test
    fun coldStartWithAJellyfinQueueLoadsTheMostRecentYandexQueuesAccountsWaveState() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        val (home, store) = jellyfinStore("cold_start_jellyfin")
        val manager = manager()
        controller(queueManager = manager, jellyfin = store)
        val annasQueue = await { manager.create("Main", account = anna.value) }
        val rocksQueue = await { manager.create("Rock", account = rockId.value) }
        val jellyfinQueue = await { manager.create("Home", account = home.id.value) }
        touched(annasQueue.id, 1_000_000_000_000)
        touched(rocksQueue.id, 2_000_000_000_000)
        await { manager.switchTo(jellyfinQueue.id, null) }

        val restarted = controller(FakePlayerRepository(context), jellyfin = store)

        assertEquals(jellyfinQueue.id, restarted.activeQueue.value?.queue?.id)
        assertEquals("Rock's: its queue was updated last", listOf("r1"), restarted.wavePreview.value.ids)
    }

    /** The wave's owner signs out while a Jellyfin queue plays (no queue of its own to fall back from): the wave moves on. */
    @Test
    fun theWaveMovesToAStayingAccountWhenItsOwnerSignsOutDuringAJellyfinQueue() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        val (home, store) = jellyfinStore("owner_signs_out")
        val manager = manager()
        val controller = controller(queueManager = manager, jellyfin = store)
        val jellyfinQueue = await { manager.create("Home", account = home.id.value) }
        controller.switchQueue(jellyfinQueue.id)
        controller.settle()
        assertEquals("Anna, the first in order, owns the wave", listOf("a1"), controller.wavePreview.value.ids)

        auth.allAccounts.value = listOf(second)
        controller.settle()

        assertEquals("Rock's wave now", listOf("r1"), controller.wavePreview.value.ids)
    }

    /** Nothing is read for an account that is not there: with Jellyfin only the wave has no owner and nothing is made for "default". */
    @Test
    fun coldStartWithJellyfinOnlyMakesNoQueueForAnyYandexOwner() {
        auth.allAccounts.value = emptyList()
        val (home, store) = jellyfinStore("cold_start_jellyfin_only")

        val controller = controller(jellyfin = store)
        controller.primeWave()
        controller.settle()

        assertTrue("only Jellyfin's queue", controller.queues.value.all { it.queue.account == home.id.value })
        assertTrue(controller.queues.value.none { it.queue.kind == QueueKind.WAVE })
    }

    /**
     * What was heard lately is a Yandex account's: recorded under the queue's account, a Yandex track only. A Jellyfin track
     * never lands in the Yandex account's list.
     */
    @Test
    fun recentlyPlayedIsRecordedUnderTheQueuesAccountAndOnlyForYandexTracks() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        forgetSavedLists()
        val (controller, home, jellyfinTracks) = jellyfinSetup("recent_by_account")

        controller.playFromCar(anna, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.settle()
        eventuallyAsync("Anna's list holds the track") { cacheManager.loadRecentTrackIds(anna.value) == listOf("1") }

        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        controller.playNext()
        controller.settle()
        assertEquals("a Jellyfin queue is playing", "j2", controller.currentTrack.value?.idString)
        assertEquals("no Jellyfin track in the Yandex list", listOf("1"), await { cacheManager.loadRecentTrackIds(anna.value) })
        assertEquals(emptyList<String>(), await { cacheManager.loadRecentTrackIds(rockId.value) })

        controller.playFromCar(rockId, playlist("7", "8"), "7", PlaylistSource.SEARCH)
        controller.settle()
        eventuallyAsync("Rock's list holds its track") { cacheManager.loadRecentTrackIds(rockId.value) == listOf("7") }
        assertEquals("Anna's list is left as it was", listOf("1"), await { cacheManager.loadRecentTrackIds(anna.value) })
    }

    /** [account]'s wave queue holding [ids], its cursor on the first at 12 s, while another queue plays. */
    private fun PlaybackController.waveWaiting(manager: QueueManager, account: org.tegro.yamp.domain.account.AccountId, vararg ids: String): Long {
        val tracks = playlist(*ids)
        playing("1", playlist("1", "2"))
        val mine = activeQueue.value!!.queue.id
        val wave = await { manager.waveQueue(account.value, "My Wave") }
        await { manager.appendFetched(wave.id, tracks) }
        await { manager.switchTo(wave.id, null) }
        await { manager.moveCursor(manager.active.value!!.entries.first().entryId, 12_000L) }
        await { manager.switchTo(mine, null) }
        settle()
        engine.sounds()
        engine.calls.clear()
        return wave.id
    }

    /** The car's "My Wave" starts the same way for every account: not a resume. */
    private fun carWaveStarts(uid: String) {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val manager = manager()
        val controller = controller(queueManager = manager)
        val account = org.tegro.yamp.domain.account.AccountId.yandex(uid)
        val wave = controller.waveWaiting(manager, account, "c$uid-1", "c$uid-2", "c$uid-3")

        // The car's tree starts every account's wave the same way, whichever account the app was last in
        controller.playMyVibeOf(account)
        controller.settle()

        assertEquals(wave, controller.activeQueue.value?.queue?.id)
        assertEquals("yandex:$uid", controller.activeQueue.value?.queue?.account)
        val started = engine.played.single()
        assertEquals("the next one, not the saved one", "c$uid-2", started.trackId)
        assertEquals(0L, started.positionMs)
        assertTrue("a pick over what plays", started.pick)
        assertFalse("what played goes on until the wave is ready", "stop" in engine.names)
    }

    @Test
    fun theCarsMyWaveStartsForTheFirstAccount() = carWaveStarts("1001")

    @Test
    fun theCarsMyWaveStartsTheSameWayForAnotherAccount() = carWaveStarts("2002")

    /** What the other account heard lately is not what its wave starts with, as for the account in context. */
    @Test
    fun theCarsMyWaveOfAnotherAccountSkipsWhatItHeard() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val manager = manager()
        val controller = controller(queueManager = manager)
        val account = org.tegro.yamp.domain.account.AccountId.yandex("2002")
        controller.waveWaiting(manager, account, "h1", "h2", "h3")
        await { cacheManager.saveRecentTrackIds(account.value, listOf("h2")) }

        controller.playMyVibeOf(account)
        controller.settle()

        assertEquals("h3", engine.played.single().trackId)
    }

    /** No Plus: the other account's wave is refused with nothing switched (D101). */
    @Test
    fun theCarsMyWaveOfAnotherAccountWithoutPlusChangesNothing() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second.copy(hasPlus = false, plusCheckedAt = 5_000L))
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val mine = controller.activeQueue.value!!.queue.id

        controller.playMyVibeOf(org.tegro.yamp.domain.account.AccountId.yandex("2002"))
        controller.settle()

        assertEquals(mine, controller.activeQueue.value?.queue?.id)
    }

    // endregion

    // region Sign-out (Phase 2a step 7, D62)

    private val anna = org.tegro.yamp.domain.account.AccountId.yandex("1001")
    private val rockId = org.tegro.yamp.domain.account.AccountId.yandex("2002")

    /** Playing a queue of the second account at 12 s, with both accounts' My Wave queues made. */
    private fun PlaybackController.playingRock(manager: QueueManager): Long {
        playing("1", playlist("1", "2"))
        ensureWaveQueue(anna)
        ensureWaveQueue(rockId)
        settle()
        val rock = await { manager.create("Rock", account = rockId.value) }
        addToQueue(rock.id, playlist("7", "8"), rockId)
        settle()
        switchQueue(rock.id, play = true)
        settle()
        engine.sounds()
        engine.progress.value = 12_000
        engine.calls.clear()
        return rock.id
    }

    /** Gives a stored queue its `updatedAt`: queues made within one millisecond of each other would tie. */
    private fun touched(queueId: Long, at: Long) = await {
        val queue = db.queueDao().queue(queueId)!!
        db.queueDao().saveCursor(queue.id, queue.cursorEntryId, queue.positionMs, at)
    }

    private fun jellyfinStore(prefs: String): Pair<org.tegro.yamp.data.provider.jellyfin.JellyfinAccount, org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore> {
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences(prefs, android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        return home to store
    }

    @Test
    fun signingOutStopsTheAccountsQueueKeepsItAndMovesToTheStayingAccountsLatestQueue() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val manager = manager()
        val controller = controller(queueManager = manager)
        val rock = controller.playingRock(manager)
        // Anna's plain queue was used after her My Wave; the leaving account's queue is newer than both
        val mainQueue = controller.queues.value.single { it.queue.account == anna.value && it.queue.kind == QueueKind.STATIC }.queue.id
        touched(mainQueue, 2_000_000_000_000)
        touched(rock, 3_000_000_000_000)

        controller.leaveAccount(rockId)
        controller.settle()

        assertTrue("the engine stops", engine.calls.contains(Call("stop")))
        assertFalse(controller.isPlaying.value)
        val now = controller.activeQueue.value!!.queue
        assertEquals("the latest queue among the staying accounts, not a My Wave by rule (D116)", mainQueue, now.id)
        val kept = await { db.queueDao().queue(rock) }!!
        assertEquals("the queue is kept with its position", 12_000L, kept.positionMs)
        assertEquals(rockId.value, kept.account)
        assertEquals(2, controller.queues.value.single { it.queue.id == rock }.size)
        assertEquals("its My Wave is kept too", 1, controller.queues.value.count { it.queue.kind == QueueKind.WAVE && it.queue.account == rockId.value })
    }

    @Test
    fun aRemovedAccountsQueueSavedAsActiveGivesWayOnTheNextStart() {
        val annaAccount = auth.allAccounts.value.first()
        auth.allAccounts.value = listOf(annaAccount, second)
        val first = controller(queueManager = manager())
        val rock = first.playingRock(manager())
        first.persistNow()
        first.settle()
        val mainQueue = first.queues.value.single { it.queue.account == anna.value && it.queue.kind == QueueKind.STATIC }.queue.id
        touched(mainQueue, 2_000_000_000_000)
        touched(rock, 3_000_000_000_000)
        // The second account is gone by the next start (signed out elsewhere, or its sign-out was cut short)
        auth.allAccounts.value = listOf(annaAccount)

        val restarted = controller(FakePlayerRepository(context))

        val now = await { restarted.activeQueue.first { it?.queue?.account == anna.value } }!!.queue
        assertEquals("the latest queue among the signed-in accounts, as on a sign-out", mainQueue, now.id)
        assertFalse(restarted.isPlaying.value)
        val kept = await { db.queueDao().queue(rock) }!!
        assertEquals("the removed account's queue is kept for its re-sign-in", rockId.value, kept.account)
    }

    @Test
    fun theLatestQueueOfAnyProviderTakesOver() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val (home, store) = jellyfinStore("fallback_latest_jellyfin")
        val manager = manager()
        val controller = controller(queueManager = manager, jellyfin = store)
        val rock = controller.playingRock(manager)
        val jellyfinQueue = await { manager.create("Home", account = home.id.value) }.id
        controller.settle()
        controller.queues.value.filter { it.queue.account == anna.value }.forEach { touched(it.queue.id, 1_000_000_000_000) }
        touched(jellyfinQueue, 2_000_000_000_000)

        controller.leaveAccount(rockId)
        controller.settle()

        assertEquals(jellyfinQueue, controller.activeQueue.value?.queue?.id)
        assertEquals(rock, controller.queues.value.single { it.queue.account == rockId.value && it.queue.kind == QueueKind.STATIC }.queue.id)
    }

    /** No staying account has a queue: the first one in the user's order (D90), with its default queue. */
    private fun signOutWithNoStayingQueue(first: org.tegro.yamp.domain.account.AccountId, prefs: String): org.tegro.yamp.domain.queue.PlayQueue {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val (home, store) = jellyfinStore(prefs)
        accountOrder.set(listOf(first.value) + listOf(anna.value, home.id.value, rockId.value).filter { it != first.value })
        val controller = controller(jellyfin = store)
        // Anna's own queue: with none active, a start goes to the first account in the user's order, not to a stored "active" one
        controller.playFromCar(anna, playlist("1", "2"), "1", PlaylistSource.SEARCH)
        controller.settle()

        controller.leaveAccount(anna)
        controller.settle()

        return controller.activeQueue.value!!.queue
    }

    @Test
    fun withNoStayingQueueAFirstJellyfinAccountGetsItsDefaultQueue() {
        val home = org.tegro.yamp.domain.account.AccountId.jellyfin("srv1", "u1")

        val now = signOutWithNoStayingQueue(home, "fallback_first_jellyfin")

        assertEquals(home.value, now.account)
        assertEquals(QueueKind.STATIC, now.kind)
        assertEquals("Home Media", now.name)
    }

    @Test
    fun withNoStayingQueueAFirstYandexAccountGetsItsMyWave() {
        val now = signOutWithNoStayingQueue(rockId, "fallback_first_yandex")

        assertEquals(rockId.value, now.account)
        assertEquals(QueueKind.WAVE, now.kind)
    }

    @Test
    fun theLastAccountSigningOutLeavesNoQueueActiveAndDeletesNone() {
        val manager = manager()
        val controller = controller(queueManager = manager)
        controller.playing("1", playlist("1", "2"))
        val main = controller.activeQueue.value!!.queue.id

        controller.leaveAccount(anna)
        controller.settle()

        assertNull(controller.activeQueue.value)
        assertEquals(2, controller.queues.value.single { it.queue.id == main }.size)
    }

    @Test
    fun anotherAccountsQueuePlaysOnWhenAnAccountSignsOut() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val controller = controller()
        controller.playing("1", playlist("1", "2"))
        val main = controller.activeQueue.value!!.queue.id

        controller.leaveAccount(rockId)
        controller.settle()

        assertEquals(main, controller.activeQueue.value?.queue?.id)
        assertFalse(engine.calls.contains(Call("stop")))
        assertTrue(controller.isPlaying.value)
    }

    @Test
    fun signingBackInBringsTheQueuesBackAtTheirPositionsWithoutANewMyWave() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        val manager = manager()
        val controller = controller(queueManager = manager)
        val rock = controller.playingRock(manager)
        controller.leaveAccount(rockId)
        controller.accountLeft(rockId)
        controller.settle()

        controller.ensureWaveQueue(rockId)
        controller.switchQueue(rock)
        controller.settle()

        assertEquals(1, controller.queues.value.count { it.queue.kind == QueueKind.WAVE && it.queue.account == rockId.value })
        assertEquals("7", controller.currentTrack.value?.idString)
        assertEquals(12_000L, await { controller.progress.first { it == 12_000L } })
    }

    // endregion

    @Test
    fun whileTheAudioRouterRoutesTransitionsAreHardCuts() {
        val routed = kotlinx.coroutines.flow.MutableStateFlow(false)
        val router = object : AudioRouterWatch {
            override val installed = true
            override val active = routed
        }
        val journal = PlaybackJournal(now = { 0L })
        controller(journal = journal, audioRouter = router)
        await { }
        assertEquals("the user's crossfade applies", 3_000L, engine.crossfadeMs)
        routed.value = true
        await { }
        assertEquals("hard cuts while routed", 0L, engine.crossfadeMs)
        assertTrue(journal.state.value.events.any { it.kind == PlaybackJournal.Kind.ROUTER && it.detail == "active → hard cuts" })
        routed.value = false
        await { }
        assertEquals("back to the user's crossfade", 3_000L, engine.crossfadeMs)
    }

    // region The cache keeper (5a-1, step 4)

    /** Waits on the test thread, in real time, until [condition] holds: the keeper's cache calls hop to IO and back. */
    private fun until(what: String, condition: () -> Boolean) {
        dispatcher.await(timeoutMs = 30_000) {
            val deadline = System.currentTimeMillis() + 25_000
            while (!condition()) {
                check(System.currentTimeMillis() < deadline) { "never: $what" }
                kotlinx.coroutines.delay(10)
            }
        }
    }

    /**
     * [until] for what also waits on virtual time: the clock goes on while the test waits. The keeper starts its pause between
     * two tracks only after the save is reported, so one advance made too early would leave that pause running for good.
     */
    private fun passingUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 25_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "never: $what" }
            passes(100)
            await { kotlinx.coroutines.delay(10) }
        }
    }

    private fun jellyfinQueue(): Triple<PlaybackController, org.tegro.yamp.data.provider.jellyfin.JellyfinAccount, List<Track>> = run {
        val ahead = keeperCache
        val home = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
            userId = "u1", userName = "alex", token = "t0k"
        )
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences("controller_jellyfin_keeper", android.content.Context.MODE_PRIVATE)
        }.apply { add(home) }
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ) = org.tegro.yamp.domain.provider.Outcome.Ok(
                org.tegro.yamp.domain.provider.ResolvedStream(
                    "http://10.0.2.2:8096/Audio/${track.id}/universal",
                    headers = mapOf("Authorization" to "MediaBrowser Token=\"t0k\""),
                    cacheKey = "${home.id.value}|${track.id}|direct"
                )
            )
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
        }
        val controller = controller(jellyfin = store, otherStreams = { account -> streams.takeIf { account == home.id } }, ahead = ahead)
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        val tracks = (1..5).map { n ->
            Track(ref = refs.track("j$n"), title = "Song j$n", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        }
        Triple(controller, home, tracks)
    }

    /** A saved key is complete in the index at once, as the real cache's is once its last byte is in. */
    private val keeperCache = org.tegro.yamp.data.player.fakes.FakeAheadCache().also { saving ->
        saving.onSaved = { key ->
            val (account, track, quality) = key.split('|')
            cache.put(account, track, quality)
        }
    }

    @Test
    fun theKeeperSavesAJellyfinQueueAheadButNotThePlayingOrTheNextTrack() {
        val (controller, home, tracks) = jellyfinQueue()
        controller.playFromCar(home.id, tracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        engine.sounds()
        engine.progress.value = 40_000L
        // The keeper looks at the line again every half second (virtual time)
        passes(CacheKeeper.LINE_POLL_MS + 100)

        passingUntil("j3 saved") { keeperCache.saved.size >= 1 }
        passingUntil("j4 saved") { keeperCache.saved.size >= 2 }
        passingUntil("j5 saved") { keeperCache.saved.size >= 3 }

        assertEquals(
            "the next track (j2) is the next-track cacher's, the playing one plays",
            listOf("j3", "j4", "j5").map { "${home.id.value}|$it|direct" }, keeperCache.saved.toList()
        )
    }

    @Test
    fun theKeeperKeepsOffWhileThePlayingTrackHasNoSoundInHand() {
        val (controller, home, tracks) = jellyfinQueue()
        controller.playFromCar(home.id, tracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        engine.sounds()

        // The first half-minute of a track is its own
        engine.progress.value = 10_000L
        passes(5_000)
        await { }
        assertTrue("nothing while the track has just started", keeperCache.saved.isEmpty())

        engine.progress.value = 31_000L
        passes(CacheKeeper.LINE_POLL_MS + 100)
        until("saved once the track has settled") { keeperCache.saved.isNotEmpty() }
        assertEquals("${home.id.value}|j3|direct", keeperCache.saved.first())
    }

    @Test
    fun theKeeperSavesAYandexQueueAheadToo() {
        val controller = controller(ahead = keeperCache)
        controller.playTrack("1", playlist("1", "2", "3", "4"), PlaylistSource.LIBRARY)
        controller.settle()
        engine.sounds()
        engine.progress.value = 40_000L
        passes(CacheKeeper.LINE_POLL_MS + 100)

        passingUntil("3 saved") { keeperCache.saved.size >= 1 }
        passingUntil("4 saved") { keeperCache.saved.size >= 2 }

        assertEquals(listOf("3", "4"), keeperCache.saved.map { it.split('|')[1] })
    }

    // endregion

    // region Phase 11 step 2: the player-side surfaces act on the playing entry's account (B3–B6)

    /** An account's favourites in memory: what the heart shows, every write noted in [calls]. */
    private class AccountFavorites(liked: Set<org.tegro.yamp.domain.queue.TrackRef> = emptySet()) : org.tegro.yamp.domain.provider.Favorites {
        override val supports = setOf(org.tegro.yamp.domain.provider.FavKind.TRACK)
        override val likedIds = kotlinx.coroutines.flow.MutableStateFlow(liked)
        override val likedTracks = kotlinx.coroutines.flow.MutableStateFlow<List<Track>>(emptyList())
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun isLoaded() = true
        override suspend fun refresh(maxAgeMs: Long): org.tegro.yamp.domain.provider.Outcome<Boolean> =
            org.tegro.yamp.domain.provider.Outcome.Ok(false)
        override suspend fun set(track: Track, liked: Boolean): org.tegro.yamp.domain.provider.Outcome<Unit> {
            calls += "${track.ref.id} $liked"
            likedIds.value = if (liked) likedIds.value + track.ref else likedIds.value - track.ref
            return org.tegro.yamp.domain.provider.Outcome.Ok(Unit)
        }
    }

    /** What the reactions asked of the files (the likes' downloads): a queue-only dislike asks nothing. */
    private val reactionFiles = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** The reactions as the app builds them, over [controller] and these accounts' [favourites]. */
    private fun reactionsOver(
        controller: PlaybackController,
        favourites: Map<org.tegro.yamp.domain.account.AccountId, AccountFavorites>
    ) = TrackReactions(
        org.tegro.yamp.data.provider.yandex.repository.LibraryRepository(FixedYandexClients(api), auth, cacheManager),
        RadioRepository(context), controller.linkState,
        object : DislikeQueue {
            override fun onTrackDisliked(trackId: String, playingOnly: Boolean) = controller.onTrackDisliked(trackId, playingOnly)
            override fun undoDislike(undo: DislikeUndo) {
                controller.undoDislike(undo)
            }
        },
        object : ReactionDownloads {
            override suspend fun remove(trackId: String, by: org.tegro.yamp.domain.account.AccountId) {
                reactionFiles += "remove $trackId"
            }
            override suspend fun download(trackId: String, account: org.tegro.yamp.domain.account.AccountId) {
                reactionFiles += "download $trackId"
            }
        },
        { favourites[it] },
        { it in favourites.keys },
        null,
        org.tegro.yamp.data.favourites.likedIdsOfAccounts(
            kotlinx.coroutines.flow.flowOf(
                favourites.keys.map { org.tegro.yamp.domain.account.ProviderAccount(checkNotNull(it.provider), it, it.id, null, false) }
            )
        ) { favourites[it] }
    )

    private class TwoUsers(
        val controller: PlaybackController,
        val alex: org.tegro.yamp.domain.account.AccountId,
        val sam: org.tegro.yamp.domain.account.AccountId,
        val songs: List<Track>
    )

    /** Two users of one Jellyfin server, alex signed in first. */
    private fun twoJellyfinUsers(prefs: String, queueManager: QueueManager = manager()): TwoUsers {
        val first = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media", userId = "u1", userName = "alex", token = "t1"
        )
        val second = first.copy(userId = "u2", userName = "sam", token = "t2")
        val store = org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore {
            context.getSharedPreferences(prefs, android.content.Context.MODE_PRIVATE)
        }.apply { add(first); add(second) }
        val streams = object : org.tegro.yamp.domain.provider.StreamResolver {
            override fun cached(track: org.tegro.yamp.domain.queue.TrackRef): org.tegro.yamp.domain.provider.ResolvedStream? = null
            override suspend fun resolve(
                track: org.tegro.yamp.domain.queue.TrackRef,
                prefs: org.tegro.yamp.domain.provider.StreamPrefs
            ): org.tegro.yamp.domain.provider.Outcome<org.tegro.yamp.domain.provider.ResolvedStream> =
                org.tegro.yamp.domain.provider.Outcome.Ok(org.tegro.yamp.domain.provider.ResolvedStream("http://10.0.2.2:8096/Audio/${track.id}/universal"))
            override fun invalidate(track: org.tegro.yamp.domain.queue.TrackRef) = Unit
        }
        val controller = controller(queueManager = queueManager, jellyfin = store, otherStreams = { who -> streams.takeIf { who == first.id || who == second.id } })
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        val songs = listOf("j1", "j2").map {
            Track(ref = refs.track(it), title = "Song $it", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        }
        return TwoUsers(controller, first.id, second.id, songs)
    }

    /** The reactions go out on the main dispatcher and the sets come back on another thread. */
    /** [eventually] for a condition that itself suspends (a read of the cache). */
    private fun eventuallyAsync(what: String, done: suspend () -> Boolean) = await {
        val deadline = System.currentTimeMillis() + 8_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out: $what" }
            kotlinx.coroutines.delay(10)
            time.scheduler.runCurrent()
        }
    }

    private fun eventually(what: String, done: () -> Boolean) = await {
        val deadline = System.currentTimeMillis() + 8_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out: $what" }
            kotlinx.coroutines.delay(10)
            time.scheduler.runCurrent()
        }
    }

    /** The custom actions of the notification's, lock screen's and car's buttons, as the service would set them now. */
    private fun sessionActions(controller: PlaybackController, reactions: TrackReactions): List<String> = await {
        val shown = sessionButtons(context, controller, reactions).first()
        shown.buttons.mapNotNull { it.sessionCommand?.customAction }.map { checkNotNull(SessionButtons.actionFor(it, checkNotNull(shown.target))) }
    }

    /** A press of the button the session shows now for [action]. */
    private fun pressShown(controller: PlaybackController, reactions: TrackReactions, action: String): Int =
        pressSessionButton(controller, reactions, SessionButtons.boundTo(action, checkNotNull(controller.reactionTarget.value).key))

    private fun widgetKey(controller: PlaybackController): String? = controller.reactionTarget.value?.key

    @Test
    fun theSessionsAndWidgetsHeartGoToTheQueuesUserOfTwoOnOneServer() {
        val users = twoJellyfinUsers("controller_b3_press")
        val controller = users.controller
        val alex = AccountFavorites()
        val sam = AccountFavorites()
        val reactions = reactionsOver(controller, linkedMapOf(users.alex to alex, users.sam to sam))
        controller.playFromCar(users.sam, users.songs, "j1", PlaylistSource.SEARCH)
        controller.settle()
        assertEquals(users.sam, controller.playingAccount)
        assertEquals(users.sam, controller.playingAccountFlow.value)

        // The notification, the lock screen and the car
        assertEquals(SessionResult.RESULT_SUCCESS, pressShown(controller, reactions, SessionButtons.LIKE_ACTION))
        eventually("sam liked") { sam.calls.size == 1 }
        eventually("the button is filled") { SessionButtons.LIKED_ACTION in sessionActions(controller, reactions) }

        // A widget
        pressWidgetButton(controller, reactions, WidgetActionReceiver.ACTION_LIKE, widgetKey(controller))
        eventually("sam unliked") { sam.calls.size == 2 }

        // The full player, its ⋮ and Home: the account the screen follows
        reactions.pressHeart(users.songs[0], controller.playingAccountFlow.value)
        eventually("sam liked again") { sam.calls.size == 3 }

        assertEquals(listOf("j1 true", "j1 false", "j1 true"), sam.calls.toList())
        assertTrue("never the first user on the server", alex.calls.isEmpty())
    }

    @Test
    fun theHeartsFollowTheUserWhenTwoQueuesHoldTheSameTrack() {
        val users = twoJellyfinUsers("controller_b3_filled")
        val controller = users.controller
        val alex = AccountFavorites(setOf(users.songs[0].ref))
        val sam = AccountFavorites()
        val reactions = reactionsOver(controller, linkedMapOf(users.alex to alex, users.sam to sam))
        val hub = WidgetStateHub(
            context, controller, reactions,
            org.tegro.yamp.data.account.SignedInAccounts(auth, noJellyfin(), accountOrder, null)
        )
        controller.playFromCar(users.alex, users.songs, "j1", PlaylistSource.SEARCH)
        controller.settle()
        eventually("alex's heart is filled") { hub.now.value.isLiked }
        assertTrue(playingLiked(controller.currentTrack.value, controller.playingAccountFlow.value, reactions.likedByAccount.value))

        controller.playFromCar(users.sam, users.songs, "j1", PlaylistSource.SEARCH)
        controller.settle()

        eventually("sam's heart is empty") { !hub.now.value.isLiked && hub.now.value.canLike }
        assertFalse(playingLiked(controller.currentTrack.value, controller.playingAccountFlow.value, reactions.likedByAccount.value))
        assertTrue(SessionButtons.LIKE_ACTION in sessionActions(controller, reactions))
    }

    @Test
    fun anOldButtonDoesNothingAfterTheQueueChangesToTheSameTrack() {
        val users = twoJellyfinUsers("controller_b6_stale")
        val controller = users.controller
        val alex = AccountFavorites()
        val sam = AccountFavorites()
        val reactions = reactionsOver(controller, linkedMapOf(users.alex to alex, users.sam to sam))
        val hub = WidgetStateHub(
            context, controller, reactions,
            org.tegro.yamp.data.account.SignedInAccounts(auth, noJellyfin(), accountOrder, null)
        )
        controller.playFromCar(users.alex, users.songs, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val drawn = checkNotNull(widgetKey(controller))
        eventually("drawn for alex's entry") { hub.now.value.trackId == drawn }
        val button = SessionButtons.boundTo(SessionButtons.LIKE_ACTION, drawn)

        controller.playFromCar(users.sam, users.songs, "j1", PlaylistSource.SEARCH)
        controller.settle()

        eventually("the widget is drawn anew for the same track") { hub.now.value.trackId == widgetKey(controller) }
        assertTrue(hub.now.value.trackId != drawn)
        assertEquals(SessionError.ERROR_INVALID_STATE, pressSessionButton(controller, reactions, button))
        assertEquals("a plain action names no entry", SessionError.ERROR_INVALID_STATE,
            pressSessionButton(controller, reactions, SessionButtons.LIKE_ACTION))
        pressWidgetButton(controller, reactions, WidgetActionReceiver.ACTION_LIKE, drawn)
        pressWidgetButton(controller, reactions, WidgetActionReceiver.ACTION_LIKE, null)
        controller.settle()
        assertTrue(alex.calls.isEmpty())
        assertTrue(sam.calls.isEmpty())
    }

    @Test
    fun aListStartedFromAnotherQueueShowsNoOldContentOfItsQueueFirst() {
        val users = twoJellyfinUsers("controller_b7_start")
        val controller = users.controller
        controller.playFromCar(users.sam, users.songs, "j2", PlaylistSource.SEARCH)
        controller.settle()
        val sams = controller.activeQueue.value!!.queue.id
        controller.playFromCar(users.alex, users.songs, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val alexs = controller.activeQueue.value!!.queue.id
        val shown = java.util.concurrent.CopyOnWriteArrayList<Pair<Long?, List<String>>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { managerScopes += it }
        scope.launch {
            controller.activeQueue.collect { q -> shown += q?.queue?.id to q?.entries.orEmpty().map { it.ref.id } }
        }

        controller.playFromCar(users.sam, users.songs.take(1), "j1", PlaylistSource.SEARCH)
        controller.settle()

        assertEquals(sams, controller.activeQueue.value!!.queue.id)
        val contents = shown.distinct()
        assertEquals(listOf<Pair<Long?, List<String>>>(alexs to listOf("j1", "j2"), sams to listOf("j1")), contents)
    }

    @Test
    fun theTrackFadingOutKeepsItsGainWhenAListStartsInAnotherQueue() {
        await { settings.setNormalizeVolume(true) }
        val users = twoJellyfinUsers("controller_b7_gains")
        val controller = users.controller
        fun loud(id: String) = users.songs[0].copy(
            ref = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1").track(id), loudness = org.tegro.yamp.domain.media.Loudness(-8.0, null)
        )
        controller.playFromCar(users.sam, listOf(loud("old")), "old", PlaylistSource.SEARCH)
        controller.settle()
        controller.playFromCar(users.alex, listOf(loud("out")), "out", PlaylistSource.SEARCH)
        controller.settle()
        eventually("alex's track has its gain") { "out" in engine.gained.lastOrNull().orEmpty() }

        controller.playFromCar(users.sam, listOf(loud("in")), "in", PlaylistSource.SEARCH)
        controller.settle()

        eventually("the new list has its gain") { "in" in engine.gained.last() }
        assertEquals("the one fading out and the one coming in", setOf("out", "in"), engine.gained.last())
    }

    /** An older mix queue of the driver whose track only the passenger has cached: it plays under the passenger. */
    private fun mixEntryOfThePassenger(): Pair<PlaybackController, org.tegro.yamp.domain.account.AccountId> {
        val passenger = org.tegro.yamp.domain.account.AccountId(signInPassenger())
        val queues = manager()
        await {
            val made = queues.create("Mix", account = account)
            queues.switchTo(made.id, null)
            queues.replaceActive(listOf(track("6")), PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", account)
        }
        cache.put(passenger.value, "6", "mp3-192", snapshot("6"))
        goOffline()
        val controller = controller(queueManager = queues)
        controller.play()
        controller.settle()
        return controller to passenger
    }

    @Test
    fun aMixEntryOfAnotherAccountIsLikedDislikedAndUndoneUnderThatAccount() {
        val (controller, passenger) = mixEntryOfThePassenger()
        val driver = org.tegro.yamp.domain.account.AccountId(account)
        val drivers = AccountFavorites()
        val passengers = AccountFavorites()
        val reactions = reactionsOver(controller, linkedMapOf(driver to drivers, passenger to passengers))
        val dislikes = java.util.concurrent.CopyOnWriteArrayList<Dislike>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { managerScopes += it }
        scope.launch { reactions.dislikes.collect { dislikes += it } }
        assertEquals("the queue is the driver's", account, controller.activeQueue.value?.queue?.account)
        assertEquals(passenger, controller.playingAccountFlow.value)

        pressShown(controller, reactions, SessionButtons.LIKE_ACTION)
        eventually("passenger liked") { passengers.calls.size == 1 }
        pressWidgetButton(controller, reactions, WidgetActionReceiver.ACTION_LIKE, widgetKey(controller))
        eventually("passenger unliked") { passengers.calls.size == 2 }
        assertEquals(listOf("6 true", "6 false"), passengers.calls.toList())
        assertTrue(drivers.calls.isEmpty())

        requests.clear()
        pressShown(controller, reactions, SessionButtons.DISLIKE_ACTION)
        eventually("disliked") { requests.any { it == "POST users/1002/dislikes/tracks/add-multiple" } }
        controller.settle()
        reactions.undoDislike(dislikes.single())
        eventually("undone") { requests.any { it == "POST users/1002/dislikes/tracks/remove" } }
        assertTrue("nothing went to the driver", requests.none { it.startsWith("POST users/1001/") })
    }

    @Test
    fun theWidgetsDislikeGoesToThePlayingEntrysAccountToo() {
        val (controller, passenger) = mixEntryOfThePassenger()
        val reactions = reactionsOver(controller, linkedMapOf(passenger to AccountFavorites()))
        requests.clear()

        pressWidgetButton(controller, reactions, WidgetActionReceiver.ACTION_DISLIKE, widgetKey(controller))

        eventually("disliked") { requests.any { it == "POST users/1002/dislikes/tracks/add-multiple" } }
        assertTrue(requests.none { it.startsWith("POST users/1001/") })
    }

    // region Dislike of a Jellyfin track (Phase 11-a B-2), through the reactions the app builds over the real controller

    private fun jellyfinTracksOf(vararg ids: String): List<Track> {
        val refs = org.tegro.yamp.provider.jellyfin.JellyfinRefs("srv1")
        return ids.map { id ->
            Track(ref = refs.track(id), title = "Song $id", artists = emptyList(), album = null, durationMs = 180_000L, cover = null, explicit = false)
        }
    }

    private fun collectDislikes(reactions: TrackReactions): java.util.concurrent.CopyOnWriteArrayList<Dislike> {
        val got = java.util.concurrent.CopyOnWriteArrayList<Dislike>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { managerScopes += it }
        scope.launch { reactions.dislikes.collect { got += it } }
        return got
    }

    @Test
    fun aJellyfinDislikeRemovesThePlayingEntryPlaysTheNextAndUndoBringsItBackWithoutYandex() {
        val (controller, home, _) = jellyfinSetup("controller_b2_basic")
        val tracks = jellyfinTracksOf("j1", "j2", "j3", "j4")
        controller.playFromCar(home.id, tracks, "j2", PlaylistSource.SEARCH)
        controller.settle()
        val reactions = reactionsOver(controller, mapOf(home.id to AccountFavorites()))
        val dislikes = collectDislikes(reactions)
        engine.sounds()
        engine.progress.value = 42_000
        engine.calls.clear()
        requests.clear()

        reactions.dislike(tracks[1], home.id)
        controller.settle()

        assertEquals("the next plays (the Next path)", listOf("j3"), engine.played.map { it.trackId })
        assertEquals(listOf("j1", "j3", "j4"), controller.currentPlaylist.value.ids)
        assertEquals("j3", controller.currentTrack.value?.idString)
        eventually("one Dislike, after the removal") { dislikes.size == 1 }
        assertTrue("it says: only removed from the queue", dislikes.single().queueOnly)
        assertTrue("no Yandex request", requests.isEmpty())
        assertTrue("no download change", reactionFiles.isEmpty())

        reactions.undoDislike(dislikes.single())
        controller.settle()

        assertEquals("back at its index", listOf("j1", "j2", "j3", "j4"), controller.currentPlaylist.value.ids)
        assertEquals("j2", controller.currentTrack.value?.idString)
        assertEquals("and plays from where it was", 42_000L, engine.played.last().positionMs)
        assertTrue("Undo calls no Yandex library either", requests.isEmpty())
        assertTrue(reactionFiles.isEmpty())
    }

    @Test
    fun aJellyfinTrackQueuedTwiceKeepsItsOtherCopy() {
        val (controller, home, _) = jellyfinSetup("controller_b2_copies")
        val tracks = jellyfinTracksOf("j1", "j2", "j3")
        controller.playFromCar(home.id, tracks + tracks[0], "j1", PlaylistSource.SEARCH)
        controller.settle()
        val reactions = reactionsOver(controller, mapOf(home.id to AccountFavorites()))
        val dislikes = collectDislikes(reactions)

        reactions.dislike(tracks[0], home.id)
        controller.settle()

        assertEquals("only the playing entry went", listOf("j2", "j3", "j1"), controller.currentPlaylist.value.ids)
        assertEquals("j2", controller.currentTrack.value?.idString)
        eventually("Dislike") { dislikes.size == 1 }
        reactions.undoDislike(dislikes.single())
        controller.settle()
        assertEquals(listOf("j1", "j2", "j3", "j1"), controller.currentPlaylist.value.ids)
    }

    @Test
    fun aJellyfinDislikeOfTheOnlyEntryEmptiesTheQueueAndAPressWithNothingLeftEmitsNothing() {
        val (controller, home, _) = jellyfinSetup("controller_b2_only")
        val tracks = jellyfinTracksOf("j1")
        controller.playFromCar(home.id, tracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val reactions = reactionsOver(controller, mapOf(home.id to AccountFavorites()))
        val dislikes = collectDislikes(reactions)

        reactions.dislike(tracks[0], home.id)
        controller.settle()
        eventually("Dislike") { dislikes.size == 1 }
        assertEquals(emptyList<String>(), controller.currentPlaylist.value.ids)
        assertNull(controller.currentTrack.value)

        // The track is not in the queue any more: a stale press (a late widget tap) removes nothing and says nothing
        reactions.dislike(tracks[0], home.id)
        controller.settle()
        assertEquals("no second Dislike, no stray Undo", 1, dislikes.size)
        assertTrue(requests.none { it.startsWith("POST") })
    }

    @Test
    fun aDoublePressOnAJellyfinTrackRemovesOneEntryAndEmitsOnce() {
        val (controller, home, _) = jellyfinSetup("controller_b2_double")
        val tracks = jellyfinTracksOf("j1", "j2", "j3")
        controller.playFromCar(home.id, tracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        val reactions = reactionsOver(controller, mapOf(home.id to AccountFavorites()))
        val dislikes = collectDislikes(reactions)

        reactions.dislike(tracks[0], home.id)
        reactions.dislike(tracks[0], home.id)
        controller.settle()

        eventually("Dislike") { dislikes.size == 1 }
        assertEquals(listOf("j2", "j3"), controller.currentPlaylist.value.ids)
        assertEquals("j2", controller.currentTrack.value?.idString)
        assertEquals(1, dislikes.size)
    }

    @Test
    fun aJellyfinEntryOfAnOfflineMixIsRemovedLikeAnyOther() {
        val queues = manager()
        val (controller, home, _) = jellyfinSetup("controller_b2_mix", queues = queues)
        val tracks = jellyfinTracksOf("j1", "j2", "j3")
        await {
            val made = queues.create("Mix", account = home.id.value)
            queues.switchTo(made.id, null)
            queues.replaceActive(tracks, PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", home.id.value)
        }
        controller.play()
        controller.settle()
        val reactions = reactionsOver(controller, mapOf(home.id to AccountFavorites()))
        val dislikes = collectDislikes(reactions)
        val playing = checkNotNull(controller.currentTrack.value)
        assertEquals("the entry plays under the Jellyfin account", home.id, controller.playingAccount)
        assertTrue(reactions.dislikeOffered(playing, controller.playingAccount))

        reactions.dislike(playing, checkNotNull(controller.playingAccount))
        controller.settle()

        eventually("Dislike") { dislikes.size == 1 }
        assertEquals(listOf("j2", "j3"), controller.currentPlaylist.value.ids)
        assertEquals("j2", controller.currentTrack.value?.idString)
    }

    // endregion

    @Test
    fun qualityDetailsShowThePlusOfTheAccountTheTrackPlaysUnder() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first().copy(hasPlus = true, plusCheckedAt = 1L))
        val (controller, home, jellyfinTracks) = jellyfinSetup("controller_b4")

        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()

        assertNull("a Jellyfin track has no Plus to report, whatever the Yandex account's", controller.qualityDetails()!!.hasPlus)
    }

    @Test
    fun qualityDetailsOfAMixEntryAreItsOwnAccounts() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first().copy(hasPlus = true, plusCheckedAt = 1L))
        val (controller, passenger) = mixEntryOfThePassenger()
        auth.allAccounts.value = auth.allAccounts.value.map {
            if (it.accountId() == passenger) it.copy(hasPlus = false, plusCheckedAt = 2L) else it
        }

        assertEquals(false, controller.qualityDetails()!!.hasPlus)
    }

    /** A Yandex radio of the second account, then the driver's own queue active: what is re-seeded is not what plays. */
    private fun radioOfTheSecondAccount(driverPlus: Boolean, secondPlus: Boolean): Pair<PlaybackController, Long> {
        val driver = auth.allAccounts.value.first().copy(hasPlus = driverPlus, plusCheckedAt = 1L)
        auth.allAccounts.value = listOf(driver, second.copy(hasPlus = secondPlus, plusCheckedAt = 1L))
        val manager = manager()
        val controller = controller(queueManager = manager)
        val radio = await {
            val own = manager.create("Mine", account = anna.value)
            manager.switchTo(own.id, null)
            manager.startRadio(RadioTarget.New, "yandex:track:1", "Radio: Track 1", false, emptyList(), account = "yandex:2002")
        }
        controller.settle()
        stations["track:2"] = ArrayDeque(listOf(listOf("s1", "s2", "s3")))
        return controller to radio.id
    }

    /** The radio picker's row, through its ViewModel. */
    private fun reseedFromThePicker(controller: PlaybackController, radioId: Long) {
        val picker = org.tegro.yamp.presentation.queues.QueueSwitcherViewModel(
            controller, auth, settings,
            org.tegro.yamp.data.account.SignedInAccounts(auth, noJellyfin(), accountOrder, null),
            plusGate,
            org.tegro.yamp.data.account.SignInGate.None,
            OfflineMixAccounts({ emptyList() }, cache, downloaded, { _, _ -> false }, { false }, { false }, { emptySet() })
        )
        picker.open(org.tegro.yamp.presentation.queues.QueueSwitcherRequest.StartRadio(radioSeed("2"), account = anna))
        picker.reseedRadio(radioId, keepHistory = false)
        controller.settle()
    }

    @Test
    fun reSeedingARadioIsRefusedWhenItsOwnAccountHasNoPlus() {
        val (controller, radioId) = radioOfTheSecondAccount(driverPlus = true, secondPlus = false)

        reseedFromThePicker(controller, radioId)

        val radio = controller.queues.value.single { it.queue.id == radioId }
        assertEquals("the radio is as it was", "yandex:track:1", radio.queue.seed)
        assertFalse(radio.isActive)
        assertTrue(engine.played.isEmpty())
    }

    @Test
    fun reSeedingARadioAsksItsOwnAccountForPlusNotTheOneThatPlays() {
        val (controller, radioId) = radioOfTheSecondAccount(driverPlus = false, secondPlus = true)

        reseedFromThePicker(controller, radioId)
        await { controller.currentPlaylist.first { "s1" in it.ids } }
        controller.settle()

        val radio = controller.queues.value.single { it.queue.id == radioId }
        assertEquals("yandex:track:2", radio.queue.seed)
        assertEquals("yandex:2002", radio.queue.account)
        assertTrue(radio.isActive)
    }

    /** A Jellyfin track streaming in FLAC while a Yandex account is the one in context. */
    private fun playingLosslessJellyfin(prefs: String): Pair<PlaybackController, org.tegro.yamp.domain.account.AccountId> {
        val (controller, home, jellyfinTracks) = jellyfinSetup(prefs)
        resolver.qualities["j1"] = org.tegro.yamp.data.network.TrackPreloadManager.StreamQuality("flac", 900)
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        engine.sounds()
        return controller to home.id
    }

    @Test
    fun aQualityChoiceThatMakesThePlayingAccountCompatibleRestartsItsFlac() {
        val (controller, home) = playingLosslessJellyfin("controller_b6_playing")
        val before = engine.played.size
        resolver.compatibleAccounts += home

        controller.onSoundModeChanged()
        controller.settle()

        assertEquals(before + 1, engine.played.size)
    }

    @Test
    fun aQualityChoiceOfAnotherAccountLeavesThePlayingTrackAlone() {
        val (controller, _) = playingLosslessJellyfin("controller_b6_other")
        val before = engine.played.size
        resolver.compatibleAccounts += org.tegro.yamp.domain.account.AccountId(account)

        controller.onSoundModeChanged()
        controller.settle()

        assertEquals(before, engine.played.size)
    }

    /** A Yandex track playing with its next one readied beside it; the journal of the engine is cleared. */
    private fun playingWithNextReady(): PlaybackController {
        val controller = controller()
        controller.playing("1", playlist("1", "2", "3"))
        engine.prepareNextTrackEvent.tryEmit(Unit)
        controller.settle()
        assertEquals("the next track is readied beside the playing one", listOf("2"), engine.prepared)
        engine.calls.clear()
        return controller
    }

    @Test
    fun aQualityEditOfAnotherAccountKeepsTheReadiedNextTrack() {
        val controller = playingWithNextReady()
        assertEquals(org.tegro.yamp.domain.account.AccountId(account), controller.playingAccount)

        controller.onAccountSoundChanged(org.tegro.yamp.domain.account.AccountId("yandex:other"))
        controller.settle()

        assertFalse("the readied next track stays", "dropStandby" in engine.names)
    }

    @Test
    fun aQualityEditOfThePlayingAccountDropsTheReadiedNextTrack() {
        val controller = playingWithNextReady()

        controller.onAccountSoundChanged(org.tegro.yamp.domain.account.AccountId(account))
        controller.settle()

        assertTrue("the readied next track is dropped", "dropStandby" in engine.names)
    }

    // endregion

    // region Phase 11 step 5: surfaces with no section and no queue (§3.3, D116)

    /** The car's tree over this test's controller: only the start of a voice request or a station is looked at. */
    private fun carTree(controller: PlaybackController): MediaLibraryTree = MediaLibraryTree(
        context,
        org.tegro.yamp.data.provider.radio.FmRadio(context, RadioRepository(context)),
        TrackDownloadManager(context, HttpOnlyClients(client)),
        controller,
        settings,
        org.tegro.yamp.data.account.SignedInAccounts(auth, noJellyfin(), accountOrder, null),
        { null },
        org.tegro.yamp.data.folders.FolderPins { context.getSharedPreferences("controller_car_pins", android.content.Context.MODE_PRIVATE) },
        { org.tegro.yamp.data.download.AccountDownloads.Empty },
        plusGate,
        signInGate
    )

    /** No queue is active, though some are stored: Anna's older, Rock's newer (the user's order is Anna, Rock). */
    private fun noQueueActive(manager: QueueManager): Pair<PlaybackController, Long> {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        forgetSavedLists()
        val controller = controller(queueManager = manager)
        controller.playing("1", playlist("1", "2"))
        val annas = controller.activeQueue.value!!.queue.id
        val rock = await { manager.create("Rock", account = rockId.value) }
        controller.addToQueue(rock.id, playlist("7", "8"), rockId)
        controller.settle()
        touched(annas, 1_000_000_000_000)
        touched(rock.id, 5_000_000_000_000)
        await { manager.leave(null) }
        controller.settle()
        assertNull(controller.activeQueue.value)
        engine.calls.clear()
        return controller to rock.id
    }

    /** Play with no active queue enters the most recently updated queue of a signed-in account and plays it (§3.3). */
    @Test
    fun playWithNoActiveQueueResumesTheMostRecentlyUpdatedQueue() {
        val (controller, rock) = noQueueActive(manager())

        controller.play()
        controller.settle()

        assertEquals(rock, controller.activeQueue.value?.queue?.id)
        assertEquals("7", engine.played.last().trackId)
    }

    /** A queue of a signed-out account is never the one resumed. */
    @Test
    fun playWithNoActiveQueueNeverEntersASignedOutAccountsQueue() {
        val (controller, _) = noQueueActive(manager())
        auth.allAccounts.value = listOf(auth.allAccounts.value.first())

        controller.play()
        controller.settle()

        assertEquals("Anna's, the only signed-in account with a queue", anna.value, controller.activeQueue.value?.queue?.account)
    }

    /** With no queue at all, the first account in the user's order gets its default queue: a Yandex account's is My Wave. */
    @Test
    fun playWithNoQueueAtAllStartsTheFirstAccountInOrderItsMyWave() {
        auth.allAccounts.value = listOf(auth.allAccounts.value.first(), second)
        savedWaves()
        playlist("r1", "a1")
        accountOrder.set(listOf(rockId.value, anna.value))
        val manager = manager()
        val controller = controller(queueManager = manager)
        await { manager.leave(null) }
        await { db.queueDao().queues().forEach { db.queueDao().deleteQueue(it.id) } }
        controller.settle()
        assertNull(controller.activeQueue.value)
        assertTrue(controller.queues.value.isEmpty())

        controller.play()
        controller.settle()

        val now = controller.activeQueue.value!!.queue
        assertEquals(rockId.value, now.account)
        assertEquals(QueueKind.WAVE, now.kind)
        assertEquals("r1", engine.played.last().trackId)
    }

    /** Android Auto "play" with no words while a Jellyfin queue is active resumes it: the Yandex wave does not start. */
    @Test
    fun aVoicePlayWithNoWordsResumesTheActiveJellyfinQueue() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("car_voice_no_words")
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        controller.pause()
        controller.settle()
        val tree = carTree(controller)

        val start = await { tree.resolveStart("") }!!
        assertEquals("gated on the account the resume is for", home.id, start.account)
        start.action()
        controller.settle()

        val now = controller.activeQueue.value!!.queue
        assertEquals(home.id.value, now.account)
        assertEquals(QueueKind.STATIC, now.kind)
        assertEquals("j1", engine.played.last().trackId)
        assertTrue("no Yandex wave was made", controller.queues.value.none { it.queue.kind == QueueKind.WAVE && it.queue.account == anna.value && it.isActive })
    }

    /** The same when the words find nothing. */
    @Test
    fun aVoicePlayThatFindsNothingResumesTheActiveQueueToo() {
        val (controller, home, jellyfinTracks) = jellyfinSetup("car_voice_no_hit")
        controller.playFromCar(home.id, jellyfinTracks, "j1", PlaylistSource.SEARCH)
        controller.settle()
        controller.pause()
        controller.settle()
        val tree = carTree(controller)

        val start = await { tree.resolveStart("", "zzzz nothing like it") }!!
        start.action()
        controller.settle()

        assertEquals(home.id.value, controller.activeQueue.value!!.queue.account)
        assertEquals("j1", engine.played.last().trackId)
    }

    /** With no active queue a voice "play" is gated on, and starts, what Play would: the most recently updated queue. */
    @Test
    fun aVoicePlayWithNoActiveQueueStartsTheMostRecentQueue() {
        val (controller, rock) = noQueueActive(manager())
        val tree = carTree(controller)

        val start = await { tree.resolveStart("") }!!

        assertEquals(rockId, start.account)
        start.action()
        controller.settle()
        assertEquals(rock, controller.activeQueue.value?.queue?.id)
        assertEquals("7", engine.played.last().trackId)
    }

    /** FM is gated on the active queue's account; with no queue there is no gate (D76, D101). */
    @Test
    fun anFmStationIsGatedOnTheActiveQueuesAccountAndNotAtAllWithNoQueue() {
        val stationId = org.tegro.yamp.data.provider.radio.FmRadio(context, RadioRepository(context)).stations().first().id
        val noPlus = auth.allAccounts.value.first().copy(hasPlus = false, plusCheckedAt = 5_000L)
        auth.allAccounts.value = listOf(noPlus, second)
        val manager = manager()
        val controller = controller(queueManager = manager)
        val tree = carTree(controller)
        val annasQueue = await { manager.create("Main", account = anna.value) }
        await { manager.switchTo(annasQueue.id, null) }
        controller.settle()

        val withQueue = await { tree.resolveStart("radio/$stationId") }!!
        assertEquals(anna, withQueue.account)
        assertTrue("Anna has no Plus", tree.blocksPlus(withQueue.account))

        await { manager.leave(null) }
        controller.settle()
        val withNone = await { tree.resolveStart("radio/$stationId") }!!
        assertNull(withNone.account)
        assertFalse(tree.blocksPlus(withNone.account))
    }

    // endregion
}
