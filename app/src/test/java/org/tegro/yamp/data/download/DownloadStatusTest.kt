package org.tegro.yamp.data.download

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.Downloads
import kotlin.coroutines.EmptyCoroutineContext

/** The download banner's state (5c-1): what [downloadStatusOf] makes of the items, and how calmly [DownloadStatusModel] shows it. */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadStatusTest {
    private var next = 1L

    private fun item(
        total: Int, done: Int, pending: Int = total - done, failed: Int = 0, phase: ItemPhase = ItemPhase.IDLE,
        title: String = "", type: String = Downloads.ALBUM, likeHeld: Boolean = false, account: String = "jellyfin:srv1:u1"
    ) = ItemState(
        DownloadOriginEntity(next++, account, type, "ref$next", null, "Item", null, null, 0L),
        total, done, pending, failed, 0, phase, firstRunEnded = true, currentTitle = title, likeHeld = likeHeld
    )

    @Test
    fun nothingQueuedAndNothingFailedIsIdle() {
        assertEquals(DownloadStatus.Idle, downloadStatusOf(emptyList(), online = true, playing = false))
        assertEquals(DownloadStatus.Idle, downloadStatusOf(listOf(item(10, 10)), online = true, playing = true))
    }

    @Test
    fun aFileInProgressIsDownloadingWithTheCountsOfEveryActiveItemAndTheTitle() {
        val items = listOf(
            item(40, 12, phase = ItemPhase.RUNNING, title = "Night Drive"),
            item(10, 4, phase = ItemPhase.WAITING),
            item(8, 8) // finished: not part of the run's count
        )
        assertEquals(DownloadStatus.Downloading(16, 50, "Night Drive"), downloadStatusOf(items, online = true, playing = true))
    }

    @Test
    fun theLikesAreCountedWithTheItems() {
        val items = listOf(
            item(20, 5, phase = ItemPhase.RUNNING, title = "Song", type = Downloads.FAVOURITES),
            item(10, 0, phase = ItemPhase.WAITING)
        )
        assertEquals(DownloadStatus.Downloading(5, 30, "Song"), downloadStatusOf(items, online = true, playing = false))
    }

    @Test
    fun aSongTheLikesAlsoHoldIsNotCountedTwice() {
        val items = listOf(
            item(20, 5, phase = ItemPhase.RUNNING, title = "Song", type = Downloads.LIKES),
            item(1, 0, phase = ItemPhase.WAITING, type = Downloads.SONG, likeHeld = true)
        )
        assertEquals(DownloadStatus.Downloading(5, 20, "Song"), downloadStatusOf(items, online = true, playing = false))
    }

    @Test
    fun queuedWithNoFileInProgressWaitsForTheNetworkOffline() {
        val items = listOf(item(10, 3, phase = ItemPhase.WAITING))
        assertEquals(DownloadStatus.Waiting(WaitReason.NETWORK), downloadStatusOf(items, online = false, playing = false))
        assertEquals(DownloadStatus.Waiting(WaitReason.NETWORK), downloadStatusOf(items, online = false, playing = true))
    }

    @Test
    fun queuedWithNoFileInProgressWaitsForPlaybackWhileMusicPlays() {
        val items = listOf(item(10, 3, phase = ItemPhase.WAITING))
        assertEquals(DownloadStatus.Waiting(WaitReason.PLAYBACK), downloadStatusOf(items, online = true, playing = true))
    }

    @Test
    fun queuedAndOnlineWithNothingPlayingIsAboutToStart() {
        val items = listOf(item(10, 3, phase = ItemPhase.WAITING))
        assertEquals(DownloadStatus.Downloading(3, 10, ""), downloadStatusOf(items, online = true, playing = false))
    }

    @Test
    fun aRunThatEndedWithFailedSongsIsFailed() {
        val items = listOf(item(10, 8, pending = 0, failed = 2), item(5, 4, pending = 0, failed = 1), item(3, 3))
        assertEquals(DownloadStatus.Failed(3), downloadStatusOf(items, online = true, playing = false))
    }

    @Test
    fun queuedSongsComeBeforeAFailure() {
        val items = listOf(item(10, 7, pending = 2, failed = 1, phase = ItemPhase.WAITING))
        assertTrue(downloadStatusOf(items, online = true, playing = false) is DownloadStatus.Downloading)
    }

    @Test
    fun aFailureOfASongTheLikesHoldIsCountedOnce() {
        val items = listOf(
            item(20, 19, pending = 0, failed = 1, type = Downloads.LIKES),
            item(1, 0, pending = 0, failed = 1, type = Downloads.SONG, likeHeld = true)
        )
        assertEquals(DownloadStatus.Failed(1), downloadStatusOf(items, online = true, playing = false))
    }

    @Test
    fun onlyFetchingAndWaitingLightTheMusicTab() {
        assertTrue(DownloadStatus.Downloading(1, 2, "").lightsTab)
        assertTrue(DownloadStatus.Waiting(WaitReason.NETWORK).lightsTab)
        assertFalse(DownloadStatus.Failed(3).lightsTab)
        assertFalse(DownloadStatus.Idle.lightsTab)
    }

    @Test
    fun theFractionIsTheRunsProgress() {
        assertEquals(0.3f, DownloadStatus.Downloading(12, 40, "").fraction, 0.0001f)
        assertEquals(0f, DownloadStatus.Downloading(0, 0, "").fraction, 0f)
    }

    // --- the holder ---

    private class Inputs(items: List<ItemState> = emptyList()) {
        val items = MutableStateFlow(items)
        val online = MutableStateFlow(true)
        val playing = MutableStateFlow(false)
    }

    private fun kotlinx.coroutines.test.TestScope.model(inputs: Inputs) =
        DownloadStatusModel(backgroundScope, inputs.items, inputs.online, inputs.playing, sampleMs = 500, settleMs = 1_500, context = EmptyCoroutineContext)

    @Test
    fun aWaitThatLastsShorterThanTheSettleTimeNeverShows() = runTest {
        val inputs = Inputs(listOf(item(10, 3, phase = ItemPhase.RUNNING, title = "A")))
        val model = model(inputs)
        runCurrent()
        assertTrue(model.status.value is DownloadStatus.Downloading)
        // The gap between two files while music plays: for a moment nothing is in progress
        inputs.playing.value = true
        inputs.items.value = listOf(item(10, 4, phase = ItemPhase.WAITING))
        advanceTimeBy(1_000)
        assertTrue("still downloading", model.status.value is DownloadStatus.Downloading)
        inputs.items.value = listOf(item(10, 4, phase = ItemPhase.RUNNING, title = "B"))
        advanceTimeBy(3_000)
        assertEquals(DownloadStatus.Downloading(4, 10, "B"), model.status.value)
    }

    @Test
    fun aWaitThatLastsShowsAfterTheSettleTimeAndTheDotStaysLit() = runTest {
        val inputs = Inputs(listOf(item(10, 3, phase = ItemPhase.WAITING)))
        inputs.online.value = false
        val model = model(inputs)
        advanceTimeBy(2_000)
        assertEquals(DownloadStatus.Waiting(WaitReason.NETWORK), model.status.value)
        assertTrue(model.lightsTab.value)
    }

    @Test
    fun progressChangesComeAtMostTwiceASecond() = runTest {
        val inputs = Inputs(listOf(item(100, 0, phase = ItemPhase.RUNNING, title = "t")))
        val model = model(inputs)
        runCurrent()
        val seen = mutableListOf<DownloadStatus>()
        backgroundScope.launch { model.status.collect { seen += it } }
        runCurrent()
        repeat(20) { n ->
            inputs.items.value = listOf(item(100, n + 1, phase = ItemPhase.RUNNING, title = "t"))
            advanceTimeBy(100)
        }
        advanceTimeBy(1_000)
        // 2 s of changes every 100 ms: no more than one value per 500 ms got through (the start value, ~4 of the run, the last)
        assertTrue(seen.toString(), seen.size <= 7)
        assertEquals(DownloadStatus.Downloading(20, 100, "t"), model.status.value)
    }

    @Test
    fun aDismissedFailureStaysGoneUntilTheNextRun() = runTest {
        val failed = listOf(item(10, 8, pending = 0, failed = 2))
        val inputs = Inputs(failed)
        val model = model(inputs)
        advanceTimeBy(1_000)
        assertEquals(DownloadStatus.Failed(2), model.status.value)
        model.dismissFailed()
        advanceTimeBy(1_000)
        assertEquals(DownloadStatus.Idle, model.status.value)
        // The retry runs, then fails again: the banner is back
        inputs.items.value = listOf(item(10, 8, phase = ItemPhase.RUNNING, title = "x"))
        advanceTimeBy(1_000)
        assertTrue(model.status.value is DownloadStatus.Downloading)
        inputs.items.value = failed
        advanceTimeBy(1_000)
        assertEquals(DownloadStatus.Failed(2), model.status.value)
    }
}
