package org.tegro.yamp.presentation.player

import org.tegro.yamp.data.queue.ActiveQueue
import org.tegro.yamp.domain.media.Track as MediaTrack
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueuePolicy
import org.tegro.yamp.domain.queue.RepeatMode
import org.tegro.yamp.presentation.common.isRadio

/** What sits beside the cover while it is dragged: the track a swipe would go to (Phase 11-a, C). */
sealed interface Neighbour {
    /** Nothing to go to: the swipe does nothing (or, to the right on the first entry, restarts the track). */
    data object None : Neighbour

    /** The entry at [index] of the play order. Located by position, never by track id: a track may be queued twice. */
    data class Track(val index: Int, val entry: QueueEntry) : Neighbour

    /** A wave or radio at the end of its fetched list: the engine fetches more; the slot shows a placeholder. */
    data object Loading : Neighbour
}

data class Neighbours(val previous: Neighbour, val next: Neighbour) {
    companion object {
        val NONE = Neighbours(Neighbour.None, Neighbour.None)
    }
}

/**
 * The neighbours of the cursor entry, exactly as the engine would move (Next and the swipe right call the same rules),
 * so the cover that slides in is the track that plays:
 *  - previous: [QueuePolicy.previous] — never wraps; after a shuffle the cursor entry is first, so none.
 *  - next: [QueuePolicy.next] with `manual = true` (a press, so repeat ONE moves on): repeat OFF on the last entry is
 *    [Neighbour.None]; repeat ALL wraps to the first playable entry; a wave or radio at the end of its fetched list
 *    ([QueuePolicy.Advance.FetchMore]) is [Neighbour.Loading].
 *  - [skip] marks the entries the engine passes over on the way (the explicit-skip setting, a track on an absent
 *    volume; `PlaybackController.skippedOnTheWay`), by index into [entries].
 *  - A one-entry queue has none, and neither has a next that is the cursor entry itself (every other entry skipped):
 *    sliding the same cover in is no carousel. A live FM station / radio-station track ([isRadio]) has none either.
 *  - No cursor ([cursorIndex] outside [entries]): none (Next would start the first entry; there is no cover to drag).
 */
fun skipNeighbours(
    entries: List<QueueEntry>,
    cursorIndex: Int,
    kind: QueueKind,
    repeat: RepeatMode,
    isRadio: Boolean,
    skip: (Int) -> Boolean = { false }
): Neighbours {
    if (isRadio || cursorIndex !in entries.indices) return Neighbours.NONE
    val previous = QueuePolicy.previous(cursorIndex, skip)
        ?.let { Neighbour.Track(it, entries[it]) } ?: Neighbour.None
    val next = when (val advance = QueuePolicy.next(cursorIndex, entries.size, kind, repeat, manual = true, skip)) {
        is QueuePolicy.Advance.To ->
            if (advance.index == cursorIndex) Neighbour.None else Neighbour.Track(advance.index, entries[advance.index])
        QueuePolicy.Advance.FetchMore -> Neighbour.Loading
        QueuePolicy.Advance.End -> Neighbour.None
    }
    return Neighbours(previous, next)
}

/** [skipNeighbours] of an [ActiveQueue]; [skipExplicit] is the user's setting, applied as the engine does. */
fun ActiveQueue.skipNeighbours(isRadio: Boolean, skipExplicit: Boolean): Neighbours = skipNeighbours(
    entries, cursorIndex, queue.kind, queue.repeat, isRadio
) { skipExplicit && tracks[it].explicit }

/**
 * The track before the playing one, for the cover prefetch (the next ones come from the queue as shown); null when
 * [current] is not the active queue's cursor track, or when there is no previous. Only the explicit-skip rule is
 * applied: a track on an absent volume is not known here (the engine's check is private to the controller), so its
 * cover is fetched rather than the one the engine would go back to; a missed prefetch only costs a late cover.
 */
fun previousCoverTrack(active: ActiveQueue?, current: MediaTrack?, skipExplicit: Boolean): MediaTrack? {
    if (active == null || current == null || current.isRadio) return null
    if (active.cursorTrack?.ref != current.ref) return null
    val previous = active.skipNeighbours(isRadio = false, skipExplicit = skipExplicit).previous
    return (previous as? Neighbour.Track)?.let { active.tracks[it.index] }
}

/** One slot beside the cover as the swipe draws it (Phase 11-a, C): the [Neighbour] with its track resolved. */
sealed interface CoverSlot {
    /** Nothing to go to. */
    data object None : CoverSlot

    /** A wave at the end of its fetched list: a placeholder card. */
    data object Loading : CoverSlot

    /** The entry [entryId] (never the track id: a track may be queued twice) and its [track], for the cover. */
    data class Entry(val entryId: Long, val track: MediaTrack) : CoverSlot
}

/**
 * What `PlayerHost` hands the player for the swipe: the cursor entry ([centre], the key the swipe's rebase compares)
 * and the two slots next to it. [NONE]: no active queue shown, a station, FM.
 */
data class CoverNeighbours(val centre: Long?, val previous: CoverSlot, val next: CoverSlot) {
    companion object {
        val NONE = CoverNeighbours(null, CoverSlot.None, CoverSlot.None)
    }
}

/** [skipNeighbours] of an [ActiveQueue] with the tracks the covers are drawn from, and the cursor entry's id. */
fun ActiveQueue.coverNeighbours(isRadio: Boolean, skipExplicit: Boolean): CoverNeighbours {
    if (isRadio) return CoverNeighbours.NONE
    val found = skipNeighbours(isRadio = false, skipExplicit = skipExplicit)
    fun slot(n: Neighbour): CoverSlot = when (n) {
        Neighbour.None -> CoverSlot.None
        Neighbour.Loading -> CoverSlot.Loading
        is Neighbour.Track -> CoverSlot.Entry(n.entry.entryId, tracks[n.index])
    }
    return CoverNeighbours(cursorEntry?.entryId, slot(found.previous), slot(found.next))
}
