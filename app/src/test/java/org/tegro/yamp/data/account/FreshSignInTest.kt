package org.tegro.yamp.data.account

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.cache.CacheKeyMigration
import org.tegro.yamp.data.repository.AuthRepositoryImpl
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FreshSignInTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1001", login = "anna", token = "token-anna")

    @Test
    fun twoPendingSignInsAdoptOnlyTheirOwnUidEvenWhenAnswersArriveInReverse() = runTest(UnconfinedTestDispatcher()) {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        val authorized = mutableListOf<Boolean>()
        val additions = mutableListOf<UserAccount>()
        auth.isAuthorized().onEach { authorized += it }.launchIn(backgroundScope)
        loginAdditions(auth).onEach { additions += it }.launchIn(backgroundScope)
        auth.saveToken("second")
        auth.saveToken("third")
        auth.saveToken("second")
        val pending = additions.filterNot { it.hasRealUid }
        assertEquals(2, pending.map { it.uid }.distinct().size)
        assertEquals(listOf(true), authorized)
        val moves = mutableListOf<Pair<String, String>>()
        val keys = object : CacheKeyMigration {
            override suspend fun ensure() = Unit
            override suspend fun adoptRealUid(provisional: UserAccount, uid: String) {
                assertTrue(auth.getAllAccounts().contains(provisional))
                moves += provisional.uid to uid
            }
        }
        for ((user, uid) in pending.zip(listOf("2", "3")).reversed()) {
            val session = auth.session(user.accountId())!!
            val answer = StatusAnswer(uid, null, uid, null)
            assertEquals(uid, AccountStatusWriter.accept(auth, keys, user, session, answer, null))
            assertNull(AccountStatusWriter.accept(auth, keys, user, session, answer, null))
        }
        assertEquals(listOf(pending[1].uid to "3", pending[0].uid to "2"), moves)
        assertEquals(listOf("1001", "2", "3"), auth.getAllAccounts().map { it.uid })
        assertEquals(listOf("token-anna", "second", "third"), auth.getAllAccounts().map { it.token })
        assertEquals(auth.getAllAccounts(), AuthRepositoryImpl(context).getAllAccounts())
    }

    @Test
    fun signingInAgainMergesTheDuplicateWithoutLosingProfileOrOrder() = runTest {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna.copy(hasPlus = true, plusCheckedAt = 123))
        auth.saveOrUpdateAccount(UserAccount(uid = "2", token = "second"))
        auth.saveToken("new")
        val pending = auth.getAllAccounts().single { !it.hasRealUid }
        val answer = StatusAnswer(anna.uid, null, "", null)
        AccountStatusWriter.accept(auth, CacheKeyMigration.None, pending, auth.session(pending.accountId())!!, answer, null)
        assertEquals(listOf("1001", "2"), auth.getAllAccounts().map { it.uid })
        assertEquals("new", auth.token(anna.accountId()))
        assertTrue(auth.getAllAccounts().first().hasPlus)
        assertEquals("anna", auth.getAllAccounts().first().login)
    }
}
