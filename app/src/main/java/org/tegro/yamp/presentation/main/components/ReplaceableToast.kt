package org.tegro.yamp.presentation.main.components

import android.content.Context
import android.widget.Toast

/**
 * Toasts that replace each other. Android queues every `Toast` it is given, so a quick run of taps would leave a backlog
 * of stale messages on screen for seconds; this keeps the last one and cancels it before the next is shown.
 */
class ReplaceableToast(private val context: Context) {
    private var last: Toast? = null

    fun show(text: CharSequence) {
        last?.cancel()
        last = Toast.makeText(context, text, Toast.LENGTH_SHORT).also { it.show() }
    }
}
