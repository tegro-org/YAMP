package org.tegro.yamp.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.model.UserAccount

/**
 * The server names an account that was stored under a provisional uid (Phase 11 step 3: `resolveUid` no longer switches the
 * active account). The record is replaced where it is; only an account that already was the active one stays so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AdoptUidTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1001", login = "anna", token = "token-anna")
    private val named = UserAccount(uid = "2002", login = "rock", displayName = "Rock", token = "token-new")

    private fun store(): AuthRepositoryImpl {
        val auth = AuthRepositoryImpl(context)
        auth.getAllAccounts().forEach { auth.removeAccount(it.uid) }
        return auth
    }

    @Test
    fun anotherAccountsUidBeingNamedDoesNotMakeItTheActiveOne() {
        val auth = store()
        auth.saveToken("token-new") // a provisional record, the active one for the moment
        val provisional = auth.getActiveAccount()!!
        auth.saveOrUpdateAccount(anna) // the user's other account becomes the active one
        assertEquals(anna.uid, auth.getActiveAccount()?.uid)
        val usedAt = auth.getAllAccounts().single { it.uid == provisional.uid }.lastActiveTimestamp

        auth.adoptUid(named)

        assertEquals("the active account stays", anna.uid, auth.getActiveAccount()?.uid)
        assertEquals("token-anna", auth.getToken())
        assertTrue("the provisional record is gone", auth.getAllAccounts().none { it.uid == provisional.uid })
        val adopted = auth.getAllAccounts().single { it.uid == named.uid }
        assertEquals("token-new", adopted.token)
        assertEquals("its last-used time is not touched", usedAt, adopted.lastActiveTimestamp)
        assertEquals(listOf(anna.uid, named.uid).sorted(), auth.getAllAccounts().map { it.uid }.sorted())
    }

    @Test
    fun theActiveProvisionalAccountStaysActiveUnderItsRealUid() {
        val auth = store()
        auth.saveToken("token-new")

        auth.adoptUid(named)

        assertEquals(named.uid, auth.getActiveAccount()?.uid)
        assertEquals("token-new", auth.getToken())
        assertEquals(listOf(named.uid), auth.getAllAccounts().map { it.uid })
    }
}
