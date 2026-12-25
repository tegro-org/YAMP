package org.tegro.yamp.data.player

import org.junit.Assert.assertEquals
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueEntry
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueueSummary
import org.tegro.yamp.domain.queue.TrackRef

/** The rules of docs/ask-before-playing.md §3, over plain values. */
class StartPlanTest {
    private val anna = AccountId.yandex("1")
    private val rock = AccountId.yandex("2")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val other = AccountId.jellyfin("srv1", "u2")

    private fun ref(id: String) = TrackRef.yandex(id)
    private fun refs(vararg ids: String) = ids.map(::ref)

    private fun queue(id: Long, account: AccountId? = anna, kind: QueueKind = QueueKind.STATIC, origin: String? = null, shuffle: Boolean = false) =
        PlayQueue(id = id, name = "Q$id", kind = kind, origin = origin, account = account?.value, shuffle = shuffle)

    /** Entries of [list] in play order; [added] is the order they went in (the same by default). */
    private fun entries(list: List<TrackRef>, added: List<TrackRef> = list) = list.mapIndexed { i, ref ->
        QueueEntry(entryId = 10L + i, queueId = 1, position = i, originalPosition = added.indexOf(ref), ref = ref, title = "", artist = "")
    }

    private fun summary(queue: PlayQueue, size: Int) = QueueSummary(queue, null, size, false)

    private fun state(
        current: PlayQueue? = queue(1),
        content: List<TrackRef> = refs("x", "y"),
        added: List<TrackRef> = content,
        others: List<QueueSummary> = emptyList(),
        station: Boolean = false,
        unusable: Set<AccountId> = emptySet(),
        noPlus: Set<AccountId> = emptySet()
    ) = StartPlan.State(
        current = current?.let { StartPlan.Current(it, entries(content, added)) },
        queues = listOfNotNull(current?.let { summary(it, content.size) }) + others,
        stationOnAir = station,
        usable = { it !in unusable },
        mayPlay = { it == null || it !in unusable && it !in noPlus }
    )

    private val shown = refs("1", "2", "3")

    private fun song(state: StartPlan.State, source: AccountId = anna, tapped: String = "2", list: List<TrackRef> = shown) =
        StartPlan.of(source, list, ref(tapped), shuffle = false, state = state)

    private fun play(state: StartPlan.State, shuffle: Boolean = false, source: AccountId = anna, list: List<TrackRef> = shown) =
        StartPlan.of(source, list, song = null, shuffle = shuffle, state = state)

    private fun here(id: Long, size: Int) = StartPlan.Plan.Ask(StartAnswer.Here(StartTarget(id, "Q$id", size)))

    private fun elsewhere(why: StartWhy, vararg targets: Pair<Long, Int>) =
        StartPlan.Plan.Ask(StartAnswer.Elsewhere(targets.map { StartTarget(it.first, "Q${it.first}", it.second) }, why))

    @Test
    fun theSameListIsNotAskedAboutAndOnlyMovesTheCursor() {
        val same = state(content = shown)
        assertEquals(StartPlan.Plan.Jump(11), song(same))
        assertEquals(StartPlan.Plan.Jump(10), play(same))
        assertEquals(StartPlan.Plan.Reshuffle(1), play(same, shuffle = true))
    }

    @Test
    fun theSameListIsComparedInTheOrderItWentInSoShuffleModeDoesNotMatter() {
        val shuffled = state(current = queue(1, shuffle = true), content = refs("3", "1", "2"), added = shown)
        assertEquals(StartPlan.Plan.Jump(12), song(shuffled))
        // Play starts the first song shown, wherever the shuffle put it
        assertEquals(StartPlan.Plan.Jump(11), play(shuffled))
    }

    @Test
    fun aOneSongQueueAndATapOnItsSongJustPlaysIt() {
        assertEquals(StartPlan.Plan.Jump(10), song(state(content = refs("2"))))
        assertEquals(here(1, 1), song(state(content = refs("2")), tapped = "3"))
    }

    @Test
    fun noCurrentQueueOrAnEmptyOneAsksNothing() {
        assertEquals(StartPlan.Plan.Start(null), song(state(current = null)))
        assertEquals(StartPlan.Plan.Start(1), play(state(content = emptyList())))
        // With no current queue an empty own queue of the account is used, never one with music
        val others = listOf(summary(queue(5), 4), summary(queue(6), 0), summary(queue(7, rock), 0))
        assertEquals(StartPlan.Plan.Start(6), song(state(current = null, others = others)))
        // The empty current queue cannot take it (another service): the account's empty queue, else a new one
        val jellyfinEmpty = state(current = queue(1, home), content = emptyList(), others = others)
        assertEquals(StartPlan.Plan.Start(6), song(jellyfinEmpty))
        assertEquals(StartPlan.Plan.Start(null), song(state(current = queue(1, home), content = emptyList())))
    }

    @Test
    fun aCurrentQueueThatCanTakeItAsksPlayNowOrReplace() {
        assertEquals(here(1, 2), song(state()))
        assertEquals(here(1, 2), play(state(), shuffle = true))
        // Another Yandex account's list goes into the current Yandex queue (the shared catalogue)
        assertEquals(here(1, 2), song(state(), source = rock))
        // A queue of no account takes Yandex music
        assertEquals(here(1, 2), song(state(current = queue(1, account = null))))
    }

    @Test
    fun eachReasonItCannotIsSaidAndOnlyTheAccountsOwnQueuesAreOffered() {
        val others = listOf(
            summary(queue(5), 4), summary(queue(6, rock), 1), summary(queue(7, kind = QueueKind.WAVE), 9),
            summary(queue(8, origin = PlaybackController.OFFLINE_MIX_ORIGIN), 3), summary(queue(9), 0)
        )
        val rows = arrayOf(5L to 4, 9L to 0)
        assertEquals(elsewhere(StartWhy.WAVE, *rows), song(state(current = queue(1, kind = QueueKind.WAVE), others = others)))
        assertEquals(elsewhere(StartWhy.RADIO, *rows), song(state(current = queue(1, kind = QueueKind.RADIO), others = others)))
        assertEquals(
            elsewhere(StartWhy.MIX, *rows),
            song(state(current = queue(1, origin = PlaybackController.OFFLINE_MIX_ORIGIN), others = others))
        )
        assertEquals(elsewhere(StartWhy.OTHER_MUSIC, *rows), song(state(current = queue(1, home), others = others)))
    }

    @Test
    fun aStationOnAirIsTreatedLikeARadioAndTheQueueUnderItIsOneChoice() {
        assertEquals(elsewhere(StartWhy.STATION, 1L to 2), song(state(station = true)))
    }

    @Test
    fun anotherUserOfTheSameJellyfinServerIsNotWrittenInto() {
        val item = TrackRef("jellyfin@srv1:j1")
        val theirs = state(current = queue(1, other), content = listOf(TrackRef("jellyfin@srv1:j9")))
        val plan = StartPlan.of(home, listOf(item), item, shuffle = false, state = theirs)
        assertEquals(elsewhere(StartWhy.OTHER_MUSIC), plan)
        // Nor is the other user's identical list "already there" for this one
        val sameList = state(current = queue(1, other), content = listOf(item))
        assertEquals(elsewhere(StartWhy.OTHER_MUSIC), StartPlan.of(home, listOf(item), item, shuffle = false, state = sameList))
    }

    @Test
    fun theGatesLookAtTheDestination() {
        // Rock's own account has no Plus: its list still plays in Anna's queue, which has it
        assertEquals(here(1, 2), song(state(noPlus = setOf(rock)), source = rock))
        // Nowhere to go: the current queue's account is refused and so is the list's own
        assertEquals(StartPlan.Plan.Refused, song(state(noPlus = setOf(anna, rock)), source = rock))
        // The current queue's account is refused, the list's is not: its own queues
        assertEquals(
            elsewhere(StartWhy.BLOCKED, 6L to 1),
            song(state(noPlus = setOf(anna), others = listOf(summary(queue(6, rock), 1))), source = rock)
        )
        // A locked account plays nothing of its own anywhere (D126)
        assertEquals(StartPlan.Plan.Refused, song(state(current = queue(1, rock), unusable = setOf(anna))))
    }
}
