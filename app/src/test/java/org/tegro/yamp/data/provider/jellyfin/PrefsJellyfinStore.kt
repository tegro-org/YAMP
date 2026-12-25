package org.tegro.yamp.data.provider.jellyfin

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A store over one preferences file, for the tests of what uses accounts; the app's storage is tested by `AccountVaultTest`. */
@Suppress("TestFunctionName")
fun JellyfinAccountStore(prefs: () -> SharedPreferences): JellyfinAccountStore = JellyfinAccountStore(PrefsBackend(prefs()))

private class PrefsBackend(private val prefs: SharedPreferences) : JellyfinAccountBackend {
    private val serializer = ListSerializer(JellyfinAccount.serializer())

    override val accounts = MutableStateFlow(
        prefs.getString(KEY, null)?.let { Json.decodeFromString(serializer, it) }.orEmpty()
    )

    override fun save(accounts: List<JellyfinAccount>): Boolean {
        prefs.edit { putString(KEY, Json.encodeToString(serializer, accounts)) }
        this.accounts.value = accounts
        return true
    }

    private companion object {
        const val KEY = "test_jellyfin_accounts"
    }
}
