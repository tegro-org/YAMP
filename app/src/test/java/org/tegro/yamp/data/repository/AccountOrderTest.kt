package org.tegro.yamp.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.model.UserAccount

/** D64: the account groups keep their place — the order the accounts were added, until the user orders them (D90). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AccountOrderTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1", login = "anna", token = "a")
    private val boris = UserAccount(uid = "2", login = "boris", token = "b")
    private val clara = UserAccount(uid = "3", login = "clara", token = "c")

    private fun AuthRepositoryImpl.order() = allAccounts.value.map { it.login }

    @Test
    fun usingAnAccountNeverMovesIt() {
        val auth = AuthRepositoryImpl(context)
        listOf(anna, boris, clara).forEach { auth.saveOrUpdateAccount(it) }

        auth.switchAccount(clara.uid)
        auth.saveOrUpdateAccount(boris.copy(displayName = "Boris"))

        assertEquals(listOf("anna", "boris", "clara"), auth.order())
        assertEquals("after a restart too", listOf("anna", "boris", "clara"), AuthRepositoryImpl(context).order())
    }

    /** D117: an older version's "default account" is neither sorted first nor made the one in use. */
    @Test
    fun aStoredDefaultAccountIsIgnored() {
        val auth = AuthRepositoryImpl(context)
        listOf(anna, boris, clara).forEach { auth.saveOrUpdateAccount(it) }
        securePrefs().edit().putString("default_account_uid", boris.uid).commit()

        val restarted = AuthRepositoryImpl(context)

        assertEquals(listOf("anna", "boris", "clara"), restarted.order())
        assertEquals("the one used last", clara.uid, restarted.getActiveAccount()?.uid)

        restarted.removeAccount(anna.uid)
        assertEquals(listOf("boris", "clara"), restarted.order())
    }

    /** The store the repository reads: the Keystore one, else its plain fallback. */
    private fun securePrefs(): android.content.SharedPreferences =
        runCatching<android.content.SharedPreferences> {
            org.tegro.yamp.data.security.KeystoreStringPreferences(context, "auth_secure", "yandex_music_lite_auth")
        }.getOrElse { context.getSharedPreferences("auth_prefs_fallback", android.content.Context.MODE_PRIVATE) }
}
