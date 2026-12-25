package org.tegro.yamp.data.player

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueueSummary
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.fitsQueueOf

/** One account's part of what was asked to play: the list as the screen shows it. */
data class StartList(val account: AccountId, val tracks: List<Track>)

/**
 * What a screen asked to play (docs/ask-before-playing.md, D125): one [song] tapped in a shown list, or a whole list by
 * Play / Shuffle. Several [lists] only for search results of several accounts (§3b); a song has one.
 */
class StartRequest private constructor(
    val lists: List<StartList>,
    val song: Track?,
    val shuffle: Boolean,
    /** Labels the queue's music when the queue takes the list in place of its own. */
    val source: PlaylistSource,
    /** The name a new queue takes from a list (album, playlist, folder); null: the default queue name. */
    val name: String?
) {
    /** What goes into a queue from [list]: the tapped song alone, or the whole list in the order shown. */
    fun addedFrom(list: StartList): List<Track> = song?.let(::listOf) ?: list.tracks

    companion object {
        /** A tap on [song] in [shown]: it concerns that song only. */
        fun song(account: AccountId, shown: List<Track>, song: Track, source: PlaylistSource) =
            StartRequest(listOf(StartList(account, shown)), song, shuffle = false, source = source, name = null)

        /** A Play or Shuffle button: the whole list; [lists] has one entry per account, the first shown first. */
        fun list(lists: List<StartList>, shuffle: Boolean, source: PlaylistSource, name: String?) =
            StartRequest(lists, song = null, shuffle = shuffle, source = source, name = name)
    }
}

/** A queue offered to play in. */
data class StartTarget(val queueId: Long, val name: String, val size: Int)

/** Why the current queue cannot take the music: the sheet says it. */
enum class StartWhy { STATION, WAVE, RADIO, MIX, OTHER_MUSIC, BLOCKED }

/** The rows of the sheet for one account. */
sealed interface StartAnswer {
    /** No queue question: a single "Play". */
    data object Play : StartAnswer
    /** The current queue can take it: Play now, or Replace it. */
    data class Here(val queue: StartTarget) : StartAnswer
    /** It cannot: Play in one of the account's own [queues], or a new queue. */
    data class Elsewhere(val queues: List<StartTarget>, val why: StartWhy) : StartAnswer
}

data class StartOption(val account: AccountId, val count: Int, val answer: StartAnswer)

/** The open question; [options] has more than one entry only for search results of several accounts. */
data class StartQuestion(val request: StartRequest, val options: List<StartOption>, val chosen: AccountId) {
    val option: StartOption get() = options.first { it.account == chosen }

    /** No account needs a queue question: the sheet shows the accounts alone. */
    val accountsOnly: Boolean get() = options.all { it.answer == StartAnswer.Play }
}

sealed interface StartChoice {
    data object Play : StartChoice
    data object PlayNow : StartChoice
    data object Replace : StartChoice
    data class PlayIn(val queueId: Long) : StartChoice
    data object NewQueue : StartChoice
}

/** What the rules of §3 answer for one account's list. Pure; unit-tested. */
internal object StartPlan {

    sealed interface Plan {
        /** The current queue already is the shown list: only the cursor moves. */
        data class Jump(val entryId: Long) : Plan
        /** The same list and Shuffle: its play order is shuffled again, nothing is added or removed. */
        data class Reshuffle(val queueId: Long) : Plan
        /** No question: [queueId] (an empty queue) takes the music; null: a new queue. */
        data class Start(val queueId: Long?) : Plan
        data class Ask(val answer: StartAnswer) : Plan
        /** No account may play it. */
        data object Refused : Plan
    }

    data class Current(val queue: PlayQueue, val entries: List<QueueEntry>)

    data class State(
        val current: Current?,
        /** Every queue in the switcher's order. */
        val queues: List<QueueSummary>,
        val stationOnAir: Boolean,
        /** Signed in and no "Sign in again": the account's own lists may be used. */
        val usable: (AccountId) -> Boolean,
        /** The destination gate: [usable] and Plus. Null is a queue of no account. */
        val mayPlay: (AccountId?) -> Boolean
    )

    /**
     * [shown]: the list on screen, all of [source]; [song]: the tapped one, or null for Play / Shuffle ([shuffle]).
     */
    fun of(source: AccountId, shown: List<TrackRef>, song: TrackRef?, shuffle: Boolean, state: State): Plan {
        if (shown.isEmpty() || !state.usable(source)) return Plan.Refused
        val added = song?.let(::listOf) ?: shown
        val current = state.current
        if (current != null) alreadyThere(source, shown, song, shuffle, current, state)?.let { return it }

        val takes = current != null && canTake(source, added, current.queue, state)
        if (current == null || current.entries.isEmpty()) {
            if (takes) return Plan.Start(current?.queue?.id)
            if (!state.mayPlay(source)) return Plan.Refused
            val empty = state.queues.firstOrNull { it.size == 0 && it.queue.account == source.value && isOrdinaryQueue(it.queue) }
            return Plan.Start(empty?.queue?.id)
        }
        val here = StartTarget(current.queue.id, current.queue.name, current.entries.size)
        if (takes) return Plan.Ask(StartAnswer.Here(here))
        if (!state.mayPlay(source)) return Plan.Refused
        val own = state.queues.filter { summary ->
            val queue = summary.queue
            // With a station on air the current queue is a choice too: it takes the music once the station is left
            queue.account == source.value && (state.stationOnAir || queue.id != current.queue.id) &&
                canTake(source, added, queue, state.copy(stationOnAir = false))
        }.map { StartTarget(it.queue.id, it.queue.name, it.size) }
        return Plan.Ask(StartAnswer.Elsewhere(own, why(source, added, current.queue, state)))
    }

    /** The current queue already holds exactly the shown list (or the one tapped song alone): no question, nothing added. */
    private fun alreadyThere(source: AccountId, shown: List<TrackRef>, song: TrackRef?, shuffle: Boolean, current: Current, state: State): Plan? {
        val queue = current.queue
        if (current.entries.isEmpty() || !state.mayPlay(queue.account?.let(::AccountId))) return null
        // The order the tracks went in: shuffle mode does not matter
        val inOrder = current.entries.sortedBy { it.originalPosition }
        val refs = inOrder.map { it.ref }
        val alone = song != null && refs.size == 1 && refs.single() == song
        if (!alone && refs != shown) return null
        if (refs.any { !it.fitsQueueOf(queue.account?.let(::AccountId), source) }) return null
        if (song != null) return current.entries.firstOrNull { it.ref == song }?.let { Plan.Jump(it.entryId) }
        if (!shuffle) return Plan.Jump(inOrder.first().entryId)
        return Plan.Reshuffle(queue.id).takeIf { isOrdinaryQueue(queue) }
    }

    private fun canTake(source: AccountId, added: List<TrackRef>, queue: PlayQueue, state: State): Boolean =
        !state.stationOnAir && isOrdinaryQueue(queue) && added.all { queueAcceptsEdit(it, source, queue) } &&
            state.mayPlay(queue.account?.let(::AccountId))

    private fun why(source: AccountId, added: List<TrackRef>, queue: PlayQueue, state: State): StartWhy = when {
        state.stationOnAir -> StartWhy.STATION
        queue.kind == QueueKind.WAVE -> StartWhy.WAVE
        queue.kind == QueueKind.RADIO -> StartWhy.RADIO
        !isOrdinaryQueue(queue) -> StartWhy.MIX
        added.any { !queueAcceptsEdit(it, source, queue) } -> StartWhy.OTHER_MUSIC
        else -> StartWhy.BLOCKED
    }
}
