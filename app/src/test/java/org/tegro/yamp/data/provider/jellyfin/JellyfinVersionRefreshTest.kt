package org.tegro.yamp.data.provider.jellyfin

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.provider.jellyfin.JellyfinApiFactory
import org.tegro.yamp.provider.jellyfin.JellyfinClientInfo
import org.tegro.yamp.provider.jellyfin.JellyfinLibrary
import org.tegro.yamp.provider.jellyfin.JellyfinListCache
import org.tegro.yamp.provider.jellyfin.JellyfinMappers
import org.tegro.yamp.provider.jellyfin.JellyfinPlaylistEditor
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import java.io.IOException

/** The stored server version that gates playlist editing: read again when blank or older than a day (never blocks). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JellyfinVersionRefreshTest {
    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("jellyfin_version_test", Context.MODE_PRIVATE)
    private val store = JellyfinAccountStore { prefs }
    private var clock = 10 * DAY
    // Unconfined: the background read runs inline, so each test sees its result at once
    private val refresh = JellyfinVersionRefresh(store, CoroutineScope(Dispatchers.Unconfined)) { clock }

    private fun signIn(version: String, at: Long = 0L): JellyfinAccount {
        store.accounts.value.forEach { store.remove(it.id) }
        val account = JellyfinAccount(
            serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media", serverVersion = version,
            serverVersionAt = at, userId = "u1", userName = "alex", token = "t1"
        )
        store.add(account)
        return account
    }

    /** The editor the registry builds: the version is read from the store at every call. */
    private fun editorOf(account: JellyfinAccount): JellyfinPlaylistEditor {
        val api = JellyfinApiFactory.create(OkHttpClient(), account.serverUrl, JellyfinClientInfo("YAMP", "Phone", "dev", "1")) { null }
        val cache = object : JellyfinListCache {
            override suspend fun get(key: String): String? = null
            override suspend fun put(key: String, json: String) {}
        }
        val lib = JellyfinLibrary(api, account.userId, JellyfinMappers(JellyfinRefs(account.serverId), account.serverUrl + "/"), cache)
        return JellyfinPlaylistEditor(lib) { store.account(account.id)?.serverVersion }
    }

    @Test
    fun aBlankVersionIsReadAndEditingBecomesAvailable() {
        val account = signIn(version = "")
        val editor = editorOf(account)
        assertTrue("blank: read-only until read", editor.supports.isEmpty())

        refresh.ifStale(account.id) { "12.4.0" }

        assertEquals(PlaylistOp.entries.toSet(), editor.supports)
        assertEquals("12.4.0", store.account(account.id)!!.serverVersion)
        assertEquals(clock, store.account(account.id)!!.serverVersionAt)
        assertEquals("12.4.0", JellyfinAccountStore { prefs }.account(account.id)!!.serverVersion)
    }

    @Test
    fun aFailedReadChangesNothingAndTheNextOneTriesAgain() {
        val account = signIn(version = "")

        refresh.ifStale(account.id) { throw IOException("no route") }
        refresh.ifStale(account.id) { null }
        refresh.ifStale(account.id) { "  " }
        assertEquals(account, store.account(account.id))

        refresh.ifStale(account.id) { "10.9.11" }
        assertEquals("10.9.11", store.account(account.id)!!.serverVersion)
    }

    @Test
    fun aRecentValidVersionIsNotReadAgain() {
        val account = signIn(version = "12.4.0", at = clock - DAY / 2)
        var asked = false

        refresh.ifStale(account.id) { asked = true; "12.5.0" }

        assertFalse(asked)
        assertEquals(account, store.account(account.id))
    }

    @Test
    fun aVersionOlderThanADayOrOfUnknownAgeIsReadAgain() {
        listOf(clock - DAY - 1, 0L).forEach { at ->
            val account = signIn(version = "10.8.13", at = at)

            refresh.ifStale(account.id) { "10.10.3" }

            assertEquals("$at", "10.10.3", store.account(account.id)!!.serverVersion)
            assertEquals(clock, store.account(account.id)!!.serverVersionAt)
        }
    }

    @Test
    fun aStaleVersionStaysWhenTheReadFails() {
        val account = signIn(version = "10.8.13", at = 0L)

        refresh.ifStale(account.id) { throw IOException("offline") }

        assertEquals(account, store.account(account.id))
    }

    @Test
    fun anAccountSignedOutMeanwhileIsNotBroughtBack() {
        val account = signIn(version = "")

        refresh.ifStale(account.id) { store.remove(account.id); "12.4.0" }

        assertTrue(store.accounts.value.isEmpty())
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
