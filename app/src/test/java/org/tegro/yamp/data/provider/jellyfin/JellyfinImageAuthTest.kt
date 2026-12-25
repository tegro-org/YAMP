package org.tegro.yamp.data.provider.jellyfin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import java.io.IOException

/** R2-10: a cover is asked for with its owner's token, and the token goes to that server's item images only. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class JellyfinImageAuthTest {
    private fun account(user: String, token: String, url: String = "https://jf.example/base") = JellyfinAccount(
        serverUrl = url, serverId = "srv", serverName = "Home", userId = user, userName = user, token = token
    )

    private val anna = account("anna", "t-anna")
    private val boris = account("boris", "t-boris")
    private val locks = kotlinx.coroutines.flow.MutableStateFlow(emptyMap<AccountId, AccountLock>())
    private val store = JellyfinAccountStore(object : JellyfinAccountBackend {
        override val accounts = kotlinx.coroutines.flow.MutableStateFlow(listOf(anna, boris))
        override val locks = this@JellyfinImageAuthTest.locks
        override fun save(accounts: List<JellyfinAccount>) = true
    })

    private val sent = mutableListOf<Request>()
    private val client = OkHttpClient.Builder()
        .addInterceptor(
            JellyfinImageAuth(
                store,
                JellyfinClients(OkHttpClient(), store, ApplicationProvider.getApplicationContext<Context>())
            )
        )
        .addInterceptor { chain ->
            sent += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("").body("".toResponseBody()).build()
        }
        .build()

    private val image = "https://jf.example/base/Items/1/Images/Primary?tag=a"

    private fun tokenFor(url: String, owner: AccountId?): String? {
        val request = Request.Builder().url(url).apply { CoverOwner.headerValue(owner)?.let { header(CoverOwner.HEADER, it) } }.build()
        client.newCall(request).execute().close()
        assertNull("the owner's name never leaves the device", sent.last().header(CoverOwner.HEADER))
        return sent.last().header("Authorization")
    }

    @Test
    fun theOwnersTokenIsUsedAndWithNoOwnerTheServersFirstUser() {
        assertTrue(tokenFor(image, boris.id)!!.contains("t-boris"))
        assertTrue(tokenFor(image, null)!!.contains("t-anna"))
        assertTrue(tokenFor(image, AccountId.jellyfin("srv", "gone"))!!.contains("t-anna"))
    }

    @Test
    fun anotherPathSchemePortOrHostGetsNoToken() {
        for (url in listOf(
            "https://jf.example/base/Users/Me",
            "https://jf.example/Items/1/Images/Primary",
            "https://jf.example/other/Items/1/Images/Primary",
            "http://jf.example/base/Items/1/Images/Primary",
            "https://jf.example:8443/base/Items/1/Images/Primary",
            "https://evil.example/base/Items/1/Images/Primary"
        )) assertNull(url, tokenFor(url, boris.id))
    }

    @Test
    fun aLockedOwnerAsksNothingAndNoOtherTokenStandsIn() {
        locks.value = mapOf(boris.id to AccountLock.REJECTED)
        assertTrue(runCatching { tokenFor(image, boris.id) }.exceptionOrNull() is IOException)
        assertTrue(sent.isEmpty())
        // With no owner the user that can be used is asked
        assertTrue(tokenFor(image, null)!!.contains("t-anna"))
    }
}
