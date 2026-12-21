package org.tegro.yamp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import org.tegro.yamp.data.repository.AuthRepositoryImpl
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.widget.WidgetDependencies
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

internal val instrumentedAccountId = AccountId.yandex("900009999")

/** Offline fixtures need a known UID: a provisional login is not a usable catalogue account. */
internal fun seedInstrumentedAccount(context: android.content.Context) {
    val auth = EntryPointAccessors.fromApplication(context.applicationContext, WidgetDependencies::class.java).authRepository()
    check(auth.getAllAccounts().isEmpty()) { "Run with an isolated test installation" }
    auth.saveOrUpdateAccount(UserAccount(uid = instrumentedAccountId.id, login = "YAMP-test", token = "y0_instrumentation_fake_token"))
}

/**
 * Right after sign-in an account has a provisional id, and the server refuses it in a playlist's address.
 * The real id replaces it, in the real encrypted storage. Note: wipes the app's auth storage.
 */
@RunWith(AndroidJUnit4::class)
class ProvisionalAccountInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    @After
    fun wipe() {
        for (name in listOf("auth_secure", "auth_prefs", "auth_prefs_fallback")) context.deleteSharedPreferences(name)
    }

    @Test
    fun theRealIdReplacesTheProvisionalOneForGood() {
        val auth = AuthRepositoryImpl(context)
        auth.saveToken("y0_instrumentation_fake_token")
        val provisional = auth.getAllAccounts().single()
        assertTrue(provisional.uid.startsWith("temp_"))
        assertFalse(provisional.hasRealUid)

        auth.saveOrUpdateAccount(provisional.copy(uid = "414787002", login = "driver"))

        assertEquals("414787002", auth.getAllAccounts().single().uid)
        assertTrue(auth.getAllAccounts().single().hasRealUid)
        assertEquals("one account, not two", listOf("414787002"), auth.getAllAccounts().map { it.uid })

        val afterRestart = AuthRepositoryImpl(context)
        assertEquals("414787002", afterRestart.getAllAccounts().single().uid)
        assertEquals(listOf("414787002"), afterRestart.getAllAccounts().map { it.uid })
    }

    @Test
    fun anotherAccountIsLeftAlone() {
        val auth = AuthRepositoryImpl(context)
        auth.saveToken("y0_first")
        val first = auth.getAllAccounts().single()
        auth.saveOrUpdateAccount(first.copy(uid = "1", login = "first"))
        auth.saveToken("y0_second")
        val second = auth.getAllAccounts().single { !it.hasRealUid }

        auth.saveOrUpdateAccount(second.copy(uid = "2", login = "second"))

        assertEquals(setOf("1", "2"), auth.getAllAccounts().map { it.uid }.toSet())
        assertEquals("y0_first", auth.getAllAccounts().single { it.uid == "1" }.token)
    }
}
