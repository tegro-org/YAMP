package org.tegro.yamp.diag

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The probe's journal: one line per step to logcat (`YAMPROBE`) and to `files/probe.log`, which the screen shows
 * and shares after a ride. Everything that matters for "why didn't the unit take the player" goes here.
 */
object ProbeLog {
    const val TAG = "YAMPROBE"
    private const val FILE = "probe.log"
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun line(context: Context, text: String) {
        Log.i(TAG, text)
        runCatching {
            file(context).appendText("${stamp.format(Date())} $text\n")
        }
    }

    fun file(context: Context): File = File(context.filesDir, FILE)

    fun tail(context: Context, maxLines: Int = 60): String {
        val f = file(context)
        if (!f.exists()) return ""
        return runCatching { f.readLines().takeLast(maxLines).joinToString("\n") }.getOrDefault("")
    }

    fun clear(context: Context) {
        runCatching { file(context).writeText("") }
    }
}
