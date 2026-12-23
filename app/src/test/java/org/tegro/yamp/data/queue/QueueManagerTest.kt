package org.tegro.yamp.data.queue

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.dto.ArtistDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.RadioTarget
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridgeApi

/** The manager owns the active queue and writes every change through before returning (E3, E5). */
@OptIn(ExperimentalCoroutinesApi::class)
class QueueManagerTest {
    private val owner = AccountId.yandex("1")
    private suspend fun QueueManager.play(tracks: List<Track>, start: Int = 0) =
        playList(owner, tracks, start, "Album · X", "Main", null, false) { true }!!

    private val store = FakeQueueStore()
    private val remembered = mutableListOf<Track>()
    private val bridge = object : QueueTrackBridgeApi {
        override suspend fun remember(tracks: List<Track>) { remembered += tracks }
        override suspend fun recall(entries: List<QueueEntry>): List<Track> = entries.map { e -> dto(e.ref.id, e.title) }
    }

    private fun dto(id: String, title: String = "Track $id"): Track =
        TrackDetailsDto(id = JsonPrimitive(id), title = title, artists = listOf(ArtistDto(name = "Band"))).toTrack()

    private fun manager(dispatcher: kotlinx.coroutines.CoroutineDispatcher, backing: org.tegro.yamp.domain.queue.QueueStore = store): QueueManager {
        val dispatchers = object : DispatcherProvider {
            override val main get() = dispatcher
            override val io get() = dispatcher
            override val default get() = dispatcher
        }
        return QueueManager(backing, bridge, CoroutineScope(SupervisorJob() + dispatcher), dispatchers)
    }

    @Test
    fun cursorAndPositionArePrivateUntilStorageReturns() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var atCommit: () -> Unit = {}
        val backing = object : org.tegro.yamp.domain.queue.QueueStore by store {
            override suspend fun <T> atomic(block: suspend () -> T): T = block().also { atCommit() }
        }
        val manager = manager(dispatcher, backing)
        val before = manager.play(listOf(dto("1"), dto("2")))
        atCommit = { assertEquals(before, manager.active.value) }
        manager.moveCursor(before.entries.last().entryId, 20L)
        val moved = manager.active.value!!
        assertEquals(1, moved.cursorIndex)
        atCommit = { assertEquals(moved, manager.active.value) }
        manager.savePosition(42L)
        assertEquals(42L, manager.active.value!!.queue.positionMs)
    }

    @Test
    fun playingAListReplacesTheActiveQueueAndCreatesItWhenThereIsNone() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        assertNull(m.active.value)
        val active = m.play(listOf(dto("1"), dto("2"), dto("1")), 1)
        assertEquals("Main", active.queue.name)
        assertEquals(3, active.size)
        assertEquals("the cursor is on the chosen track", 1, active.cursorIndex)
        assertEquals("duplicates are two entries", 3, active.entries.map { it.entryId }.distinct().size)
        assertEquals(listOf("1", "2", "1"), active.tracks.map { it.ref.id })
        assertTrue("the DTOs were remembered for playback", remembered.size == 3)
        assertEquals(active.queue.id, store.queuesById.keys.single())
    }

    @Test
    fun theCursorMovesByEntryIdNotByTrackId() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.play(listOf(dto("1"), dto("2"), dto("1")))
        m.moveCursor(a.entries[2].entryId, positionMs = 5_000L)
        assertEquals(2, m.active.value!!.cursorIndex)
        assertEquals(a.entries[2].entryId, store.queuesById[a.queue.id]!!.cursorEntryId)
        assertEquals(5_000L, store.queuesById[a.queue.id]!!.positionMs)
    }

    @Test
    fun activeWaveAndRadioAcceptExplicitEditsButRemainProtectedFromHistoryAndPickerWrites() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val wave = m.waveQueue(owner.value, "Wave")
        val radio = m.startRadio(RadioTarget.New, "yandex:track:1", "Radio", false, listOf(dto("1")), owner.value) { true }!!
        for (generated in listOf(wave, radio)) {
            m.switchTo(generated.id, null)
            assertTrue(m.add(generated.id, listOf(dto("2")), owner, true, true) { true })
            assertTrue(m.add(generated.id, listOf(dto("4")), owner, true, false) { true })
            assertTrue(!m.add(generated.id, listOf(dto("5")), owner, false, false) { true })
            val before = store.entries(generated.id)
            assertEquals("4", before.last().ref.id)
            val history = m.playList(owner, listOf(dto("3")), 0, "Library", "Main", null, insert = true) { true }!!
            assertEquals(QueueKind.STATIC, history.queue.kind)
            assertEquals("3", history.cursorTrack?.ref?.id)
            assertEquals(before, store.entries(generated.id))
        }
    }

    @Test
    fun everyMutationIsWrittenBeforeItReturns() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.play(listOf(dto("1"), dto("2")))
        val before = store.writes
        m.add(a.queue.id, listOf(dto("9")), owner, true, true) { true }
        assertTrue(store.writes > before)
        assertEquals(listOf("1", "9", "2"), m.active.value!!.entries.map { it.ref.id })
        val w2 = store.writes
        m.remove(m.active.value!!.entries[2].entryId)
        assertTrue(store.writes > w2)
        assertEquals(listOf("1", "9"), m.active.value!!.entries.map { it.ref.id })
        m.savePosition(42L)
        assertEquals(42L, store.queuesById[a.queue.id]!!.positionMs)
    }

    @Test
    fun removingTheCursorEntryIsRefused() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.play(listOf(dto("1"), dto("2")))
        m.remove(a.entries[0].entryId)
        assertEquals(2, m.active.value!!.size)
    }

    @Test
    fun switchingSavesThePositionAndLoadsTheTargetAtItsCursor() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val main = m.play(listOf(dto("1"), dto("2")))
        val family = m.create("With family", owner.value)
        m.add(family.id, listOf(dto("7"), dto("8")), owner, false, false) { true }
        store.saveCursor(family.id, store.entriesByQueue[family.id]!![1].entryId, 30_000L)
        m.switchTo(family.id, currentPositionMs = 12_000L)
        assertEquals(12_000L, store.queuesById[main.queue.id]!!.positionMs)
        val active = m.active.value!!
        assertEquals(family.id, active.queue.id)
        assertEquals(1, active.cursorIndex)
        assertEquals(30_000L, active.queue.positionMs)
        testScheduler.advanceUntilIdle() // the summaries flow is collected on the app scope
        assertTrue(m.queues.value.single { it.queue.id == family.id }.isActive)
    }

    @Test
    fun legacyQueueRequiresAnExplicitPresentOwnerAndKeepsTheExactCursor() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val main = m.play(listOf(dto("1"), dto("1")), 1)
        val old = main.queue.copy(account = null, positionMs = 3210L)
        store.update(old)
        m.load()
        assertTrue(!m.assignLegacy(old.id, AccountId.local()) { true })
        assertTrue(!m.assignLegacy(old.id, owner) { false })
        assertNull(m.queue(old.id)?.account)
        assertTrue(m.assignLegacy(old.id, owner) { true })
        assertEquals(old.copy(account = owner.value), m.queue(old.id))
        assertEquals(main.entries, store.entries(old.id))
        assertTrue(!m.assignLegacy(old.id, AccountId.yandex("2")) { true })
    }

    @Test
    fun restartingWaveKeepsThePlayingOccurrenceAndPosition() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val wave = m.waveQueue(owner.value, "Wave")
        m.switchTo(wave.id, null)
        m.restartDynamic(wave.id, null, false, listOf(dto("1"), dto("1"), dto("2")))
        val ids = m.active.value!!.entries.map { it.entryId }
        m.moveCursor(ids[1], 4200L)
        m.restartDynamic(wave.id, null, true, emptyList())
        m.restartDynamic(wave.id, "3", true, listOf(dto("3")))
        m.load()
        val after = m.active.value!!
        assertEquals(ids.take(2), after.entries.take(2).map { it.entryId })
        assertEquals(ids[1], after.queue.cursorEntryId)
        assertEquals(4200L, after.queue.positionMs)
        assertEquals(listOf("1", "1", "3"), after.entries.map { it.ref.id })
    }

    @Test
    fun anExplicitDeleteCanRemoveAMixOrHiddenQueueWithoutSelectingAnotherHiddenOne() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val main = m.play(listOf(dto("1")))
        val hidden = m.create("Hidden", "yandex:2")
        val mix = m.playList(owner, listOf(dto("2")), 0, "OFFLINE_MIX", "Mix", null, false) { true }!!
        assertTrue(!m.add(mix.queue.id, listOf(dto("3")), owner, true, false) { true })
        assertTrue(m.delete(mix.queue.id) { it == owner.value })
        assertEquals(main.queue.id, m.active.value!!.queue.id)
        assertNull(m.queue(mix.queue.id))
        assertTrue(m.delete(hidden.id) { it == owner.value })
        assertNull(m.queue(hidden.id))
        assertTrue(!m.delete(hidden.id) { true })
    }

    @Test
    fun deletingTheActiveQueueActivatesTheNextOne() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val main = m.play(listOf(dto("1")))
        m.create("Hidden", "yandex:2")
        val second = m.create("Second", owner.value)
        m.delete(main.queue.id) { it == owner.value }
        assertEquals(second.id, m.active.value?.queue?.id)
        m.delete(second.id) { it == owner.value }
        assertNull(m.active.value)
    }

    @Test
    fun shuffleKeepsTheCursorFirstAndUnshuffleRestoresTheOrder() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.play((1..6).map { dto("$it") })
        m.moveCursor(a.entries[2].entryId)
        m.setShuffle(true)
        val shuffled = m.active.value!!
        assertTrue(shuffled.queue.shuffle)
        assertEquals("3", shuffled.cursorEntry!!.ref.id)
        assertEquals(0, shuffled.cursorIndex)
        m.setShuffle(false)
        assertEquals((1..6).map { "$it" }, m.active.value!!.entries.map { it.ref.id })
        assertEquals(2, m.active.value!!.cursorIndex)
    }

    @Test
    fun repeatIsPerQueue() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        m.play(listOf(dto("1")))
        m.setRepeat(RepeatMode.OFF)
        assertEquals(RepeatMode.OFF, m.active.value!!.queue.repeat)
        assertEquals(RepeatMode.OFF, store.queuesById.values.single().repeat)
    }

    @Test
    fun aWaveQueueIsOnePerAccountAndOnlyGrows() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val wave = m.waveQueue("u1", "My Wave")
        assertEquals(wave.id, m.waveQueue("u1", "My Wave").id)
        assertEquals(QueueKind.WAVE, wave.kind)
        m.appendFetched(wave.id, listOf(dto("1"), dto("2")))
        m.appendFetched(wave.id, listOf(dto("2"), dto("3")))
        assertEquals(listOf("1", "2", "3"), store.entriesByQueue[wave.id]!!.map { it.ref.id })
    }

    @Test
    fun aJellyfinAccountGetsAnEmptyDefaultQueueOnceAndKeepsItsQueuesOnASecondSignIn() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val account = "jellyfin:srv1/u1"
        val first = m.defaultQueue(account, "Home Media")
        assertEquals(QueueKind.STATIC, first.kind)
        assertEquals(account, first.account)
        assertEquals("Home Media", first.name)
        assertEquals(true, store.entriesByQueue[first.id].orEmpty().isEmpty())
        // Signed out and in again (D62, D83): its queues are still there, nothing new is made
        m.appendFetched(first.id, listOf(dto("1")))
        val again = m.defaultQueue(account, "Home Media")
        assertEquals(first.id, again.id)
        assertEquals(1, store.queuesById.values.count { it.account == account })
    }

    // ---- radios (docs/phase-2-radio.md §3)

    @Test
    fun startingARadioCreatesAQueueWithTheSeedTrackFirstOrReseedsAnExistingOne() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val radio = m.startRadio(RadioTarget.New, "yandex:track:1", "Radio: One", false, listOf(dto("1")), "yandex:1") { true }!!
        assertEquals(QueueKind.RADIO, radio.kind)
        assertEquals("yandex:track:1", radio.seed)
        assertEquals(listOf("1"), store.entriesByQueue[radio.id]!!.map { it.ref.id })
        assertEquals("the cursor is on the seed track", store.entriesByQueue[radio.id]!![0].entryId, radio.cursorEntryId)
        m.appendFetched(radio.id, listOf(dto("2"), dto("3")))

        val reseeded = m.startRadio(RadioTarget.Replace(radio.id), "yandex:artist:7", "Radio: Band", true, emptyList(), "yandex:2") { it.value == "yandex:1" }!!
        assertEquals(radio.id, reseeded.id)
        assertEquals("Radio: Band", reseeded.name)
        assertEquals("yandex:artist:7", reseeded.seed)
        assertTrue(reseeded.keepHistory)
        assertEquals("the old tracks are gone", emptyList<String>(), store.entriesByQueue[radio.id]!!.map { it.ref.id })
        assertNull("an empty radio has no cursor until its first batch", reseeded.cursorEntryId)
        assertNull(m.startRadio(RadioTarget.Replace(-1L), "yandex:track:1", "Gone", false, emptyList(), "yandex:1") { true })
        assertEquals(1, store.queuesById.size)
    }

    @Test
    fun aRadioWithoutKeepDropsItsPlayedHeadAtARefillAndWithKeepRetainsIt() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val radio = m.startRadio(RadioTarget.New, "yandex:track:1", "Radio: One", false, listOf(dto("1")), "yandex:1") { true }!!
        m.appendFetched(radio.id, (2..7).map { dto("$it") })
        m.switchTo(radio.id, null)
        m.moveCursor(m.active.value!!.entries[5].entryId) // "6" plays: 1..5 are behind, 3 of them stay
        assertEquals((1..7).map { "$it" }, m.active.value!!.entries.map { it.ref.id })

        m.appendFetched(radio.id, listOf(dto("8")))
        assertEquals(listOf("3", "4", "5", "6", "7", "8"), m.active.value!!.entries.map { it.ref.id })
        assertEquals("6", m.active.value!!.cursorEntry!!.ref.id)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), store.entriesByQueue[radio.id]!!.map { it.position })

        m.setKeepHistory(radio.id, true)
        assertTrue(m.active.value!!.queue.keepHistory)
        assertEquals("the flag alone changes no entries", 6, m.active.value!!.size)
        m.moveCursor(m.active.value!!.entries[5].entryId)
        m.appendFetched(radio.id, listOf(dto("9")))
        assertEquals(listOf("3", "4", "5", "6", "7", "8", "9"), m.active.value!!.entries.map { it.ref.id })
    }

    @Test
    fun onlyARadioIsTrimmedOrGetsTheKeepFlag() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val wave = m.waveQueue("u1", "My Wave")
        m.appendFetched(wave.id, (1..6).map { dto("$it") })
        store.saveCursor(wave.id, store.entriesByQueue[wave.id]!![5].entryId, 0L)
        m.appendFetched(wave.id, listOf(dto("7")))
        assertEquals(7, store.entriesByQueue[wave.id]!!.size)
        m.setKeepHistory(wave.id, true)
        assertEquals(false, store.queuesById[wave.id]!!.keepHistory)
    }

    @Test
    fun loadIsReadOnly() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        val q = store.create(org.tegro.yamp.domain.queue.PlayQueue(0L, "Main", QueueKind.STATIC))
        store.setActiveQueueId(q.id)
        val writes = store.writes
        m.load()
        assertEquals(writes, store.writes)
        assertEquals(q.id, m.active.value?.queue?.id)
        assertTrue(m.loaded.value)
    }

    /** A queue is bound to an account at creation (D57); a copy keeps it. */
    @Test
    fun newQueuesAreBoundToTheGivenAccountAndCopiesKeepIt() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val active = m.play(listOf(dto("1")))
        assertEquals("yandex:1", active.queue.account)

        assertEquals("yandex:1", m.create("Road", owner.value).account)
        assertEquals("yandex:2", m.create("Rock", account = "yandex:2").account)
        assertEquals("yandex:1", m.startRadio(RadioTarget.New, "yandex:track:1", "Radio", false, emptyList(), "yandex:1") { true }?.account)
        assertEquals("yandex:1", m.duplicate(active.queue.id, "Copy")?.account)
    }
}
