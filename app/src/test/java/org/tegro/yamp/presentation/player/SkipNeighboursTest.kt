package org.tegro.yamp.presentation.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueuePolicy
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.domain.queue.TrackRef

/**
 * The covers beside the dragged one must be the tracks the engine goes to: each rule is [QueuePolicy.previous] /
 * [QueuePolicy.next] (the calls of `playPreviousTrack` / `playNextNow`), so the tests also compare with the policy.
 */
class SkipNeighboursTest {
    /** Entries 100.. in play order; [ids] are track ids (a repeated id is a track queued twice). */
    private fun entries(vararg ids: String) = ids.mapIndexed { i, id ->
        QueueEntry(entryId = 100L + i, queueId = 1L, position = i, originalPosition = i, ref = TrackRef.yandex(id), title = "T$id", artist = "A")
    }

    private fun near(
        entries: List<QueueEntry>, cursor: Int, kind: QueueKind = QueueKind.STATIC, repeat: RepeatMode = RepeatMode.OFF,
        isRadio: Boolean = false, skip: (Int) -> Boolean = { false }
    ) = skipNeighbours(entries, cursor, kind, repeat, isRadio, skip)

    private fun Neighbour.index() = (this as Neighbour.Track).index

    @Test
    fun inTheMiddleBothNeighboursAreTheEntriesAroundTheCursor() {
        val e = entries("a", "b", "c", "d")
        val n = near(e, 1)
        assertEquals(0, n.previous.index())
        assertEquals(2, n.next.index())
        assertEquals(e[0], (n.previous as Neighbour.Track).entry)
    }

    @Test
    fun theFirstEntryHasNoPreviousAndItNeverWraps() {
        val e = entries("a", "b", "c")
        for (repeat in RepeatMode.entries) {
            val n = near(e, 0, repeat = repeat)
            assertEquals("repeat $repeat", Neighbour.None, n.previous)
            assertEquals(1, n.next.index())
        }
    }

    @Test
    fun theLastEntryEndsWithRepeatOffAndWrapsToTheFirstWithRepeatAll() {
        val e = entries("a", "b", "c")
        assertEquals(Neighbour.None, near(e, 2, repeat = RepeatMode.OFF).next)
        assertEquals(0, near(e, 2, repeat = RepeatMode.ALL).next.index())
        assertEquals(1, near(e, 2, repeat = RepeatMode.ALL).previous.index())
    }

    @Test
    fun repeatOneMovesOnLikeAPress() {
        val e = entries("a", "b", "c")
        assertEquals(2, near(e, 1, repeat = RepeatMode.ONE).next.index())
        assertEquals("on the last entry a press wraps (the policy's manual ONE)", 0, near(e, 2, repeat = RepeatMode.ONE).next.index())
    }

    @Test
    fun aOneEntryQueueHasNeitherNeighbour() {
        val e = entries("a")
        for (repeat in RepeatMode.entries) assertEquals(Neighbours.NONE, near(e, 0, repeat = repeat))
    }

    @Test
    fun noCursorOrAnEmptyQueueHasNoNeighbours() {
        assertEquals(Neighbours.NONE, near(entries("a", "b"), -1))
        assertEquals(Neighbours.NONE, near(entries("a", "b"), 2))
        assertEquals(Neighbours.NONE, near(emptyList(), 0))
    }

    @Test
    fun afterAShuffleTheCursorEntryIsFirstSoThereIsNoPrevious() {
        val e = entries("a", "b", "c", "d", "e")
        val order = QueuePolicy.shuffled(e, cursorEntryId = e[2].entryId, random = kotlin.random.Random(1))
        val shuffled = order.map { id -> e.first { it.entryId == id } }
        assertEquals(e[2], shuffled[0])
        val n = near(shuffled, 0, repeat = RepeatMode.ALL)
        assertEquals(Neighbour.None, n.previous)
        assertEquals(shuffled[1], (n.next as Neighbour.Track).entry)
    }

    @Test
    fun aWaveOrRadioAtTheEndOfTheFetchedListShowsALoadingSlot() {
        val e = entries("a", "b", "c")
        for (kind in listOf(QueueKind.WAVE, QueueKind.RADIO)) {
            for (repeat in RepeatMode.entries) {
                assertEquals("$kind $repeat", Neighbour.Loading, near(e, 2, kind, repeat).next)
            }
            assertEquals("not at the end: the next entry", 2, near(e, 1, kind).next.index())
            assertEquals(1, near(e, 2, kind).previous.index())
        }
        assertEquals("a wave's first track: nothing before, more to come", Neighbours(Neighbour.None, Neighbour.Loading), near(entries("a"), 0, QueueKind.WAVE))
    }

    @Test
    fun explicitAndAbsentTracksArePassedOverOnTheWayLikeTheEngine() {
        val e = entries("a", "b", "c", "d", "e")
        val skip = { i: Int -> i == 1 || i == 3 }
        val n = near(e, 2, skip = skip)
        assertEquals("b is passed over", 0, n.previous.index())
        assertEquals("d is passed over", 4, n.next.index())
        assertEquals("the policy agrees", QueuePolicy.Advance.To(4), QueuePolicy.next(2, 5, QueueKind.STATIC, RepeatMode.OFF, manual = true, skip))
        assertEquals(0, QueuePolicy.previous(2, skip))
        // everything before is skipped: no previous (the swipe restarts, as the controller does)
        assertEquals(Neighbour.None, near(e, 2, skip = { it < 2 }).previous)
        // everything after is skipped, repeat off: the swipe has nothing to go to
        assertEquals(Neighbour.None, near(e, 2, skip = { it > 2 }).next)
        // repeat all wraps over the skipped ones to the first playable
        assertEquals(1, near(e, 4, repeat = RepeatMode.ALL, skip = { it == 0 }).next.index())
    }

    @Test
    fun whenEveryOtherEntryIsSkippedThereIsNoCoverToSlideIn() {
        val e = entries("a", "b", "c")
        // repeat all would come back to the cursor entry itself: not a carousel
        assertEquals(Neighbours.NONE, near(e, 1, repeat = RepeatMode.ALL, skip = { it != 1 }))
    }

    @Test
    fun aTrackQueuedTwiceIsLocatedByEntryNotByTrack() {
        // the same track "a" is entries 0, 2 and 4; the cursor is the SECOND one
        val e = entries("a", "b", "a", "c", "a")
        val n = near(e, 2)
        assertEquals(1, n.previous.index())
        assertEquals(3, n.next.index())
        // the cursor on the last copy: its previous is entry 3, not whatever precedes the first "a"
        val last = near(e, 4, repeat = RepeatMode.ALL)
        assertEquals(3, last.previous.index())
        assertEquals("wraps to the first entry, which is the same track but another entry", e[0], (last.next as Neighbour.Track).entry)
    }

    @Test
    fun anFmStationOrARadioTrackHasNoCarousel() {
        assertEquals(Neighbours.NONE, near(entries("a", "b", "c"), 1, isRadio = true))
    }

    // ---- the ActiveQueue wrapper and the cover prefetch ----

    private fun track(id: String, explicit: Boolean = false) = Track(
        ref = TrackRef.yandex(id), title = "T$id", artists = emptyList(), album = null, durationMs = 1L, cover = null, explicit = explicit
    )

    private fun active(ids: List<String>, cursor: Int, explicit: Set<String> = emptySet(), repeat: RepeatMode = RepeatMode.OFF) = ActiveQueue(
        queue = PlayQueue(id = 1L, name = "q", kind = QueueKind.STATIC, repeat = repeat),
        entries = entries(*ids.toTypedArray()),
        tracks = ids.map { track(it, it in explicit) },
        cursorIndex = cursor
    )

    @Test
    fun theExplicitSettingMakesTheActiveQueuePassExplicitTracksOver() {
        val q = active(listOf("a", "b", "c", "d"), cursor = 2, explicit = setOf("b", "d"))
        assertEquals(1, q.skipNeighbours(isRadio = false, skipExplicit = false).previous.index())
        assertEquals(0, q.skipNeighbours(isRadio = false, skipExplicit = true).previous.index())
        assertEquals(Neighbour.None, q.skipNeighbours(isRadio = false, skipExplicit = true).next)
    }

    @Test
    fun thePreviousCoverToPrefetchIsTheTrackBeforeTheCurrentOne() {
        val q = active(listOf("a", "b", "c"), cursor = 1)
        assertEquals("a", previousCoverTrack(q, q.cursorTrack, skipExplicit = false)?.ref?.id)
        assertNull("the first track has none", previousCoverTrack(active(listOf("a", "b"), 0), track("a"), false))
        assertNull("no queue", previousCoverTrack(null, track("b"), false))
        assertNull("nothing playing", previousCoverTrack(q, null, false))
        assertNull("the playing track is not the cursor (a station on air)", previousCoverTrack(q, track("zzz"), false))
        val explicitBefore = active(listOf("a", "b", "c"), cursor = 2, explicit = setOf("b"))
        assertEquals("explicit skipped: a", "a", previousCoverTrack(explicitBefore, explicitBefore.cursorTrack, skipExplicit = true)?.ref?.id)
        val radio = Track(ref = TrackRef.of("radio", "fm1"), title = "FM", artists = emptyList(), album = null, durationMs = null, cover = null, explicit = false)
        assertNull("a station has none", previousCoverTrack(active(listOf("a", "b"), 1), radio, false))
    }

    // ---- what PlayerHost hands the player: the slots with their tracks ----

    @Test
    fun theCoverSlotsCarryTheEntryAndItsTrackAndTheCentreKey() {
        val q = active(listOf("a", "b", "c"), cursor = 1)
        val n = q.coverNeighbours(isRadio = false, skipExplicit = false)
        assertEquals(101L, n.centre)
        assertEquals(CoverSlot.Entry(100L, q.tracks[0]), n.previous)
        assertEquals(CoverSlot.Entry(102L, q.tracks[2]), n.next)
    }

    @Test
    fun aTrackQueuedTwiceIsToldApartByItsEntryInTheCoverSlots() {
        val q = active(listOf("a", "b", "a"), cursor = 1)
        val n = q.coverNeighbours(isRadio = false, skipExplicit = false)
        assertEquals(100L, (n.previous as CoverSlot.Entry).entryId)
        assertEquals(102L, (n.next as CoverSlot.Entry).entryId)
        assertEquals(q.tracks[0], (n.previous as CoverSlot.Entry).track)
    }

    @Test
    fun theEndsAndAWaveAreNoneAndLoadingInTheCoverSlots() {
        val first = active(listOf("a", "b"), cursor = 0).coverNeighbours(isRadio = false, skipExplicit = false)
        assertEquals(CoverSlot.None, first.previous)
        val last = active(listOf("a", "b"), cursor = 1).coverNeighbours(isRadio = false, skipExplicit = false)
        assertEquals(CoverSlot.None, last.next)
        val wave = active(listOf("a", "b"), cursor = 1).let { it.copy(queue = it.queue.copy(kind = QueueKind.WAVE)) }
            .coverNeighbours(isRadio = false, skipExplicit = false)
        assertEquals(CoverSlot.Loading, wave.next)
        val wrap = active(listOf("a", "b"), cursor = 1, repeat = RepeatMode.ALL).coverNeighbours(isRadio = false, skipExplicit = false)
        assertEquals("a", (wrap.next as CoverSlot.Entry).track.ref.id)
    }

    @Test
    fun aStationHasNoCoverSlotsAtAll() {
        assertEquals(CoverNeighbours.NONE, active(listOf("a", "b", "c"), cursor = 1).coverNeighbours(isRadio = true, skipExplicit = false))
    }
}
