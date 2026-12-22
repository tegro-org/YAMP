package org.tegro.yamp.data.repository

import androidx.core.content.edit
import android.content.Context
import android.content.SharedPreferences
import org.tegro.yamp.data.security.KeystoreStringPreferences
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

class AuthRepositoryImpl @Inject constructor(
    context: Context
) : AuthRepository {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val sharedPreferences: SharedPreferences = createSecurePreferences(context)

    private val removedAccounts = org.tegro.yamp.data.account.RemovedAccounts(context)
    override val removedAccountNames: StateFlow<Map<String, String>> get() = removedAccounts.names
    override fun rememberRemovedAccount(key: String, name: String) = removedAccounts.remember(key, name)
    override fun forgetRemovedAccount(key: String) = removedAccounts.forget(key)

    // Debug: test sign-out without losing credentials — the hidden records live in the same secure store as the
    // accounts, never in plain preferences
    private val _hiddenAccounts = MutableStateFlow(readHiddenAccounts())
    override val hiddenAccounts: StateFlow<List<UserAccount>> = _hiddenAccounts.asStateFlow()

    @Synchronized
    override fun stashHiddenAccount(account: UserAccount) {
        writeHiddenAccounts(_hiddenAccounts.value.filterNot { it.uid == account.uid } + account)
    }

    @Synchronized
    override fun takeHiddenAccount(uid: String): UserAccount? {
        val account = _hiddenAccounts.value.firstOrNull { it.uid == uid } ?: return null
        writeHiddenAccounts(_hiddenAccounts.value.filterNot { it.uid == uid })
        return account
    }

    private fun readHiddenAccounts(): List<UserAccount> =
        sharedPreferences.getString(KEY_HIDDEN_ACCOUNTS_JSON, null)
            ?.let { raw -> runCatching { json.decodeFromString<List<UserAccount>>(raw) }.getOrNull() }
            .orEmpty()

    private fun writeHiddenAccounts(accounts: List<UserAccount>) {
        sharedPreferences.edit {
            if (accounts.isEmpty()) remove(KEY_HIDDEN_ACCOUNTS_JSON)
            else putString(KEY_HIDDEN_ACCOUNTS_JSON, json.encodeToString(accounts))
        }
        _hiddenAccounts.value = accounts
    }

    private fun createSecurePreferences(context: Context): SharedPreferences {
        val secure = try {
            KeystoreStringPreferences(context, SECURE_PREFS_FILE, KEYSTORE_ALIAS)
        } catch (e: Exception) {
            android.util.Log.e("AuthRepository", "Unexpected error", e)
            null
        }
        // Fallback to plain SharedPreferences if Keystore is broken on this device
        if (secure == null) return context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)
        migrateLegacyStorage(context, secure)
        return secure
    }

    /**
     * One-time move of accounts from the deprecated androidx.security EncryptedSharedPreferences
     * (and the plain fallback file) into [KeystoreStringPreferences]. The old file is deleted only
     * after the copy has been written and read back, so a failure never signs the user out.
     */
    @Suppress("DEPRECATION")
    private fun migrateLegacyStorage(context: Context, target: SharedPreferences) {
        if (MIGRATED_KEYS.any { target.contains(it) }) return
        val legacyFile = java.io.File(context.applicationInfo.dataDir, "shared_prefs/$LEGACY_PREFS_FILE.xml")
        val legacyEncrypted = if (legacyFile.exists()) {
            try {
                val masterKey = androidx.security.crypto.MasterKey.Builder(context)
                    .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
                    .build()
                androidx.security.crypto.EncryptedSharedPreferences.create(
                    context,
                    LEGACY_PREFS_FILE,
                    masterKey,
                    androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                android.util.Log.e("AuthRepository", "Unexpected error", e)
                null
            }
        } else {
            null
        }
        val legacyPlain = context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)

        for (source in listOfNotNull(legacyEncrypted, legacyPlain)) {
            val values = MIGRATED_KEYS.mapNotNull { key -> source.getString(key, null)?.let { key to it } }
            if (values.isEmpty()) continue
            target.edit(commit = true) { values.forEach { (key, value) -> putString(key, value) } }
            val copied = values.all { (key, value) -> target.getString(key, null) == value }
            if (copied) {
                source.edit(commit = true) { clear() }
                if (source === legacyEncrypted) context.deleteSharedPreferences(LEGACY_PREFS_FILE)
            }
            return
        }
    }

    /** The accounts in the order they were added: the stored order (the user's own order is AccountOrderStore's, D90). */
    private val _allAccounts = MutableStateFlow<List<UserAccount>>(emptyList())

    private fun publish(accounts: List<UserAccount>) {
        _allAccounts.value = accounts.toList()
    }
    override val allAccounts: StateFlow<List<UserAccount>> = _allAccounts.asStateFlow()

    init {
        loadAccountsFromStorage()
    }

    @Synchronized
    private fun loadAccountsFromStorage() {
        val accountsRaw = sharedPreferences.getString(KEY_ACCOUNTS_JSON, null)
        val loadedAccounts = if (!accountsRaw.isNullOrEmpty()) {
            try {
                json.decodeFromString<List<UserAccount>>(accountsRaw)
            } catch (e: Exception) {
                android.util.Log.e("AuthRepository", "Unexpected error", e)
                emptyList()
            }
        } else {
            emptyList()
        }.toMutableList()

        // The stored "active" and "default" accounts of older versions are not read: no account is special (D114)
        // Seamless migration: a legacy single token and no accounts recorded
        val legacyToken = sharedPreferences.getString(KEY_LEGACY_TOKEN, null)
        var seeded = true
        if (loadedAccounts.isEmpty() && !legacyToken.isNullOrEmpty()) {
            loadedAccounts.add(
                UserAccount(uid = "me", login = "", displayName = "Яндекс Аккаунт", token = legacyToken, lastActiveTimestamp = System.currentTimeMillis())
            )
            seeded = persistAccounts(loadedAccounts)
        }
        // The legacy pref is read for that seeding alone; older versions kept a copy of the last token there, which is a stale
        // credential once the list holds it. It stays only when the seeding could not be written
        if (seeded && legacyToken != null) sharedPreferences.edit { remove(KEY_LEGACY_TOKEN) }

        publish(loadedAccounts)
    }

    private fun persistAccounts(accounts: List<UserAccount>): Boolean = try {
        val raw = json.encodeToString(accounts)
        sharedPreferences.edit { putString(KEY_ACCOUNTS_JSON, raw) }
        true
    } catch (e: Exception) {
        android.util.Log.e("AuthRepository", "Unexpected error", e)
        false
    }

    @Synchronized
    override fun saveToken(token: String) {
        if (token.isBlank()) return
        val accounts = _allAccounts.value
        if (accounts.any { it.token == token }) return
        // A provisional account until getAccountStatus() resolves the real UID and Name (adoptUid)
        val provisional = UserAccount(
            uid = "temp_${System.currentTimeMillis()}",
            login = "",
            displayName = "Яндекс Аккаунт",
            token = token
        )
        val updated = accounts + provisional
        persistAccounts(updated)
        publish(updated)
    }

    override fun getAllAccounts(): List<UserAccount> {
        return _allAccounts.value
    }

    @Synchronized
    override fun saveOrUpdateAccount(account: UserAccount) {
        if (account.token.isBlank()) return
        store(account)
    }

    @Synchronized
    override fun adoptUid(resolved: UserAccount) {
        if (resolved.token.isBlank()) return
        store(resolved)
    }

    /**
     * Writes [account] into the list and persists it. A provisional record that carried the same token goes: the account takes
     * its place when its uid is new, else the record of that uid (a re-sign-in) is updated where it stands.
     */
    private fun store(account: UserAccount) {
        val accounts = _allAccounts.value.toMutableList()

        val provisionalIndex = accounts.indexOfFirst { it.token == account.token && it.uid != account.uid && !it.hasRealUid }
        val provisional = provisionalIndex.takeIf { it >= 0 }?.let { accounts.removeAt(it) }

        val existingIndex = accounts.indexOfFirst { it.uid == account.uid }
        if (existingIndex >= 0) {
            val old = accounts[existingIndex]
            accounts[existingIndex] = old.copy(
                login = account.login.ifBlank { old.login },
                displayName = account.displayName.ifBlank { old.displayName },
                token = account.token.ifBlank { old.token },
                avatarUrl = account.avatarUrl ?: old.avatarUrl,
                // The fresher word about Plus wins: an expired Plus clears, and a save that knows nothing
                // about Plus (a new token) does not take back what the server said
                hasPlus = if (account.plusCheckedAt >= old.plusCheckedAt) account.hasPlus else old.hasPlus,
                plusCheckedAt = maxOf(account.plusCheckedAt, old.plusCheckedAt)
            )
        } else {
            accounts.add(if (provisional != null) provisionalIndex else accounts.size, account)
        }

        persistAccounts(accounts)
        publish(accounts)
    }

    @Synchronized
    override fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) {
        val currentAccounts = _allAccounts.value.toMutableList()
        val index = currentAccounts.indexOfFirst { it.uid == uid }
        if (index < 0 || checkedAt < currentAccounts[index].plusCheckedAt) return
        currentAccounts[index] = currentAccounts[index].copy(hasPlus = hasPlus, plusCheckedAt = checkedAt)
        persistAccounts(currentAccounts)
        publish(currentAccounts)
    }

    @Synchronized
    override fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean {
        val currentAccounts = _allAccounts.value.toMutableList()
        val index = currentAccounts.indexOfFirst { it.uid == uid }
        if (index < 0) return false
        val old = currentAccounts[index]
        val updated = old.copy(
            login = login.ifBlank { old.login },
            displayName = displayName.ifBlank { old.displayName },
            avatarUrl = avatarUrl ?: old.avatarUrl
        )
        if (updated == old) return true
        currentAccounts[index] = updated
        persistAccounts(currentAccounts)
        publish(currentAccounts)
        return true
    }

    @Synchronized
    override fun removeAccount(uid: String): UserAccount? {
        val currentAccounts = _allAccounts.value.toMutableList()
        val index = currentAccounts.indexOfFirst { it.uid == uid }
        if (index < 0) return null

        val removed = currentAccounts.removeAt(index)
        persistAccounts(currentAccounts)
        publish(currentAccounts)
        return removed
    }

    @Synchronized
    override fun clearAllAccounts() {
        sharedPreferences.edit {
            remove(KEY_ACCOUNTS_JSON)
            remove(KEY_LEGACY_TOKEN)
        }
        publish(emptyList())
    }

    companion object {
        /** The single token of before Phase 2a: read to seed the account list, then deleted. */
        private const val KEY_LEGACY_TOKEN = "yandex_token"
        private const val KEY_ACCOUNTS_JSON = "accounts_list_json"
        private const val KEY_HIDDEN_ACCOUNTS_JSON = "debug_hidden_accounts_json"
        private val MIGRATED_KEYS = listOf(KEY_ACCOUNTS_JSON, KEY_LEGACY_TOKEN)

        private const val SECURE_PREFS_FILE = "auth_secure"
        private const val KEYSTORE_ALIAS = "yandex_music_lite_auth"
        // Deprecated androidx.security storage used up to 1.4.1; only read once for migration
        private const val LEGACY_PREFS_FILE = "auth_prefs"
        private const val FALLBACK_PREFS_FILE = "auth_prefs_fallback"
    }
}
