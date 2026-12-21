package org.tegro.yamp.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.tegro.yamp.data.account.RemovedAccounts
import org.tegro.yamp.data.security.KeystoreStringPreferences
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID
import javax.inject.Inject

/** Yandex logins in insertion order. The user-visible, cross-service order lives in SignedInAccounts. */
class AuthRepositoryImpl @Inject constructor(context: Context) : AuthRepository {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
    private val appContext = context.applicationContext
    private var prefs = createSecurePreferences(appContext)
    private val removedAccounts = RemovedAccounts(context)
    override val removedAccountNames: StateFlow<Map<String, String>> get() = removedAccounts.names
    override fun rememberRemovedAccount(key: String, name: String) = removedAccounts.remember(key, name)
    override fun forgetRemovedAccount(key: String) = removedAccounts.forget(key)

    private val sessions = mutableMapOf<AccountId, Any>()
    private val stored = MutableStateFlow<List<UserAccount>>(emptyList())
    override val allAccounts = stored.asStateFlow()
    private val hidden = MutableStateFlow(readAccounts(KEY_HIDDEN_ACCOUNTS_JSON).orEmpty())
    override val hiddenAccounts = hidden.asStateFlow()
    @Volatile
    override var accountsReadable: Boolean
        private set

    init {
        val accounts = loadAccounts()
        accountsReadable = accounts != null
        if (accounts != null) publish(accounts)
    }

    @Synchronized
    override fun session(account: AccountId): Any? = sessions[account]

    private fun publish(accounts: List<UserAccount>) {
        val previous = stored.value.associateBy { it.uid }
        sessions.keys.retainAll(accounts.map { it.accountId() }.toSet())
        accounts.forEach { account ->
            if (previous[account.uid]?.token != account.token) sessions[account.accountId()] = Any()
        }
        stored.value = accounts
    }

    @Synchronized
    override fun stashHiddenAccount(account: UserAccount) {
        writeHiddenAccounts(hidden.value.filterNot { it.uid == account.uid } + account)
    }

    @Synchronized
    override fun takeHiddenAccount(uid: String): UserAccount? {
        val account = hidden.value.firstOrNull { it.uid == uid } ?: return null
        writeHiddenAccounts(hidden.value.filterNot { it.uid == uid })
        return account
    }

    private fun writeHiddenAccounts(accounts: List<UserAccount>) {
        val storage = prefs ?: return
        if (readAccounts(KEY_HIDDEN_ACCOUNTS_JSON) == null) return
        storage.edit {
            if (accounts.isEmpty()) remove(KEY_HIDDEN_ACCOUNTS_JSON)
            else putString(KEY_HIDDEN_ACCOUNTS_JSON, json.encodeToString(accounts))
        }
        hidden.value = accounts
    }

    private fun createSecurePreferences(context: Context): SharedPreferences? {
        val secure = readStorage { KeystoreStringPreferences(context, SECURE_PREFS_FILE, KEYSTORE_ALIAS) }
        if (secure == null) {
            // An unavailable Keystore is not a clean installation. Never start a second store over it.
            val backing = context.getSharedPreferences(SECURE_PREFS_FILE, Context.MODE_PRIVATE)
            if (MIGRATED_KEYS.any(backing::contains) || legacyFile(context).exists()) return null
            return context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)
        }
        if (MIGRATED_KEYS.none(secure::contains) && readStorage { migrateLegacyStorage(context, secure) } != true) return null
        return secure
    }

    private fun <T> readStorage(read: () -> T): T? = try {
        read()
    } catch (e: GeneralSecurityException) {
        Log.e(TAG, "Credential storage unavailable", e)
        null
    } catch (e: ProviderException) {
        Log.e(TAG, "Credential provider unavailable", e)
        null
    } catch (e: IOException) {
        Log.e(TAG, "Credential storage unreadable", e)
        null
    } catch (e: SecurityException) {
        Log.e(TAG, "Cannot open credential storage", e)
        null
    }

    private fun legacyFile(context: Context) =
        java.io.File(context.applicationInfo.dataDir, "shared_prefs/$LEGACY_PREFS_FILE.xml")

    /** Do not retire a source until the encrypted copy is durable and can be read back. */
    @Suppress("DEPRECATION")
    private fun migrateLegacyStorage(context: Context, target: SharedPreferences): Boolean {
        val legacyEncrypted = if (legacyFile(context).exists()) {
            val masterKey = androidx.security.crypto.MasterKey.Builder(context)
                .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
                .build()
            androidx.security.crypto.EncryptedSharedPreferences.create(
                context, LEGACY_PREFS_FILE, masterKey,
                androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } else null
        val legacyPlain = context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)
        for (source in listOfNotNull(legacyEncrypted, legacyPlain)) {
            val values = MIGRATED_KEYS.mapNotNull { key -> source.getString(key, null)?.let { key to it } }
            if (values.isEmpty()) continue
            val edit = target.edit()
            values.forEach { (key, value) -> edit.putString(key, value) }
            if (!edit.commit() || values.any { (key, value) -> target.getString(key, null) != value }) return false
            source.edit(commit = true) { values.forEach { (key, _) -> remove(key) } }
            if (source === legacyEncrypted) context.deleteSharedPreferences(LEGACY_PREFS_FILE)
            break
        }
        return true
    }

    private fun readAccounts(key: String): List<UserAccount>? {
        val storage = prefs ?: return null
        if (!storage.contains(key)) return emptyList()
        val raw = storage.getString(key, null) ?: return null
        return try {
            json.decodeFromString<List<UserAccount>>(raw)
        } catch (_: SerializationException) {
            Log.e(TAG, "Unreadable account list; leaving storage intact")
            null
        }
    }

    private fun loadAccounts(): List<UserAccount>? {
        val storage = prefs ?: return null
        var accounts = readAccounts(KEY_ACCOUNTS_JSON) ?: return null
        if (accounts.isEmpty() && storage.contains(KEY_LEGACY_TOKEN)) {
            val legacy = storage.getString(KEY_LEGACY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
            accounts = listOf(UserAccount(uid = "me", displayName = "Яндекс Аккаунт", token = legacy))
            // Keep the legacy token if the synchronous write fails. KTX edit discards the result.
            val edit = storage.edit()
            edit.putString(KEY_ACCOUNTS_JSON, json.encodeToString(accounts))
            if (!edit.commit()) return null
            if (readAccounts(KEY_ACCOUNTS_JSON) != accounts) return null
        }
        if (storage.contains(KEY_ACCOUNTS_JSON) && OBSOLETE_KEYS.any(storage::contains)) {
            storage.edit { OBSOLETE_KEYS.forEach { remove(it) } }
        }
        return accounts
    }

    private fun persist(accounts: List<UserAccount>) {
        if (!accountsReadable) return
        prefs?.edit { putString(KEY_ACCOUNTS_JSON, json.encodeToString(accounts)) }
        publish(accounts)
    }

    /** Re-open on a later sign-in. A transient Keystore failure must not discard the saved directory. */
    private fun retryDirectory(): Boolean {
        if (accountsReadable) return true
        prefs = createSecurePreferences(appContext)
        val recovered = loadAccounts() ?: return false
        hidden.value = readAccounts(KEY_HIDDEN_ACCOUNTS_JSON).orEmpty()
        accountsReadable = true
        publish(recovered)
        return true
    }

    @Synchronized
    override fun saveToken(token: String) {
        if (token.isBlank() || !retryDirectory() || stored.value.any { it.token == token }) return
        persist(stored.value + UserAccount(uid = "temp_${UUID.randomUUID()}", displayName = "Яндекс Аккаунт", token = token))
    }

    @Synchronized
    override fun saveOrUpdateAccount(account: UserAccount) {
        if (account.token.isBlank() || account.uid.isBlank()) return
        val accounts = stored.value.toMutableList()
        val provisional = accounts.indexOfFirst { !it.hasRealUid && it.token == account.token }
        val existing = accounts.indexOfFirst { it.uid == account.uid }
        if (existing >= 0) {
            val old = accounts[existing]
            accounts[existing] = old.copy(
                login = account.login.ifBlank { old.login },
                displayName = account.displayName.ifBlank { old.displayName },
                token = account.token,
                avatarUrl = account.avatarUrl ?: old.avatarUrl,
                hasPlus = if (account.plusCheckedAt >= old.plusCheckedAt) account.hasPlus else old.hasPlus,
                plusCheckedAt = maxOf(account.plusCheckedAt, old.plusCheckedAt)
            )
            if (provisional >= 0 && provisional != existing) accounts.removeAt(provisional)
        } else if (provisional >= 0) {
            accounts[provisional] = account
        } else {
            accounts.add(account)
        }
        persist(accounts)
    }

    @Synchronized
    override fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) {
        val old = stored.value.firstOrNull { it.uid == uid } ?: return
        if (checkedAt >= old.plusCheckedAt) saveOrUpdateAccount(old.copy(hasPlus = hasPlus, plusCheckedAt = checkedAt))
    }

    @Synchronized
    override fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean {
        val old = stored.value.firstOrNull { it.uid == uid } ?: return false
        saveOrUpdateAccount(old.copy(login = login, displayName = displayName, avatarUrl = avatarUrl))
        return true
    }

    @Synchronized
    override fun removeAccount(uid: String): UserAccount? {
        val removed = stored.value.firstOrNull { it.uid == uid } ?: return null
        persist(stored.value - removed)
        return removed
    }

    @Synchronized
    override fun clearAllAccounts() = persist(emptyList())

    private companion object {
        const val TAG = "AuthRepository"
        const val KEY_LEGACY_TOKEN = "yandex_token"
        const val KEY_ACCOUNTS_JSON = "accounts_list_json"
        const val KEY_HIDDEN_ACCOUNTS_JSON = "debug_hidden_accounts_json"
        val OBSOLETE_KEYS = listOf(KEY_LEGACY_TOKEN, "active_account_uid", "default_account_uid")
        val MIGRATED_KEYS = listOf(KEY_ACCOUNTS_JSON, KEY_LEGACY_TOKEN, KEY_HIDDEN_ACCOUNTS_JSON)
        const val SECURE_PREFS_FILE = "auth_secure"
        const val KEYSTORE_ALIAS = "yandex_music_lite_auth"
        const val LEGACY_PREFS_FILE = "auth_prefs"
        const val FALLBACK_PREFS_FILE = "auth_prefs_fallback"
    }
}
