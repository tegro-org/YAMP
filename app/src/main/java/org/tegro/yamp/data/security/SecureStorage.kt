package org.tegro.yamp.data.security

import android.content.Context
import android.content.SharedPreferences

/** The Keystore-backed storage, behind an interface so the failure paths can be tested without a Keystore. */
interface SecureStorage {
    /** Whether a value can be sealed and opened right now. Never creates or replaces a key that holds accounts. */
    fun works(): Boolean

    /** The values of [file] sealed under [alias]. Opening and reading never create the key; writing does. */
    fun open(file: String, alias: String): SharedPreferences

    /** The androidx.security file of 1.4.1 and before, read only for the migration; null when it cannot be opened. */
    fun openAndroidx(file: String): SharedPreferences?
}

class KeystoreSecureStorage(private val context: Context) : SecureStorage {

    // The second try is after dropping the probe's key: a damaged one must not count as a broken Keystore for good
    override fun works(): Boolean = probe() || (dropProbeKey() && probe())

    private fun dropProbeKey(): Boolean = runCatching {
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(PROBE_ALIAS)
    }.isSuccess

    private fun probe(): Boolean = runCatching {
        // A key of its own: the probe must never touch the key the accounts' tokens are sealed with
        val probe = KeystoreStringPreferences(context, PROBE_FILE, PROBE_ALIAS)
        probe.decrypt(probe.encrypt(PROBE)) == PROBE
    }.getOrDefault(false)

    override fun open(file: String, alias: String): SharedPreferences = KeystoreStringPreferences(context, file, alias)

    @Suppress("DEPRECATION")
    override fun openAndroidx(file: String): SharedPreferences? = runCatching {
        val masterKey = androidx.security.crypto.MasterKey.Builder(context)
            .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
            .build()
        androidx.security.crypto.EncryptedSharedPreferences.create(
            context,
            file,
            masterKey,
            androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrNull()

    private companion object {
        const val PROBE_FILE = "keystore_probe"
        const val PROBE_ALIAS = "yamp_keystore_probe"
        const val PROBE = "probe"
    }
}
