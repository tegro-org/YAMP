package org.tegro.yamp.diag

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.KeyEvent
import androidx.core.content.ContextCompat

/**
 * What the unit sends while the probe holds the player. `XSFInputService` (the firmware's key service) sends the
 * steering-wheel media keys as the standard `ACTION_MEDIA_BUTTON` broadcast and, for some keys, as ECARX's own
 * `ecarx.intent.action.ECARX_KEY_*` broadcasts. Whether they reach the probe is the whole point of the claim, so
 * every one of them is written to the journal with its source and key code.
 */
class ProbeKeys(private val context: Context) {

    private var registered = false

    private val mediaButton = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            ProbeLog.line(
                context,
                "KEY media_button key=${event?.keyCode} action=${event?.action} from=${intent.`package` ?: "?"}"
            )
        }
    }

    private val ecarxKey = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val extras = intent.extras?.keySet()?.joinToString(",") { "$it" }.orEmpty()
            ProbeLog.line(context, "KEY ecarx action=${intent.action} extras=[$extras]")
        }
    }

    fun start() {
        if (registered) return
        val mediaFilter = IntentFilter(Intent.ACTION_MEDIA_BUTTON).apply { priority = 1000 }
        val ecarxFilter = IntentFilter().apply {
            addAction("ecarx.intent.action.ECARX_KEY_SRC_EVENT")
            addAction("ecarx.intent.action.ECARX_KEY_RSRC_EVENT")
            addAction("ecarx.intent.action.ECARX_KEY_RSRC_EVENT_DOWN")
            addAction("ecarx.intent.action.ECARX_KEY_RSRC_EVENT_UP")
            addAction("ecarx.intent.action.ECARX_KEY_EVENT_MODE_EVENT")
            addAction("ecarx.intent.action.ECARX_KEY_FAVORITE_EVENT")
            addAction("ecarx.intent.action.play_pause_pressed")
            addAction("ecarx.intent.action.play_pause_released")
            addAction("ecarx.intent.action.ECARX_KEY_BLEPLAYPAUSE_EVENT")
            priority = 1000
        }
        ContextCompat.registerReceiver(context, mediaButton, mediaFilter, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(context, ecarxKey, ecarxFilter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
        ProbeLog.line(context, "KEYS listening: media_button + ecarx key broadcasts")
    }

    fun stop() {
        if (!registered) return
        runCatching { context.unregisterReceiver(mediaButton) }
        runCatching { context.unregisterReceiver(ecarxKey) }
        registered = false
    }
}
