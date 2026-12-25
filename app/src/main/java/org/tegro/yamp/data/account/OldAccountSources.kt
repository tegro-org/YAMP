package org.tegro.yamp.data.account

import android.content.Context
import android.content.SharedPreferences
import org.tegro.yamp.data.security.SecureStorage
import java.io.File

/**
 * One of the files a version up to 0.12.0 kept accounts in. [keys] are the values it could hold; [parse] turns those present
 * into the lists by section, and throws when they cannot be parsed. A value that is there but does not decrypt reaches it
 * as null: it decides whether the list can do without.
 */
internal class OldPrefsSource<T>(
    private val context: Context,
    private val file: String,
    private val keys: List<String>,
    override val encrypted: Boolean,
    private val open: () -> SharedPreferences?,
    private val parse: (Map<String, String?>) -> Map<String, List<T>>,
    /** androidx.security seals the key names too: its file holds data when it holds more than its keysets. */
    private val sealedNames: Boolean = false
) : OldAccountSource<T> {

    private fun raw(): SharedPreferences = context.getSharedPreferences(file, Context.MODE_PRIVATE)

    override fun hasData(): Boolean {
        if (!File(context.applicationInfo.dataDir, "shared_prefs/$file.xml").exists()) return false
        val present = raw().all.keys
        return if (sealedNames) present.any { !it.startsWith("__androidx_security_crypto") } else keys.any { it in present }
    }

    override fun read(): Map<String, List<T>>? {
        val prefs = open() ?: return null
        // androidx throws for a value it cannot decrypt, the Keystore store answers null
        val values = keys.filter { prefs.contains(it) }.associateWith { runCatching { prefs.getString(it, null) }.getOrNull() }
        return parse(values)
    }

    override fun delete() {
        context.deleteSharedPreferences(file)
    }

    companion object {
        fun <T> sealed(
            context: Context, secure: SecureStorage, file: String, alias: String, keys: List<String>,
            parse: (Map<String, String?>) -> Map<String, List<T>>
        ) = OldPrefsSource(context, file, keys, encrypted = true, open = { secure.open(file, alias) }, parse = parse)

        fun <T> androidx(
            context: Context, secure: SecureStorage, file: String, keys: List<String>,
            parse: (Map<String, String?>) -> Map<String, List<T>>
        ) = OldPrefsSource(context, file, keys, encrypted = true, open = { secure.openAndroidx(file) }, parse = parse, sealedNames = true)

        fun <T> plain(context: Context, file: String, keys: List<String>, parse: (Map<String, String?>) -> Map<String, List<T>>) =
            OldPrefsSource(
                context, file, keys, encrypted = false,
                open = { context.getSharedPreferences(file, Context.MODE_PRIVATE) }, parse = parse
            )
    }
}
