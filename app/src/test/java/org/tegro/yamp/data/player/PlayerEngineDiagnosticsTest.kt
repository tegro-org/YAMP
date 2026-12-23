package org.tegro.yamp.data.player

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tegro.yamp.data.diagnostics.DiagnosticLog
import org.tegro.yamp.data.diagnostics.PlaybackTrace
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.fakes.ClockGain
import org.tegro.yamp.data.player.fakes.FakeSettingsRepository
import org.tegro.yamp.data.player.fakes.HttpOnlyClients
import org.tegro.yamp.data.player.fakes.ScriptedExoPlayer
import org.tegro.yamp.data.repository.PlayerRepositoryImpl
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/**
 * What the engine writes into the diagnostic log for the focus trace (docs/diagnostic-log.md): a `DUCK` line with both players'
 * levels for every `setDucked`, and the START line's account and context. Playback is not touched: the same engine, a journal on.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlayerEngineDiagnosticsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val settings = FakeSettingsRepository().apply { diagnosticLog.value = true }
    private val log = DiagnosticLog(app, settings)
    private val trace = PlaybackTrace({ android.os.SystemClock.elapsedRealtime() }, {})
    private val journal = PlaybackJournal(now = { System.currentTimeMillis() }, file = log, trace = trace)
    private val a = ScriptedExoPlayer(SESSION)
    private val b = ScriptedExoPlayer(SESSION)
    private val engine = PlayerRepositoryImpl(
        a, b, ClockGain(a), ClockGain(b), TrackDownloadManager(app, HttpOnlyClients(OkHttpClient())), PlaybackWakeLockHelper(app), journal
    )

    @After
    fun tearDown() {
        engine.release()
    }

    private val logFile get() = File(app.filesDir, "logs/yamp.log")

    private fun logText(until: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 3_000L
        while ((!logFile.exists() || !until(logFile.readText())) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        return if (logFile.exists()) logFile.readText() else ""
    }

    @Test
    fun everySetDuckedWritesADuckLineWithBothPlayersLevelsAndTheTraceFollows() {
        engine.setDucked(true)
        assertTrue(trace.ducked)
        engine.setDucked(false)
        assertFalse(trace.ducked)

        val text = logText { it.lines().count { l -> "DUCK" in l } >= 2 }
        val lines = text.lines().filter { "DUCK" in it }
        assertEquals(text, 2, lines.size)
        assertTrue(lines[0], Regex("DUCK +on A lvl [0-9.]+ scale 0\\.20, B lvl [0-9.]+ scale 0\\.20").containsMatchIn(lines[0]))
        assertTrue(lines[1], Regex("DUCK +off A lvl [0-9.]+ scale 1\\.00, B lvl [0-9.]+ scale 1\\.00").containsMatchIn(lines[1]))
        assertTrue("never in the app's journal", journal.state.value.events.isEmpty())
    }

    @Test
    fun aStartLineCarriesTheAccountTheTrackResolvedUnderAndTheContext() {
        trace.resolved("t1", AccountId.yandex("98765"))
        trace.focus("GAIN")
        engine.playTrack(
            "t1", org.tegro.yamp.domain.provider.ResolvedStream("https://stream.example/t1.mp3"), "T1", "Artist", null,
            crossfade = true, startPositionMs = 0L, pickAtMs = 0L
        )
        val deadline = System.currentTimeMillis() + 3_000L
        while (journal.state.value.events.none { it.kind == PlaybackJournal.Kind.START } && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val text = logText { "START" in it }
        val line = text.lines().firstOrNull { "PLAYBACK" in it && "START" in it }
        assertTrue(text, line != null)
        assertTrue(line, Regex("START .*«T1».* account yandex#[0-9a-f]{8} \\{focus GAIN .* ago, link GOOD\\}$").containsMatchIn(line!!))
        assertFalse(line, "98765" in line)
        assertFalse("the app's journal has the plain line", journal.state.value.events.first { it.kind == PlaybackJournal.Kind.START }.detail.orEmpty().contains("account"))
    }

    private companion object {
        const val SESSION = 77
    }
}
