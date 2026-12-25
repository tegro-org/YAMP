package org.tegro.yamp.data.account

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.tegro.yamp.data.network.AccountLockInterceptor
import org.tegro.yamp.domain.account.AccountId
import java.io.IOException

/** The lock's two edges (docs/credential-storage.md §3): when a token is taken as rejected, and no request while locked. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class SignInAgainTest {
    private val anna = AccountId.yandex("1")

    private var token: String? = "t1"
    private val marks = mutableListOf<Boolean>()
    private var asked = 0

    private fun rejection(answer: Int?, stored: List<AccountId> = emptyList()) = TokenRejection(
        tokenOf = { token },
        probe = { _, _ -> asked++; answer },
        mark = { _, value -> marks += value },
        rejected = { stored },
        scope = CoroutineScope(Dispatchers.Unconfined)
    )

    @Test
    fun a401ThatTheConfirmingCallRepeatsLocks() = runBlocking {
        rejection(401).onUnauthorized(anna, "t1").join()
        assertEquals(listOf(true), marks)
    }

    @Test
    fun oneRefusalAloneAndOtherAnswersDoNotLock() = runBlocking {
        for (answer in listOf(200, 403, 451, 500, null)) rejection(answer).onUnauthorized(anna, "t1").join()
        assertEquals(emptyList<Boolean>(), marks)
    }

    @Test
    fun aTokenReplacedMeanwhileIsNotTheRefusedOne() = runBlocking {
        token = "t2"
        rejection(401).onUnauthorized(anna, "t1").join()
        assertEquals(emptyList<Boolean>(), marks)
    }

    @Test
    fun aRejectedAccountIsAskedOncePerStartAndAnAnswerClearsTheMark() = runBlocking {
        val check = rejection(200, stored = listOf(anna))
        check.recheck().join()
        check.recheck().join()
        assertEquals(1, asked)
        assertEquals(listOf(false), marks)
    }

    @Test
    fun aRejectedAccountStaysSoWithoutAClearAnswer() = runBlocking {
        for (answer in listOf(401, null, 500)) rejection(answer, stored = listOf(anna)).recheck().join()
        assertEquals(emptyList<Boolean>(), marks)
    }

    private var locked = false
    private var code = 200
    private var sentRequests = 0
    private val refused = mutableListOf<String>()

    private val client = OkHttpClient.Builder()
        .addInterceptor(AccountLockInterceptor({ locked }, { token }, { it.host == "api.example" }, { refused += it }))
        .addInterceptor { chain ->
            sentRequests++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("").body("".toResponseBody()).build()
        }
        .build()

    private fun get(url: String) = client.newCall(Request.Builder().url(url).build()).execute().use { it.code }

    @Test
    fun aLockedAccountMakesNoRequest() {
        locked = true
        assertTrue(runCatching { get("https://api.example/a") }.exceptionOrNull() is IOException)
        assertEquals(0, sentRequests)
    }

    @Test
    fun onlyThe401OfTheServiceItselfIsReported() {
        code = 401
        get("https://media.example/a")
        assertTrue(refused.isEmpty())
        get("https://api.example/a")
        assertEquals(listOf("t1"), refused)
        code = 403
        get("https://api.example/a")
        assertEquals(1, refused.size)
    }

    @Test
    fun anUnlockedKeyIsReportedOnce() = runBlocking {
        val seen = unlockedAccounts(flowOf(setOf("a", "b"), setOf("b"), setOf("b"), emptySet(), setOf("a"))).toList()
        assertEquals(listOf(setOf("a"), setOf("b")), seen)
        assertFalse(SignInGate.None.locks(anna))
    }
}
