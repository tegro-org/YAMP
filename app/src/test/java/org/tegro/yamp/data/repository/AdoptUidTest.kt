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
 * Sign-in and the server naming a provisional account (Phase 11 step 4): the sign-in screen stores the token as a provisional
 * record at the end of the list, and the real uid replaces that record where it stands. No account becomes "active" by any
 * of it; no other account is touched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AdoptUidTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1001", login = "anna", token = "token-anna")
    private val boris = UserAccount(uid = "3003", login = "boris", token = "token-boris")
    private val named = UserAccount(uid = "2002", login = "rock", displayName = "Rock", token = "token-new")

    /** Without the last-used time: it is stored only when it differs from "now", so it is not a stable value to compare. */
    private fun List<UserAccount>.stable() = map { it.copy(lastActiveTimestamp = 0L) }

    private fun store(): AuthRepositoryImpl {
        val auth = AuthRepositoryImpl(context)
        auth.getAllAccounts().forEach { auth.removeAccount(it.uid) }
        return auth
    }

    @Test
    fun aSignInIsAProvisionalRecordAtTheEndAndTouchesNothingElse() {
        val auth = store()
        auth.saveOrUpdateAccount(anna)
        auth.saveOrUpdateAccount(boris)
        val before = auth.getAllAccounts()

        auth.saveToken("token-new")

        val after = auth.getAllAccounts()
        assertEquals(before, after.take(2))
        val provisional = after.last()
        assertTrue(provisional.uid.startsWith("temp_"))
        assertEquals("token-new", provisional.token)
        assertEquals("token-new", auth.token(org.tegro.yamp.domain.account.AccountId.yandex(provisional.uid)))
    }

    @Test
    fun theSameTokenSignedInAgainAddsNothing() {
        val auth = store()
        auth.saveToken("token-new")
        val once = auth.getAllAccounts()

        auth.saveToken("token-new")
        auth.saveToken("  ")

        assertEquals(once, auth.getAllAccounts())
    }

    @Test
    fun aNamedProvisionalRecordIsReplacedWhereItIsAndNoOtherAccountIsTouched() {
        val auth = store()
        auth.saveOrUpdateAccount(anna)
        auth.saveToken("token-new")
        auth.saveOrUpdateAccount(boris)
        val provisional = auth.getAllAccounts().first { it.token == "token-new" }
        val annaBefore = auth.getAllAccounts().first { it.uid == anna.uid }
        val borisBefore = auth.getAllAccounts().first { it.uid == boris.uid }

        auth.adoptUid(named)

        assertEquals(listOf(anna.uid, named.uid, boris.uid), auth.getAllAccounts().map { it.uid })
        assertTrue("the provisional record is gone", auth.getAllAccounts().none { it.uid == provisional.uid })
        assertEquals("token-new", auth.getAllAccounts().single { it.uid == named.uid }.token)
        assertEquals(annaBefore, auth.getAllAccounts().first { it.uid == anna.uid })
        assertEquals(borisBefore, auth.getAllAccounts().first { it.uid == boris.uid })
        assertEquals("after a restart too", auth.getAllAccounts().stable(), AuthRepositoryImpl(context).getAllAccounts().stable())
    }

    @Test
    fun aSoleProvisionalAccountBecomesItsRealUid() {
        val auth = store()
        auth.saveToken("token-new")

        auth.adoptUid(named)

        assertEquals(listOf(named.uid), auth.getAllAccounts().map { it.uid })
        assertEquals("token-new", auth.getAllAccounts().single().token)
    }

    @Test
    fun aReSignInToAKnownUidReplacesItsRecordInPlace() {
        val auth = store()
        auth.saveOrUpdateAccount(anna.copy(hasPlus = true, plusCheckedAt = 5_000L, displayName = "Anna"))
        auth.saveOrUpdateAccount(boris)
        auth.saveToken("token-anna-2")

        // The server says the new token is Anna's: her record keeps its place and gets the new token
        auth.adoptUid(UserAccount(uid = anna.uid, login = "anna", token = "token-anna-2"))

        assertEquals(listOf(anna.uid, boris.uid), auth.getAllAccounts().map { it.uid })
        val replaced = auth.getAllAccounts().first()
        assertEquals("token-anna-2", replaced.token)
        assertEquals("what was known about her stays", "Anna", replaced.displayName)
        assertTrue(replaced.hasPlus)
        assertEquals("the other account is untouched", boris, auth.getAllAccounts().last())
    }
}
