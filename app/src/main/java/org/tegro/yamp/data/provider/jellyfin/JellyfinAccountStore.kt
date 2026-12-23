package org.tegro.yamp.data.provider.jellyfin

import android.content.Context
import android.content.SharedPreferences
import org.tegro.yamp.data.security.commitCredentials
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.tegro.yamp.data.security.KeystoreStringPreferences
import org.tegro.yamp.domain.account.AccountId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The signed-in Jellyfin accounts, tokens included, in an encrypted store of their own (§5: like the Yandex
 * tokens, `KeystoreStringPreferences`). One server + user is one account: a second sign-in of the same pair is
 * refused (D78).
 */
open class JellyfinAccountStore internal constructor(private val prefs: () -> SharedPreferences?) {

    private var recovered: SharedPreferences? = null
    private fun storage() = recovered ?: prefs()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = ListSerializer(JellyfinAccount.serializer())
    @Volatile
    var accountsReadable: Boolean
        private set
    private val _accounts: MutableStateFlow<List<JellyfinAccount>>

    init {
        val initial = read()
        accountsReadable = initial != null
        _accounts = MutableStateFlow(initial.orEmpty())
    }

    @Synchronized
    fun retryDirectory(): Boolean {
        if (accountsReadable) return true
        val recovered = read() ?: return false
        accountsReadable = true
        _accounts.value = recovered
        return true
    }

    /** In the order they were added. */
    val accounts: StateFlow<List<JellyfinAccount>> = _accounts.asStateFlow()

    fun account(id: AccountId): JellyfinAccount? = _accounts.value.firstOrNull { it.id == id }

    fun token(id: AccountId): String? = account(id)?.token

    /** Adds [account]; false (nothing stored) when the same server + user is already signed in. */
    @Synchronized
    fun add(account: JellyfinAccount): Boolean {
        if (!retryDirectory() || _accounts.value.any { it.id == account.id }) return false
        return write(_accounts.value + account)
    }

    /** Only the confirmed sign-in flow calls this. Retry once more before switching stores. */
    @Synchronized
    internal fun recover(account: JellyfinAccount): Boolean {
        if (retryDirectory()) return add(account)
        val list = listOf(account)
        recovered = recoverDirectory(KEY, json.encodeToString(serializer, list)) ?: return false
        accountsReadable = true
        _accounts.value = list
        return true
    }

    protected open fun recoverDirectory(key: String, value: String): SharedPreferences? = null

    /** Stores the server's [version] read at [at]; false when the account is gone (signed out meanwhile). */
    @Synchronized
    fun updateServerVersion(id: AccountId, version: String, at: Long): Boolean {
        if (_accounts.value.none { it.id == id }) return false
        return write(_accounts.value.map { if (it.id == id) it.copy(serverVersion = version, serverVersionAt = at) else it })
    }

    /** Removes [id] with its token; the removed record, or null when it was not there. */
    @Synchronized
    fun remove(id: AccountId): JellyfinAccount? {
        val gone = account(id) ?: return null
        return gone.takeIf { write(_accounts.value.filterNot { it.id == id }) }
    }

    private fun read(): List<JellyfinAccount>? {
        val storage = storage() ?: return null
        if (!storage.contains(KEY)) return emptyList()
        val raw = storage.getString(KEY, null) ?: return null
        return try {
            json.decodeFromString(serializer, raw)
        } catch (_: kotlinx.serialization.SerializationException) {
            android.util.Log.e("JellyfinAccountStore", "Unreadable account directory; leaving it intact")
            null
        }
    }

    private fun write(accounts: List<JellyfinAccount>): Boolean {
        val value = if (accounts.isEmpty()) null else json.encodeToString(serializer, accounts)
        if (storage()?.commitCredentials(mapOf(KEY to value)) != true) return false
        _accounts.value = accounts
        return true
    }

    private companion object {
        const val KEY = "jellyfin_accounts_json"
    }
}

/** The app's store: the Keystore-encrypted preferences; plain ones only where the Keystore is broken (as for Yandex). */
@Singleton
class KeystoreJellyfinAccountStore @Inject constructor(@ApplicationContext context: Context) :
    JellyfinAccountStore(lazyPrefs(context)) {

    private val recovery = org.tegro.yamp.data.security.RecoveredLogins(context, "jellyfin_recovered")

    override fun recoverDirectory(key: String, value: String) =
        runCatching { recovery.start(key, value) }.getOrNull()

    private companion object {
        const val FILE = "jellyfin_secure"
        const val FALLBACK_FILE = "jellyfin_prefs_fallback"
        const val ALIAS = "yamp_jellyfin_accounts"

        fun lazyPrefs(context: Context): () -> SharedPreferences? {
            val recovery = org.tegro.yamp.data.security.RecoveredLogins(context, "jellyfin_recovered")
            var opened: SharedPreferences? = null
            return {
                if (recovery.exists) {
                    opened ?: runCatching { recovery.open() }.getOrNull()?.also { opened = it }
                } else opened ?: run {
                    val secure = runCatching { KeystoreStringPreferences(context, FILE, ALIAS) }.getOrNull()
                    val saved = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).contains("jellyfin_accounts_json")
                    // Never mask a temporarily inaccessible encrypted directory with an empty fallback.
                    (secure ?: if (saved) null else context.getSharedPreferences(FALLBACK_FILE, Context.MODE_PRIVATE))
                        .also { opened = it }
                }
            }
        }
    }
}
