package org.tegro.yamp.data.repository

import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.model.UserAccount

/** Simulate Android changing its process-local map before reporting a failed disk write. */
internal class FailingPreferences(private val prefs: SharedPreferences) : SharedPreferences by prefs {
    override fun edit(): SharedPreferences.Editor {
        val editor = prefs.edit()
        return object : SharedPreferences.Editor by editor {
            override fun commit(): Boolean {
                editor.commit()
                return false
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CredentialPersistenceTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val file = "auth_prefs_fallback"
    private val raw = context.getSharedPreferences(file, 0)
    private val visible = "accounts_list_json"
    private val hidden = "debug_hidden_accounts_json"
    private val legacy = "yandex_token"
    private var fail = false
    private val wrapped = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == file && fail) FailingPreferences(raw) else super.getSharedPreferences(name, mode)
    }

    private fun open() = AuthRepositoryImpl(wrapped)

    private fun seed() {
        val repo = open()
        for (i in 1..3) repo.saveOrUpdateAccount(UserAccount(uid = "u$i", token = "fixture$i"))
        assertTrue(repo.removeAccounts(setOf("u3"), keepCredentials = true))
        raw.edit().putString(legacy, "fixture0").commit()
    }

    @Test
    fun unreadableHiddenListCannotConsumeTheVisibleLogin() {
        seed()
        raw.edit().putString(hidden, "[").commit()
        val repo = open()
        val before = raw.all
        assertTrue(repo.accountsReadable)
        assertFalse(repo.removeAccounts(setOf("u1"), keepCredentials = true))
        assertTrue(before == raw.all)
        assertEquals(2, open().allAccounts.value.size)
    }

    @Test
    fun brokenMainListRetriesWithoutReseedingAnOldToken() {
        seed()
        val saved = raw.getString(visible, null)
        raw.edit().putString(visible, "[").commit()
        val before = raw.all
        val repo = open()
        repo.saveToken("fixture4")
        assertFalse(repo.accountsReadable)
        assertTrue(before == raw.all)
        raw.edit().putString(visible, saved).commit()
        repo.saveToken("fixture4")
        repeat(2) {
            val next = open()
            assertEquals(3, next.allAccounts.value.size)
            assertEquals(1, next.hiddenAccounts.value.size)
        }
    }

    @Test
    fun failedLegacySeedRetriesOnlyOnce() {
        raw.edit().putString(legacy, "fixture0").commit()
        fail = true
        assertFalse(open().accountsReadable)
        assertTrue(raw.contains(legacy))
        assertFalse(raw.contains(visible))
        fail = false
        repeat(3) {
            assertEquals(1, open().allAccounts.value.size)
            assertFalse(raw.contains(legacy))
        }
    }

    @Test
    fun failedLoginRemovalHideAndRestoreLeaveBothListsIntact() {
        seed()
        fail = true
        val repo = open()
        val before = raw.all
        assertFalse(repo.recoverToken("fixture4"))
        assertNull(repo.removeAccount("u1"))
        assertFalse(repo.removeAccounts(setOf("u1", "u2"), keepCredentials = false))
        assertFalse(repo.removeAccounts(setOf("u2"), keepCredentials = true))
        assertFalse(repo.restoreHiddenAccount("u3"))
        assertTrue(before == raw.all)
        for (state in listOf(repo, open(), open())) {
            assertEquals(2, state.allAccounts.value.size)
            assertEquals(1, state.hiddenAccounts.value.size)
        }
    }
}
