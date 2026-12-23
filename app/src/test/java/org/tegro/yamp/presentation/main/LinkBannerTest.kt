package org.tegro.yamp.presentation.main

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.data.player.LinkProblem
import org.tegro.yamp.data.player.PlayingItem
import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.TrackRef
import kotlin.coroutines.EmptyCoroutineContext

/** The «no network» banner (docs/link-banner-offline-aware.md): when it shows, which text, and the ✕. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkBannerTest {
    private fun track(ref: TrackRef) = Track(ref, "T ${ref.id}", emptyList(), album = null, durationMs = null, cover = null, explicit = false)
    private fun yandex(id: String) = track(TrackRef.yandex(id))
    private val local = track(TrackRef.of("local", "file1"))

    private val noNetwork = LinkProblem(network = false)
    private val serverSilent = LinkProblem(network = true)
    private val now = BannerStamp(queueId = 1L, epoch = 1)

    private fun state(
        problem: LinkProblem? = noNetwork, current: Track? = yandex("a"), next: Track? = yandex("b"),
        offline: Set<String> = emptySet(), dismissed: BannerStamp? = null, at: BannerStamp = now
    ) = linkBannerState(problem, current, next, { it.ref.id in offline }, dismissed, at)

    // --- the rule ---

    @Test
    fun noProblemIsNoBanner() {
        assertEquals(LinkBannerState.Hidden, state(problem = null))
        assertEquals(LinkBannerState.Hidden, state(current = null))
    }

    @Test
    fun thePlayingAndTheNextOfflineMeansNoBannerWhateverTheLink() {
        assertEquals(LinkBannerState.Hidden, state(offline = setOf("a", "b")))
        assertEquals(LinkBannerState.Hidden, state(problem = serverSilent, offline = setOf("a", "b")))
    }

    @Test
    fun theNextTrackMissingSaysSo() {
        assertEquals(LinkBannerState.NextTrack, state(offline = setOf("a")))
    }

    @Test
    fun thePlayingTrackMissingSaysSoWhetherOrNotTheNextIsThere() {
        assertEquals(LinkBannerState.ThisTrack, state(offline = setOf("b")))
        assertEquals(LinkBannerState.ThisTrack, state(offline = emptySet()))
    }

    @Test
    fun withNoNextTrackOnlyThePlayingOneCounts() {
        assertEquals(LinkBannerState.Hidden, state(next = null, offline = setOf("a")))
        assertEquals(LinkBannerState.ThisTrack, state(next = null, offline = emptySet()))
    }

    @Test
    fun theServerVariantKeepsItsTextWhenSomethingIsMissing() {
        assertEquals(LinkBannerState.Server, state(problem = serverSilent, offline = setOf("a")))
        assertEquals(LinkBannerState.Server, state(problem = serverSilent, offline = emptySet()))
    }

    @Test
    fun thisDeviceNeverShowsIt() {
        assertEquals(LinkBannerState.Hidden, state(current = local, next = yandex("b"), offline = emptySet()))
    }

    @Test
    fun theCrossOnlyHidesItForTheStampItWasMadeIn() {
        val closed = now
        assertEquals(LinkBannerState.Hidden, state(dismissed = closed))
        assertEquals(LinkBannerState.ThisTrack, state(dismissed = closed, at = now.copy(queueId = 2L)))
        assertEquals(LinkBannerState.ThisTrack, state(dismissed = closed, at = now.copy(epoch = 2)))
    }

    // --- the next track of a queue ---

    private fun queue(size: Int, cursor: Int, kind: QueueKind = QueueKind.STATIC, repeat: RepeatMode = RepeatMode.ALL, id: Long = 1L): ActiveQueue {
        val tracks = (0 until size).map { yandex("t$it") }
        return ActiveQueue(
            PlayQueue(id, "Q", kind, repeat = repeat, account = "yandex:1"),
            tracks.mapIndexed { i, t -> QueueEntry(100L + i, id, i, i, t.ref, t.title, "A") }, tracks, cursor
        )
    }

    @Test
    fun theNextTrackIsTheOneAfterTheCursorAndWrapsOnRepeat() {
        assertEquals("t3", nextTrackOf(queue(5, 2))?.ref?.id)
        assertEquals("t0", nextTrackOf(queue(5, 4))?.ref?.id)
    }

    @Test
    fun noNextTrackAtTheEndWithoutRepeatOrWhereTheSourceHasMoreToGive() {
        assertNull(nextTrackOf(queue(5, 4, repeat = RepeatMode.OFF)))
        assertNull(nextTrackOf(queue(5, 4, kind = QueueKind.WAVE)))
        assertNull(nextTrackOf(queue(5, -1)))
        assertNull(nextTrackOf(null))
    }

    // --- the holder ---

    private class Inputs {
        val problem = MutableStateFlow<LinkProblem?>(LinkProblem(network = false))
        val current = MutableStateFlow<PlayingItem?>(null)
        val queue = MutableStateFlow<ActiveQueue?>(null)
        val network = MutableStateFlow(false)
        val offline = MutableStateFlow<Set<String>>(emptySet())
        val moved = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    }

    private fun kotlinx.coroutines.test.TestScope.model(inputs: Inputs) = LinkBannerModel(
        backgroundScope, inputs.problem, inputs.current, inputs.queue, inputs.network, { track, _ -> track.ref.id in inputs.offline.value }, inputs.moved,
        EmptyCoroutineContext
    )

    private fun Inputs.play(queue: ActiveQueue) {
        this.queue.value = queue
        current.value = PlayingItem(queue.cursorTrack!!, AccountId(queue.queue.account!!), queue.queue.id, queue.cursorEntry!!.entryId)
    }

    @Test
    fun identicalTracksUseThePlayingOwnerAndAnOldDismissCannotHideANewQueue() = runTest {
        val inputs = Inputs()
        val requested = mutableListOf<Pair<String, AccountId?>>()
        val model = LinkBannerModel(
            backgroundScope, inputs.problem, inputs.current, inputs.queue, inputs.network,
            { t, owner -> requested += t.ref.id to owner; owner == AccountId.yandex("2") && t.ref.id == "t0" },
            inputs.moved, EmptyCoroutineContext
        )
        inputs.play(queue(2, 0))
        runCurrent()
        val first = model.snapshot.value
        val second = queue(2, 0, id = 2).let { it.copy(queue = it.queue.copy(account = "yandex:2")) }
        inputs.queue.value = second
        runCurrent()
        assertEquals(LinkBannerState.Hidden, model.state.value)
        requested.clear()
        inputs.play(second)
        runCurrent()
        model.dismiss(first)
        runCurrent()
        assertEquals(LinkBannerState.NextTrack, model.state.value)
        assertEquals(listOf("t0", "t1").map { it to AccountId.yandex("2") }, requested)
    }

    @Test
    fun theBannerFollowsTheQueueAndWhatIsOnTheDevice() = runTest {
        val inputs = Inputs()
        val model = model(inputs)
        inputs.play(queue(5, 1))
        runCurrent()
        assertEquals(LinkBannerState.ThisTrack, model.state.value)
        inputs.offline.value = setOf("t1")
        inputs.moved.tryEmit(Unit)
        runCurrent()
        assertEquals(LinkBannerState.NextTrack, model.state.value)
        inputs.offline.value = setOf("t1", "t2")
        inputs.moved.tryEmit(Unit)
        runCurrent()
        assertEquals(LinkBannerState.Hidden, model.state.value)
        // The cursor moves on within the queue: the playing track is now one that is not on the device, then the gap itself
        inputs.play(queue(5, 2))
        runCurrent()
        assertEquals(LinkBannerState.NextTrack, model.state.value)
        inputs.play(queue(5, 3))
        runCurrent()
        assertEquals(LinkBannerState.ThisTrack, model.state.value)
    }

    @Test
    fun theCrossHidesItAndItStaysHiddenOnItsOwn() = runTest {
        val inputs = Inputs()
        val model = model(inputs)
        inputs.play(queue(5, 1))
        runCurrent()
        model.dismiss(model.snapshot.value)
        runCurrent()
        assertEquals(LinkBannerState.Hidden, model.state.value)
        // The cursor moves, the problem comes and goes with the same queue and the same network: still closed
        inputs.play(queue(5, 2))
        inputs.problem.value = null
        runCurrent()
        inputs.problem.value = LinkProblem(network = false)
        runCurrent()
        assertEquals(LinkBannerState.Hidden, model.state.value)
    }

    @Test
    fun anotherQueueBringsItBackAndTheOldQueueDoesNotKeepTheCross() = runTest {
        val inputs = Inputs()
        val model = model(inputs)
        inputs.play(queue(5, 1, id = 1L))
        runCurrent()
        model.dismiss(model.snapshot.value)
        runCurrent()
        inputs.play(queue(5, 1, id = 2L))
        runCurrent()
        assertEquals(LinkBannerState.ThisTrack, model.state.value)
        inputs.play(queue(5, 1, id = 1L))
        runCurrent()
        assertEquals("the cross of the first visit is spent", LinkBannerState.ThisTrack, model.state.value)
    }

    @Test
    fun aNetworkChangeBringsItBack() = runTest {
        val inputs = Inputs()
        val model = model(inputs)
        inputs.play(queue(5, 1))
        runCurrent()
        model.dismiss(model.snapshot.value)
        runCurrent()
        assertEquals(LinkBannerState.Hidden, model.state.value)
        // The network appears and goes again: a new offline episode
        inputs.network.value = true
        runCurrent()
        inputs.network.value = false
        runCurrent()
        assertEquals(LinkBannerState.ThisTrack, model.state.value)
    }

    @Test
    fun anFmStationUsesItsOwnNetworkStateWithoutAQueueEntry() = runTest {
        val inputs = Inputs()
        inputs.queue.value = queue(2, 0)
        inputs.current.value = PlayingItem(track(TrackRef.of("radio", "station")), null, null, null)
        val banner = model(inputs)
        runCurrent()
        assertEquals(LinkBannerState.ThisTrack, banner.state.value)
        assertEquals(inputs.current.value, banner.snapshot.value.item)
    }

}
