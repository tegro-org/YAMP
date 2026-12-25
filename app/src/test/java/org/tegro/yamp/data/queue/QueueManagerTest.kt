package org.tegro.yamp.data.queue

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import org.tegro.yamp.di.DispatcherProvider
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.RadioTarget
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.data.provider.yandex.queue.QueueTrackBridgeApi

/** The manager owns the active queue and writes every change through before returning (E3, E5). */
@OptIn(ExperimentalCoroutinesApi::class)
class QueueManagerTest {
    private val store = FakeQueueStore()
    private val remembered = mutableListOf<Track>()
    private val bridge = object : QueueTrackBridgeApi {
        override suspend fun remember(tracks: List<Track>) { remembered += tracks }
        override suspend fun recall(entries: List<QueueEntry>): List<Track> = entries.map { e -> dto(e.ref.id, e.title) }
    }

    private fun dto(id: String, title: String = "Track $id"): Track =
        TrackDetailsDto(id = JsonPrimitive(id), title = title, artists = listOf(ArtistDto(name = "Band"))).toTrack()

    private fun manager(dispatcher: kotlinx.coroutines.CoroutineDispatcher): QueueManager {
        val dispatchers = object : DispatcherProvider {
            override val main get() = dispatcher
            override val io get() = dispatcher
            override val default get() = dispatcher
        }
        return QueueManager(store, bridge, CoroutineScope(SupervisorJob() + dispatcher), dispatchers)
    }

    @Test
    fun playingAListReplacesTheActiveQueueAndCreatesItWhenThereIsNone() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        assertNull(m.active.value)
        val active = m.replaceActive(listOf(dto("1"), dto("2"), dto("1")), origin = "Album · X", startRef = TrackRef.yandex("2"), nameIfNew = "Main")
        assertEquals("Main", active.queue.name)
        assertEquals(3, active.size)
        assertEquals("the cursor is on the chosen track", 1, active.cursorIndex)
        assertEquals("duplicates are two entries", 3, active.entries.map { it.entryId }.distinct().size)
        assertEquals(listOf("1", "2", "1"), active.tracks.map { it.ref.id })
        assertTrue("the DTOs were remembered for playback", remembered.size == 3)
        assertEquals(active.queue.id, store.queuesById.keys.single())
    }

    /** "Old" is active on track 2; "Other" holds track 9 and is not. */
    private suspend fun twoQueues(m: QueueManager): Pair<Long, Long> {
        m.load()
        val old = m.replaceActive(listOf(dto("1"), dto("2")), null, TrackRef.yandex("2"), "Old").queue.id
        val other = m.create("Other").id
        m.appendTo(other, listOf(dto("9")))
        return old to other
    }

    @Test
    fun aFailureBetweenTheSwitchAndTheReplaceLeavesTheOldQueue() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        val (old, other) = twoQueues(m)
        val before = m.active.value
        store.failReplace = true

        val failed = runCatching {
            m.startList(other, listOf(dto("3")), null, null, newName = "Main", account = null, leftPositionMs = 5_000L, shuffled = false, keepsCarMark = false)
        }

        assertTrue(failed.isFailure)
        assertEquals(before, m.active.value)
        assertEquals(old, store.activeQueueId().first())
        assertEquals(listOf("9"), store.entries(other).map { it.ref.id })
        assertEquals("the left queue's position is part of the change", 0L, store.queuesById.getValue(old).positionMs)

        store.failReplace = true
        assertTrue(runCatching { m.startList(null, listOf(dto("3")), null, null, "New", null, null, false, false) }.isFailure)
        assertEquals("no queue is left behind", setOf(old, other), store.queuesById.keys)
    }

    @Test
    fun startingAListShowsOnlyTheFinalState() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        val (old, other) = twoQueues(m)
        val shown = mutableListOf<Pair<Long?, List<String>>>()
        val active = mutableListOf<Long?>()
        val watch = UnconfinedTestDispatcher(testScheduler)
        backgroundScope.launch(watch) { m.active.collect { q -> shown += q?.queue?.id to q?.entries.orEmpty().map { it.ref.id } } }
        backgroundScope.launch(watch) { store.activeQueueId().collect { active += it } }

        val started = m.startList(other, listOf(dto("3"), dto("4")), "album", TrackRef.yandex("4"), "Main", null, leftPositionMs = 5_000L, shuffled = false, keepsCarMark = false)

        assertEquals(1, started.cursorIndex)
        assertEquals(listOf(old to listOf("1", "2"), other to listOf("3", "4")), shown)
        assertEquals(listOf<Long?>(old, other), active)
        assertEquals(5_000L, store.queuesById.getValue(old).positionMs)

        val made = m.startList(null, listOf(dto("5")), null, null, "Made", "yandex:7", leftPositionMs = null, shuffled = false, keepsCarMark = false)
        assertEquals("Made", made.queue.name)
        assertEquals("yandex:7", made.queue.account)
        assertEquals(3, store.queuesById.size)
    }

    @Test
    fun removeRefusesTheCursorEntryButRemoveTakingCursorMovesTheCursorOrEmptiesTheQueue() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.replaceActive(listOf(dto("1"), dto("2"), dto("3")), null, TrackRef.yandex("3"), "Main")
        val last = a.entries[2].entryId

        m.remove(last)
        assertEquals("the guarded remove leaves the playing entry", 3, m.active.value!!.size)

        m.removeTakingCursor(last, a.entries[1].entryId)
        assertEquals(listOf("1", "2"), m.active.value!!.entries.map { it.ref.id })
        assertEquals("the cursor is on the new last entry, from its start", 1, m.active.value!!.cursorIndex)
        assertEquals(a.entries[1].entryId, store.queuesById[a.queue.id]!!.cursorEntryId)
        assertEquals(listOf(0, 1), m.active.value!!.entries.map { it.position })

        m.removeTakingCursor(a.entries[0].entryId, null) // not the cursor's: the cursor stays
        assertEquals(a.entries[1].entryId, m.active.value!!.cursorEntry?.entryId)
        m.removeTakingCursor(a.entries[1].entryId, null)
        assertEquals("an emptied queue stays the active one, with no cursor", a.queue.id, m.active.value!!.queue.id)
        assertEquals(0, m.active.value!!.size)
        assertNull(m.active.value!!.cursorEntry)
        assertNull(store.queuesById[a.queue.id]!!.cursorEntryId)
        m.removeTakingCursor(a.entries[1].entryId, null) // gone already: nothing happens
    }

    @Test
    fun theCursorMovesByEntryIdNotByTrackId() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.replaceActive(listOf(dto("1"), dto("2"), dto("1")), null, null, "Main")
        m.moveCursor(a.entries[2].entryId, positionMs = 5_000L)
        assertEquals(2, m.active.value!!.cursorIndex)
        assertEquals(a.entries[2].entryId, store.queuesById[a.queue.id]!!.cursorEntryId)
        assertEquals(5_000L, store.queuesById[a.queue.id]!!.positionMs)
    }

    @Test
    fun everyMutationIsWrittenBeforeItReturns() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.replaceActive(listOf(dto("1"), dto("2")), null, null, "Main")
        val before = store.writes
        m.insertAfterCursor(listOf(dto("9")))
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
        val a = m.replaceActive(listOf(dto("1"), dto("2")), null, null, "Main")
        m.remove(a.entries[0].entryId)
        assertEquals(2, m.active.value!!.size)
    }

    @Test
    fun switchingSavesThePositionAndLoadsTheTargetAtItsCursor() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val main = m.replaceActive(listOf(dto("1"), dto("2")), null, null, "Main")
        val family = m.create("With family")
        m.appendTo(family.id, listOf(dto("7"), dto("8")))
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
    fun deletingTheActiveQueueActivatesTheNextOne() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val main = m.replaceActive(listOf(dto("1")), null, null, "Main")
        val second = m.create("Second")
        m.delete(main.queue.id)
        assertEquals(second.id, m.active.value?.queue?.id)
        m.delete(second.id)
        assertNull(m.active.value)
    }

    @Test
    fun shuffleKeepsTheCursorFirstAndUnshuffleRestoresTheOrder() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val a = m.replaceActive((1..6).map { dto("$it") }, null, null, "Main")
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
        m.replaceActive(listOf(dto("1")), null, null, "Main")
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

    @Test
    fun anOfflineMixIsNotAnAccountsDefaultQueue() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val account = "jellyfin:srv1/u1"
        val mix = m.create("Offline mix", account = account)
        m.switchTo(mix.id, null)
        m.replaceActive(listOf(dto("1")), org.tegro.yamp.data.player.PlaybackController.OFFLINE_MIX_ORIGIN, null, "x", account)

        assertEquals("Home Media", m.defaultQueue(account, "Home Media").name)
    }

    // ---- radios (docs/phase-2-radio.md §3)

    @Test
    fun startingARadioCreatesAQueueWithTheSeedTrackFirstOrReseedsAnExistingOne() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val radio = m.startRadio(RadioTarget.New, seed = "yandex:track:1", name = "Radio: One", keepHistory = false, first = listOf(dto("1")))
        assertEquals(QueueKind.RADIO, radio.kind)
        assertEquals("yandex:track:1", radio.seed)
        assertEquals(listOf("1"), store.entriesByQueue[radio.id]!!.map { it.ref.id })
        assertEquals("the cursor is on the seed track", store.entriesByQueue[radio.id]!![0].entryId, radio.cursorEntryId)
        m.appendFetched(radio.id, listOf(dto("2"), dto("3")))

        val reseeded = m.startRadio(RadioTarget.Replace(radio.id), seed = "yandex:artist:7", name = "Radio: Band", keepHistory = true, first = emptyList())
        assertEquals(radio.id, reseeded.id)
        assertEquals("Radio: Band", reseeded.name)
        assertEquals("yandex:artist:7", reseeded.seed)
        assertTrue(reseeded.keepHistory)
        assertEquals("the old tracks are gone", emptyList<String>(), store.entriesByQueue[radio.id]!!.map { it.ref.id })
        assertNull("an empty radio has no cursor until its first batch", reseeded.cursorEntryId)
        assertEquals(1, store.queuesById.size)
    }

    @Test
    fun aRadioWithoutKeepDropsItsPlayedHeadAtARefillAndWithKeepRetainsIt() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val radio = m.startRadio(RadioTarget.New, "yandex:track:1", "Radio: One", keepHistory = false, first = listOf(dto("1")))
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

    /** A queue is bound to an account at creation (D57): the given one, else the active queue's; a copy keeps it. */
    @Test
    fun newQueuesAreBoundToTheGivenOrTheActiveQueuesAccount() = runTest {
        val m = manager(StandardTestDispatcher(testScheduler))
        m.load()
        val active = m.replaceActive(listOf(dto("1")), null, null, "Main", accountIfNew = "yandex:1")
        assertEquals("yandex:1", active.queue.account)

        assertEquals("yandex:1", m.create("Road").account)
        assertEquals("yandex:2", m.create("Rock", account = "yandex:2").account)
        assertEquals("yandex:1", m.startRadio(RadioTarget.New, "yandex:track:1", "Radio", false, emptyList()).account)
        assertEquals("yandex:1", m.duplicate(active.queue.id, "Copy")?.account)
    }
}
