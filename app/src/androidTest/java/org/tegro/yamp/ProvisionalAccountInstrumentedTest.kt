package org.tegro.yamp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.tegro.yamp.data.repository.AuthRepositoryImpl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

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
        for (name in listOf("auth_secure", "auth_prefs", "auth_prefs_fallback", "accounts", "account_tokens", "account_tokens_plain")) context.deleteSharedPreferences(name)
    }

    @Test
    fun theRealIdReplacesTheProvisionalOneForGood() {
        val auth = AuthRepositoryImpl(context)
        auth.saveToken("y0_instrumentation_fake_token")
        val provisional = auth.getAllAccounts().single()
        assertTrue(provisional.uid.startsWith("temp_"))
        assertFalse(provisional.hasRealUid)

        auth.adoptUid(provisional.copy(uid = "414787002", login = "driver"))

        assertTrue(auth.getAllAccounts().single().hasRealUid)
        assertEquals("one account, not two", listOf("414787002"), auth.getAllAccounts().map { it.uid })

        val afterRestart = AuthRepositoryImpl(context)
        assertEquals(listOf("414787002"), afterRestart.getAllAccounts().map { it.uid })
    }

    @Test
    fun anotherAccountIsLeftAlone() {
        val auth = AuthRepositoryImpl(context)
        auth.saveToken("y0_first")
        val first = auth.getAllAccounts().single()
        auth.adoptUid(first.copy(uid = "1", login = "first"))
        auth.saveToken("y0_second")
        val second = auth.getAllAccounts().last()

        auth.adoptUid(second.copy(uid = "2", login = "second"))

        assertEquals("each record is replaced where it stands", listOf("1", "2"), auth.getAllAccounts().map { it.uid })
    }
}
