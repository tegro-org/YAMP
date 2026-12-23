package org.tegro.yamp.data.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.diagnostics.PlaybackTrace
import org.tegro.yamp.domain.account.AccountId

/** The context and the account on the diagnostic log's playback lines; the in-app journal stays as it was. */
class PlaybackJournalContextTest {
    private var clock = 0L
    private val trace = PlaybackTrace({ clock }, {})
    private val journal = PlaybackJournal(now = { 0L }, trace = trace)

    @Test
    fun theFiveKindsGetTheContextAtTheEndOfTheirFileLine() {
        trace.focus("GAIN")
        clock = 12_000L
        trace.begin(PlaybackTrace.Bg.COVERS)
        val ctx = "{focus GAIN 12 s ago, link GOOD, bg cover}"
        for (kind in listOf(PlaybackJournal.Kind.STALL, PlaybackJournal.Kind.UNDERRUN, PlaybackJournal.Kind.OUTPUT_STALL, PlaybackJournal.Kind.FADE, PlaybackJournal.Kind.START)) {
            val line = journal.fileLine(kind, "Echoes", "player A", 480L, null)
            assertEquals("${kind.name} player A «Echoes» 480 ms $ctx", line)
        }
    }

    @Test
    fun otherKindsAreUnchanged() {
        trace.focus("LOSS")
        assertEquals("FOCUS regained", journal.fileLine(PlaybackJournal.Kind.FOCUS, null, "regained", 0L, null))
        assertEquals("ERROR boom «T»", journal.fileLine(PlaybackJournal.Kind.ERROR, "T", "boom", 0L, null))
        assertFalse(journal.fileLine(PlaybackJournal.Kind.PAUSE, null, "x", 0L, null).contains("{"))
    }

    @Test
    fun theAccountIsAFileOnlyAdditionAndTheAppsJournalDoesNotSeeIt() {
        trace.resolved("1", AccountId.yandex("98765"))
        val tag = trace.accountOf("1")
        val line = journal.fileLine(PlaybackJournal.Kind.START, "T", "cut", 0L, tag)
        assertTrue(line, line.startsWith("START cut «T» account yandex#"))
        assertFalse(line, "98765" in line)

        journal.record(PlaybackJournal.Kind.START, "T", "cut", fileOnly = tag)
        val event = journal.state.value.events.single()
        assertEquals("cut", event.detail)
        assertEquals("T", event.title)
    }

    @Test
    fun errorWithANewLinkNamesTheAccountTheLinkIsFor() {
        val tag = "account " + PlaybackTrace.tag(AccountId.jellyfin("srv", "usr"))
        val line = journal.fileLine(PlaybackJournal.Kind.ERROR, "T", "NETWORK at 3 s → RETRY new link", 0L, tag)
        assertTrue(line, line.endsWith(" account " + PlaybackTrace.tag(AccountId.jellyfin("srv", "usr"))))
    }

    @Test
    fun aDiagLineGoesOnlyToTheFileNeverIntoTheJournal() {
        journal.diag("DUCK", "on A lvl 1.00 scale 0.20, B lvl 0.00 scale 0.20")
        assertTrue(journal.state.value.events.isEmpty())
    }
}
