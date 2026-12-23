package org.tegro.yamp.data.provider.jellyfin

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.account.AccountId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JellyfinAccountStoreTest {

    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("jellyfin_test", Context.MODE_PRIVATE)

    private fun account(server: String = "srv1", user: String = "u1", token: String = "t1") = JellyfinAccount(
        serverUrl = "https://music.example.org", serverId = server, serverName = "Home Media", serverVersion = "10.10.3",
        userId = user, userName = "alex", token = token
    )

    @Test
    fun failedChangesPreserveTheSavedUserAndReportedVersion() {
        val original = account()
        assertTrue(JellyfinAccountStore { prefs }.add(original))
        val before = prefs.all
        val store = JellyfinAccountStore { org.tegro.yamp.data.repository.FailingPreferences(prefs) }
        assertFalse(store.add(account(user = "u2")))
        assertFalse(store.updateServerVersion(original.id, "11", 5))
        assertNull(store.remove(original.id))
        assertTrue(before == prefs.all)
        assertEquals(listOf(original.id), store.accounts.value.map { it.id })
        assertEquals(original.serverVersion, JellyfinAccountStore { prefs }.account(original.id)?.serverVersion)
    }

    @Test
    fun oneServerAndUserIsOneAccountASecondSignInIsRefused() {
        val store = JellyfinAccountStore { prefs }
        assertTrue(store.add(account()))
        assertFalse(store.add(account(token = "t2")))
        assertEquals(1, store.accounts.value.size)
        assertEquals("t1", store.token(AccountId.jellyfin("srv1", "u1")))
        // The same user name on another server, or another user on this one, is another account (D78)
        assertTrue(store.add(account(server = "srv2")))
        assertTrue(store.add(account(user = "u2")))
        assertEquals(3, store.accounts.value.size)
    }

    @Test
    fun temporaryStorageFailureRecoversBothTheOriginalAndAddedAccount() {
        val existing = account()
        assertTrue(JellyfinAccountStore { prefs }.add(existing))
        var accessible = false
        val store = JellyfinAccountStore { prefs.takeIf { accessible } }
        assertFalse(store.accountsReadable)
        assertFalse(store.add(account(user = "u2")))
        accessible = true
        assertTrue(store.add(account(user = "u2")))
        assertEquals(existing, store.account(existing.id))
        assertEquals(2, store.accounts.value.size)
    }

    @Test
    fun unreadableLoginsAreNotOverwrittenByANewSignIn() {
        prefs.edit().putString("jellyfin_accounts_json", "incomplete").commit()
        val store = JellyfinAccountStore { prefs }
        assertFalse(store.accountsReadable)
        assertFalse(store.add(account()))
        assertEquals("incomplete", prefs.getString("jellyfin_accounts_json", null))
    }

    @Test
    fun accountsSurviveARestartAndSignOutDropsTheToken() {
        JellyfinAccountStore { prefs }.add(account())
        val reopened = JellyfinAccountStore { prefs }
        val id = AccountId.jellyfin("srv1", "u1")
        assertEquals("alex · Home Media", reopened.account(id)?.label)
        assertEquals("jellyfin:srv1/u1", reopened.accounts.value.single().id.value)
        reopened.remove(id)
        assertNull(JellyfinAccountStore { prefs }.token(id))
    }
}
