package org.tegro.yamp.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.model.UserAccount

/** Storage order is insertion order; old selectors must never change it. */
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

        auth.updatePlus(clara.uid, true, 123L)
        auth.saveOrUpdateAccount(boris.copy(displayName = "Boris"))

        assertEquals(listOf("anna", "boris", "clara"), auth.order())
        assertEquals("after a restart too", listOf("anna", "boris", "clara"), AuthRepositoryImpl(context).order())
    }

    @Test
    fun legacySelectorsCannotChooseWhoseTokenToReturn() {
        val auth = AuthRepositoryImpl(context)
        listOf(anna, boris, clara).forEach { auth.saveOrUpdateAccount(it) }
        val storage = context.getSharedPreferences("auth_prefs_fallback", 0)
        storage.edit().putString("default_account_uid", "2").putString("active_account_uid", "3")
            .putString("yandex_token", "obsolete").commit()
        val restarted = AuthRepositoryImpl(context)
        assertEquals(listOf("anna", "boris", "clara"), restarted.order())
        restarted.removeAccount(anna.uid)
        assertEquals(listOf("boris", "clara"), AuthRepositoryImpl(context).order())
        assertEquals(null, restarted.token(org.tegro.yamp.domain.account.AccountId.yandex("1")))
        assertEquals(false, storage.contains("yandex_token"))
    }

    @Test
    fun unreadableListIsNotReplacedByTheFallbackCredential() {
        val storage = context.getSharedPreferences("auth_prefs_fallback", 0)
        storage.edit().putString("accounts_list_json", "{").putString("yandex_token", "old").commit()
        val auth = AuthRepositoryImpl(context)
        assertEquals(false, auth.accountsReadable)
        auth.saveToken("new")
        assertEquals("{", storage.getString("accounts_list_json", null))
        assertEquals("old", storage.getString("yandex_token", null))
    }

    @Test
    fun legacySingleLoginIsCopiedOnceAndCannotReappearAfterRemoval() {
        val storage = context.getSharedPreferences("auth_prefs_fallback", 0)
        storage.edit().putString("yandex_token", "old").commit()
        val imported = AuthRepositoryImpl(context)
        assertEquals("old", imported.getAllAccounts().single().token)
        assertEquals(imported.getAllAccounts(), AuthRepositoryImpl(context).getAllAccounts())
        imported.removeAccount("me")
        assertEquals(emptyList<UserAccount>(), AuthRepositoryImpl(context).getAllAccounts())
    }
}
