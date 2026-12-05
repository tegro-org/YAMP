package org.tegro.yamp.diag

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import java.io.File

/**
 * The active-player probe's screen: pick what the probe does on start, run it now, and read the journal.
 *
 * The ride test: pick a variant, switch "run when the app starts" on, point the unit's autostart tool at this app,
 * reboot — the probe claims the player on the cold start and parks its session for two minutes; then check the
 * steering keys, the unit's now-playing card and its Play button. The journal says what actually happened.
 */
class ProbeActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences("probe", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saved = ProbeVariant.of(prefs.getString(KEY_VARIANT, null))
        val runOnStart = prefs.getBoolean(KEY_RUN_ON_START, false)
        if (runOnStart && !ranInThisProcess) {
            ranInThisProcess = true
            ProbeService.start(this, saved)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    var variant by remember { mutableStateOf(saved) }
                    var autorun by remember { mutableStateOf(runOnStart) }
                    var log by remember { mutableStateOf(ProbeLog.tail(this)) }

                    LaunchedEffect(Unit) {
                        while (true) {
                            log = ProbeLog.tail(this@ProbeActivity)
                            delay(1_000)
                        }
                    }
                    ProbeScreen(
                        variant = variant,
                        autorun = autorun,
                        log = log,
                        onPick = {
                            variant = it
                            prefs.edit().putString(KEY_VARIANT, it.id).apply()
                        },
                        onAutorun = {
                            autorun = it
                            prefs.edit().putBoolean(KEY_RUN_ON_START, it).apply()
                        },
                        onRun = { ProbeService.start(this, variant) },
                        onStop = {
                            startService(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_STOP))
                        },
                        onClear = {
                            ProbeLog.clear(this)
                            log = ""
                        },
                        onShare = ::share
                    )
                }
            }
        }
    }

    private fun share() {
        val file: File = ProbeLog.file(this)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, file.name))
    }

    private companion object {
        const val KEY_VARIANT = "variant"
        const val KEY_RUN_ON_START = "runOnStart"

        /** Once per process start: a rotation or a second visit does not re-run the probe. */
        @Volatile
        var ranInThisProcess = false
    }
}

@Composable
private fun ProbeScreen(
    variant: ProbeVariant,
    autorun: Boolean,
    log: String,
    onPick: (ProbeVariant) -> Unit,
    onAutorun: (Boolean) -> Unit,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onShare: () -> Unit
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Active player probe", style = MaterialTheme.typography.headlineSmall)
        Text(
            "What the probe does when it starts. A never touches audio; C–F play at the player's own volume 0.",
            style = MaterialTheme.typography.bodySmall
        )

        ProbeVariant.entries.forEach { v ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectable(selected = v == variant, onClick = { onPick(v) })
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = v == variant, onClick = { onPick(v) })
                Column(Modifier.padding(start = 6.dp)) {
                    Text(v.label, style = MaterialTheme.typography.bodyMedium)
                    Text(v.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = autorun, onCheckedChange = onAutorun)
            Text("Run when the app starts (cold start)", Modifier.padding(start = 10.dp))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRun) { Text("Run") }
            OutlinedButton(onClick = onStop) { Text("Stop") }
            OutlinedButton(onClick = onClear) { Text("Clear") }
            OutlinedButton(onClick = onShare) { Text("Share") }
        }

        Text("Journal", style = MaterialTheme.typography.titleSmall)
        Text(
            log.ifEmpty { "(nothing yet)" },
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        )
    }
}
