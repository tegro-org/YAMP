package org.tegro.yamp.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.model.UserAccount

/**
 * D64: the account groups keep their place — the order the accounts were added, until the user orders them (D90). Also the
 * upgrade of the store itself (Phase 11 step 4): the old "active" and "default" pointers and the single-token copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AccountOrderTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1", login = "anna", token = "a")
    private val boris = UserAccount(uid = "2", login = "boris", token = "b")
    private val clara = UserAccount(uid = "3", login = "clara", token = "c")

    private fun AuthRepositoryImpl.order() = allAccounts.value.map { it.login }

    /** The records as stored, without the last-used time: it is written only when it differs from "now", so it is not a stable value to compare. */
    private fun List<UserAccount>.stable() = map { it.copy(lastActiveTimestamp = 0L) }

    @Test
    fun updatingAnAccountNeverMovesIt() {
        val auth = AuthRepositoryImpl(context)
        listOf(anna, boris, clara).forEach { auth.saveOrUpdateAccount(it) }

        auth.saveOrUpdateAccount(boris.copy(displayName = "Boris"))
        auth.updatePlus(clara.uid, hasPlus = true, checkedAt = 9_000L)
        auth.updateProfile(anna.uid, "anna", "Anna", null)

        assertEquals(listOf("anna", "boris", "clara"), auth.order())
        assertEquals("after a restart too", listOf("anna", "boris", "clara"), AuthRepositoryImpl(context).order())
    }

    /** D114: what older versions stored as the "default" and the "active" account is neither sorted first nor read. */
    @Test
    fun aStoredDefaultAndActiveAccountAreIgnoredAndTheListAndOrderStay() {
        val auth = AuthRepositoryImpl(context)
        listOf(anna, boris, clara).forEach { auth.saveOrUpdateAccount(it) }
        val before = auth.getAllAccounts()
        securePrefs().edit().putString("default_account_uid", boris.uid).putString("active_account_uid", clara.uid).commit()

        val restarted = AuthRepositoryImpl(context)

        assertEquals(listOf("anna", "boris", "clara"), restarted.order())
        assertEquals("the records are as they were", before.stable(), restarted.getAllAccounts().stable())

        restarted.removeAccount(anna.uid)
        assertEquals(listOf("boris", "clara"), restarted.order())
        restarted.saveToken("token-new")
        restarted.adoptUid(UserAccount(uid = "9", login = "new", token = "token-new"))
        assertEquals(listOf("boris", "clara", "new"), restarted.order())
        val prefs = securePrefs()
        assertEquals("the old pointers are never written again", boris.uid, prefs.getString("default_account_uid", null))
        assertEquals("the old pointers are never written again", clara.uid, prefs.getString("active_account_uid", null))
    }

    @Test
    fun noSignInStepWritesAnActiveOrDefaultAccount() {
        val auth = AuthRepositoryImpl(context)
        auth.saveToken("token-new")
        auth.adoptUid(UserAccount(uid = "9", login = "new", token = "token-new"))
        auth.saveOrUpdateAccount(anna)
        auth.removeAccount(anna.uid)
        auth.clearAllAccounts()

        val prefs = securePrefs()
        assertFalse(prefs.contains("active_account_uid"))
        assertFalse(prefs.contains("default_account_uid"))
        assertFalse("the single-token copy is not written either", prefs.contains("yandex_token"))
    }

    /** Before Phase 2a one token was all there was: it seeds the list once and is deleted, so no stale copy of a credential stays. */
    @Test
    fun theLegacyTokenSeedsTheListAndIsDeletedRightAfter() {
        securePrefs().edit().putString("yandex_token", "token-legacy").commit()

        val auth = AuthRepositoryImpl(context)

        val seeded = auth.getAllAccounts().single()
        assertEquals("me", seeded.uid)
        assertEquals("token-legacy", seeded.token)
        assertFalse("the legacy copy is gone", securePrefs().contains("yandex_token"))
        assertEquals("the account stays on the next start", listOf(seeded).stable(), AuthRepositoryImpl(context).getAllAccounts().stable())
    }

    /** What 0.11.0 left behind: a copy of the last used account's token beside the list. It is a stale credential now. */
    @Test
    fun aLegacyTokenBesideAnExistingListIsDeletedAndTheListIsKept() {
        val auth = AuthRepositoryImpl(context)
        listOf(anna, boris).forEach { auth.saveOrUpdateAccount(it) }
        securePrefs().edit().putString("yandex_token", boris.token).putString("active_account_uid", boris.uid).commit()
        val before = auth.getAllAccounts()

        val restarted = AuthRepositoryImpl(context)

        assertEquals(before.stable(), restarted.getAllAccounts().stable())
        assertEquals(listOf("anna", "boris"), restarted.order())
        assertFalse(securePrefs().contains("yandex_token"))
    }

    @Test
    fun signingOutOfEverythingLeavesNoLegacyTokenEither() {
        securePrefs().edit().putString("yandex_token", "token-legacy").commit()
        val auth = AuthRepositoryImpl(context)

        auth.clearAllAccounts()

        assertEquals(emptyList<UserAccount>(), AuthRepositoryImpl(context).getAllAccounts())
        assertFalse(securePrefs().contains("yandex_token"))
    }

    /** The store the repository reads: the Keystore one, else its plain fallback. */
    private fun securePrefs(): android.content.SharedPreferences =
        runCatching<android.content.SharedPreferences> {
            org.tegro.yamp.data.security.KeystoreStringPreferences(context, "auth_secure", "yandex_music_lite_auth")
        }.getOrElse { context.getSharedPreferences("auth_prefs_fallback", android.content.Context.MODE_PRIVATE) }
}
