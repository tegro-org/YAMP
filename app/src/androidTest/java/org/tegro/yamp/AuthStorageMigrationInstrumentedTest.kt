package org.tegro.yamp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.tegro.yamp.data.repository.AuthRepositoryImpl
import org.tegro.yamp.data.security.KeystoreStringPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Users updating from 1.4.1 have their accounts in the deprecated EncryptedSharedPreferences file.
 * The new Keystore storage must take them over without signing anyone out.
 * Note: wipes the app's auth storage — run on a test device/emulator only.
 */
@RunWith(AndroidJUnit4::class)
class AuthStorageMigrationInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    @After
    fun wipe() {
        for (name in listOf("auth_secure", "auth_prefs", "auth_prefs_fallback", "auth_recovered")) {
            context.deleteSharedPreferences(name)
        }
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("yandex_music_lite_auth")
    }

    @Suppress("DEPRECATION")
    @Test
    fun accountsAreMigratedFromEncryptedSharedPreferences() {
        val masterKey = androidx.security.crypto.MasterKey.Builder(context)
            .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
            .build()
        val legacy = androidx.security.crypto.EncryptedSharedPreferences.create(
            context, "auth_prefs", masterKey,
            androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        legacy.edit().putString("yandex_token", "y0_legacy_token").commit()

        val repo = AuthRepositoryImpl(context)

        assertEquals("y0_legacy_token", repo.getAllAccounts().single().token)
        assertFalse("legacy file is removed after migration",
            File(context.applicationInfo.dataDir, "shared_prefs/auth_prefs.xml").exists())
        // A second start reads from the new storage only
        assertEquals("y0_legacy_token", AuthRepositoryImpl(context).getAllAccounts().single().token)
    }

    @Test
    fun savingWorksAfterTheKeystoreKeyIsLost() {
        val prefs = KeystoreStringPreferences(context, "auth_secure", "yandex_music_lite_auth")
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("yandex_music_lite_auth")

        // Used to throw KeyPermanentlyInvalidatedException, which broke signing in
        prefs.edit().putString("yandex_token", "y0_after_reset").commit()
        assertEquals("y0_after_reset", prefs.getString("yandex_token", null))
    }

    @Test
    fun lostKeyNeedsConfirmationAndPreservesTheOldCiphertext() {
        val original = AuthRepositoryImpl(context)
        original.saveToken("old_test_login")
        val raw = context.getSharedPreferences("auth_secure", android.content.Context.MODE_PRIVATE)
        val before = requireNotNull(raw.getString("accounts_list_json", null))
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("yandex_music_lite_auth")
        val restored = AuthRepositoryImpl(context)
        restored.saveToken("new_test_login")
        assertFalse(restored.accountsReadable)
        check(restored.recoverToken("new_test_login"))
        assertEquals(before, raw.getString("accounts_list_json", null))
        assertEquals("new_test_login", AuthRepositoryImpl(context).getAllAccounts().single().token)
    }

    @Test
    fun jellyfinRecoverySurvivesRestartWithTheExactServerAndUser() {
        val testContext = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("test_$name", mode)
            override fun deleteSharedPreferences(name: String) = super.deleteSharedPreferences("test_$name")
        }
        val file = "jellyfin_secure"
        val raw = testContext.getSharedPreferences(file, android.content.Context.MODE_PRIVATE)
        val key = "jellyfin_accounts_json"
        val original = "unreadable_test_value"
        val account = org.tegro.yamp.data.provider.jellyfin.JellyfinAccount(
            "https://music.example.org", "server", "Home", userId = "user", userName = "User", token = "new_test_login"
        )
        fun open() = org.tegro.yamp.data.provider.jellyfin.KeystoreJellyfinAccountStore(testContext)
        try {
            testContext.deleteSharedPreferences("jellyfin_recovered")
            check(raw.edit().putString(key, original).commit())
            val store = open()
            assertFalse(store.add(account))
            check(store.recover(account))
            assertEquals(original, raw.getString(key, null))
            assertEquals(account, open().account(account.id))
            assertEquals(null, open().account(account.copy(userId = "other").id))
        } finally {
            testContext.deleteSharedPreferences(file)
            testContext.deleteSharedPreferences("jellyfin_recovered")
        }
    }

    @Test
    fun valuesAreEncryptedAtRest() {
        val prefs = KeystoreStringPreferences(context, "auth_secure", "yandex_music_lite_auth")
        prefs.edit().putString("yandex_token", "y0_secret").commit()
        val raw = context.getSharedPreferences("auth_secure", android.content.Context.MODE_PRIVATE).getString("yandex_token", null)
        assertNotEquals("y0_secret", raw)
        assertFalse(raw!!.contains("y0_secret"))
        assertEquals("y0_secret", prefs.getString("yandex_token", null))
    }
}
