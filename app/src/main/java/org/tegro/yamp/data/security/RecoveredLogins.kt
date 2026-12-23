package org.tegro.yamp.data.security

import android.content.Context
import java.util.UUID

/** Separate encrypted storage after explicit reauthentication. The original file and key stay intact. */
internal class RecoveredLogins(context: Context, private val file: String) {
    private val app = context.applicationContext
    private val raw = app.getSharedPreferences(file, Context.MODE_PRIVATE)
    val exists: Boolean get() = raw.contains(ALIAS)

    fun open(): KeystoreStringPreferences? = raw.getString(ALIAS, null)?.let {
        KeystoreStringPreferences(app, file, it)
    }

    /** Publish the new key and encrypted directory together, only after an encryption round trip. */
    fun start(key: String, directory: String): KeystoreStringPreferences? {
        val alias = file + "_" + UUID.randomUUID()
        val target = KeystoreStringPreferences(app, file, alias)
        val sealed = target.encrypt(directory)
        if (target.decrypt(sealed) != directory) return null
        val values = mutableMapOf(ALIAS to alias, key to sealed)
        raw.getString(ALIAS, null)?.let { previous ->
            raw.getString(key, null)?.let { values["previous_$previous"] = it }
        }
        if (!raw.commitCredentials(values)) return null
        return target.takeIf { it.getString(key, null) == directory }
    }

    private companion object {
        const val ALIAS = "recovered_key_alias"
    }
}
