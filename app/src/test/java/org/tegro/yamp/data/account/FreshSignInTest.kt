package org.tegro.yamp.data.account

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.repository.AuthRepositoryImpl
import org.tegro.yamp.domain.model.UserAccount

/**
 * Sign-in without an "active account" (Phase 11 step 4). A second account signed in (phone test, 2026-11-15): its My Wave queue
 * never appeared (D63) because nothing noticed it. The session now watches the account list ([newAccounts]) and asks the server
 * about every account that needs it ([AccountStatusRefresher]), whichever one plays.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FreshSignInTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1001", login = "anna", token = "token-anna")
    private val boris = UserAccount(uid = "2002", login = "boris", token = "token-boris")

    @Test
    fun aStartSeesEveryStoredAccountAndASignInSeesTheNewOneOnce() = runTest(UnconfinedTestDispatcher()) {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        auth.saveOrUpdateAccount(boris)

        val seen = mutableListOf<List<String>>()
        newAccounts(auth.allAccounts).onEach { seen += it }.launchIn(backgroundScope)
        assertEquals("a start: every stored account is new to this process", listOf(listOf("1001", "2002")), seen)

        // What the sign-in screen does for a third account
        auth.saveToken("token-rock")
        val provisional = auth.getAllAccounts().last().uid
        assertTrue(provisional.startsWith("temp_"))
        assertEquals("the sign-in is seen, only it", listOf(listOf("1001", "2002"), listOf(provisional)), seen)

        // The server names it; a profile and a Plus answer arrive for the others
        auth.adoptUid(UserAccount(uid = "3003", login = "rock", token = "token-rock"))
        auth.updatePlus("1001", true, 5_000L)
        auth.updateProfile("2002", "boris", "Boris", null)
        assertEquals(
            "the named uid is seen as the provisional one's successor; a Plus or profile update is not a sign-in",
            listOf(listOf("1001", "2002"), listOf(provisional), listOf("3003")), seen
        )
    }

    @Test
    fun anAccountSignedOutAndInAgainIsNewAgain() = runTest(UnconfinedTestDispatcher()) {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        val seen = mutableListOf<List<String>>()
        newAccounts(auth.allAccounts).onEach { seen += it }.launchIn(backgroundScope)

        auth.removeAccount("1001")
        auth.saveOrUpdateAccount(anna)

        assertEquals(listOf(listOf("1001"), listOf("1001")), seen)
    }

    @Test
    fun aStartWithSeveralNamedAccountsRefreshesEachOnce() {
        val gate = StatusRefreshGate()
        val accounts = listOf(anna, boris, UserAccount(uid = "3003", token = "c"))
        val refreshed = mutableListOf<String>()
        // Startup, the profile check, the account entered and a re-entry all ask for every account
        repeat(4) {
            accounts.forEach { account ->
                if (gate.shouldRefresh(account)) {
                    refreshed += account.uid
                    gate.done(account.uid)
                }
            }
        }
        assertEquals(listOf("1001", "2002", "3003"), refreshed)

        val provisional = UserAccount(uid = "temp_1", token = "d")
        assertTrue("a fresh sign-in is always refreshed", gate.shouldRefresh(provisional) && gate.shouldRefresh(provisional))
        gate.forget("2002")
        assertTrue("signed in again after a sign-out: refreshed again", gate.shouldRefresh(boris))
    }

    /** What the server answers, by account token; every request made is recorded. */
    private class Server(val plus: Map<String, Boolean?>) {
        val statusAsked = mutableListOf<String>()
        val plusAsked = mutableListOf<String>()
        val named = mutableListOf<Triple<String, String, String>>()

        fun status(account: UserAccount): StatusReply? {
            statusAsked += account.uid
            val uid = if (account.hasRealUid) account.uid else REAL[account.token] ?: return null
            return StatusReply(StatusAnswer(uid, "login-$uid", "Name $uid", plus[account.token]), avatar = null)
        }

        fun plus(account: UserAccount): Boolean? {
            plusAsked += account.uid
            return plus[account.token]
        }

        companion object {
            val REAL = mapOf("token-new" to "3003", "token-new2" to "4004")
        }
    }

    private fun refresher(auth: AuthRepositoryImpl, server: Server, gate: StatusRefreshGate = StatusRefreshGate()) = AccountStatusRefresher(
        auth = auth,
        gate = gate,
        status = { server.status(it) },
        plus = { server.plus(it) },
        named = { asked, uid, reply -> server.named += Triple(asked.uid, uid, reply.answer.displayName) },
        nowMs = { 9_000L }
    )

    @Test
    fun twoStoredAccountsBothGetTheirStatusAskedAtAStartAndNeitherIsFirstBecauseItIsActive() = runBlocking {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        auth.saveOrUpdateAccount(boris)
        val server = Server(mapOf("token-anna" to true, "token-boris" to false))
        val refresher = refresher(auth, server)

        refresher.refreshAll()
        refresher.refreshAll()

        assertEquals("each is asked once, in the list's order", listOf("1001", "2002"), server.statusAsked)
        assertEquals(listOf("1001", "2002"), server.named.map { it.first })
        assertEquals("Plus is written for each", true, auth.getAllAccounts().first { it.uid == "1001" }.hasPlus)
        assertTrue(auth.getAllAccounts().first { it.uid == "2002" }.plusMissing)
        assertEquals("names and profiles are kept", "Name 1001", auth.getAllAccounts().first { it.uid == "1001" }.displayName)
    }

    @Test
    fun aFailedAnswerForOneAccountLeavesTheOthersTheirTurn() = runBlocking {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        auth.saveOrUpdateAccount(boris)
        val asked = mutableListOf<String>()
        val refresher = AccountStatusRefresher(
            auth = auth,
            gate = StatusRefreshGate(),
            status = { account ->
                asked += account.uid
                if (account.uid == "1001") null else StatusReply(StatusAnswer(account.uid, "boris", "Boris", true), null)
            },
            plus = { null },
            named = { _, _, _ -> }
        )

        refresher.refreshAll()
        assertEquals(listOf("1001", "2002"), asked)
        refresher.refreshAll()
        assertEquals("the one with no answer is asked again, the other is not", listOf("1001", "2002", "1001"), asked)
    }

    @Test
    fun plusIsAskedOfEveryNamedAccountTheSameWayWhateverPlays() = runBlocking {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        auth.saveOrUpdateAccount(boris)
        auth.saveOrUpdateAccount(UserAccount(uid = "5005", login = "silent", token = "token-silent"))
        val server = Server(mapOf("token-anna" to true, "token-boris" to false, "token-silent" to null))

        refresher(auth, server).askPlusOfAll()

        assertEquals(listOf("1001", "2002", "5005"), server.plusAsked)
        assertEquals(emptyList<String>(), server.statusAsked)
        assertEquals(true, auth.getAllAccounts().first { it.uid == "1001" }.hasPlus)
        assertTrue(auth.getAllAccounts().first { it.uid == "2002" }.plusMissing)
        assertEquals("an unclear answer keeps what was known", 0L, auth.getAllAccounts().first { it.uid == "5005" }.plusCheckedAt)
    }

    @Test
    fun aProvisionalAccountsUidIsAdoptedInPlaceAndTheSessionIsToldTheNewName() = runBlocking {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        auth.saveToken("token-new")
        auth.saveOrUpdateAccount(boris)
        val provisional = auth.getAllAccounts().first { it.token == "token-new" }.uid
        val server = Server(mapOf("token-anna" to true, "token-new" to true, "token-boris" to true))
        val gate = StatusRefreshGate()

        refresher(auth, server, gate).refreshAll()

        assertEquals("the real uid took the provisional record's place", listOf("1001", "3003", "2002"), auth.getAllAccounts().map { it.uid })
        assertTrue(server.named.contains(Triple(provisional, "3003", "Name 3003")))
        assertEquals("token-new", auth.getAllAccounts().first { it.uid == "3003" }.token)
        assertTrue("and it is not asked again", !gate.shouldRefresh(auth.getAllAccounts().first { it.uid == "3003" }))
    }

    @Test
    fun aPlusRecheckOfAProvisionalAccountAsksItsStatusSoItIsNamedTooAndTheNamedOnesOnlyTheirPlus() = runBlocking {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        auth.saveToken("token-new")
        val server = Server(mapOf("token-anna" to false, "token-new" to true))

        refresher(auth, server).askPlusOfAll()

        assertEquals(listOf("1001"), server.plusAsked)
        assertEquals(1, server.statusAsked.size)
        assertEquals(listOf("1001", "3003"), auth.getAllAccounts().map { it.uid })
    }

    @Test
    fun anAnswerForAnAccountThatSignedOutMeanwhileIsDroppedAndNothingIsToldToTheSession() = runBlocking {
        val auth = AuthRepositoryImpl(context)
        auth.saveOrUpdateAccount(anna)
        val server = Server(mapOf("token-anna" to true))
        val refresher = AccountStatusRefresher(
            auth = auth,
            gate = StatusRefreshGate(),
            status = { account ->
                auth.removeAccount(account.uid)
                server.status(account)
            },
            plus = { null },
            named = { asked, uid, reply -> server.named += Triple(asked.uid, uid, reply.answer.displayName) }
        )

        refresher.refreshAll()

        assertEquals(emptyList<UserAccount>(), auth.getAllAccounts())
        assertEquals(emptyList<Triple<String, String, String>>(), server.named)
    }
}
