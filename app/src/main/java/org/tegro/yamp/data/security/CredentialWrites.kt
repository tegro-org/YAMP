package org.tegro.yamp.data.security

import android.content.SharedPreferences

/**
 * Call on IO under the directory's lock. A failed Android commit can still replace the
 * process-local preferences map. Put the original bytes back before any retry can read it.
 * Snapshot the backing values so a failed write never re-encrypts an unreadable record.
 */
internal fun SharedPreferences.commitCredentials(values: Map<String, String?>): Boolean {
    val raw = (this as? KeystoreStringPreferences)?.backing ?: this
    val previous = values.keys.associateWith { raw.getString(it, null) }
    val saved = runCatching {
        commitStrings(edit(), values) && values.all { (key, value) ->
            if (value == null) !contains(key) else getString(key, null) == value
        }
    }.getOrDefault(false)
    if (!saved) runCatching { commitStrings(raw.edit(), previous) }
    return saved
}

// KTX edit(commit = true) discards the Boolean result needed to decide whether to publish.
private fun commitStrings(editor: SharedPreferences.Editor, values: Map<String, String?>): Boolean {
    values.forEach { (key, value) -> editor.putString(key, value) }
    return editor.commit()
}
