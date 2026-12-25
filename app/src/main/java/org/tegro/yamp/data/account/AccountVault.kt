package org.tegro.yamp.data.account

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.tegro.yamp.data.security.KeystoreSecureStorage
import org.tegro.yamp.data.security.SecureStorage
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock

/** The list a version up to 0.12.0 kept for one service: read once, deleted at a later start (docs/credential-storage.md §4). */
internal interface OldAccountSource<T> {
    /** Sealed with the Keystore: such data forbids any plain storage of tokens. */
    val encrypted: Boolean

    /** Whether it holds anything, without decrypting it. */
    fun hasData(): Boolean

    /** The lists by section, tokens included; null when the data cannot be read or parsed. Never writes. */
    fun read(): Map<String, List<T>>?

    fun delete()
}

/** How one service's account records look. */
internal class AccountSchema<T>(
    /** The service's name in the files' keys, and the prefix of its account ids. */
    val service: String,
    /** The lists kept for it; "" is the signed-in one. */
    val sections: List<String>,
    val serializer: KSerializer<T>,
    val id: (T) -> String,
    val token: (T) -> String,
    val withToken: (T, String) -> T,
    val rejected: (T) -> Boolean,
    /** In the order they are preferred: the first one that holds data is migrated. */
    val oldSources: List<OldAccountSource<T>>,
    /** A record for an account that is only known by its id (the old list cannot be read). */
    val placeholder: (AccountId) -> T?
)

/**
 * One service's accounts (docs/credential-storage.md §2): the records, without tokens, in the plain `accounts` file, one
 * sealed value per account in `account_tokens`. So the accounts are always known; only a token can be missing.
 *
 * Every step of the migration and of a write is committed and read back, and nothing old is deleted before a later start has
 * read the new tokens. Logs carry fixed text: an exception of a parser can quote a token.
 */
// The storage rules of one design section, kept together: splitting them would spread one invariant over several classes
@Suppress("TooManyFunctions")
// Every write is committed on purpose: its result decides the next step (docs/credential-storage.md §2)
// (the KTX edit(commit = true) drops that result)
@SuppressLint("ApplySharedPref", "UseKtx")
internal class AccountVault<T>(
    context: Context,
    private val schema: AccountSchema<T>,
    private val secure: SecureStorage = KeystoreSecureStorage(context),
    /** Where a file of the app's preferences comes from; a test makes its writes fail. */
    private val files: (String) -> SharedPreferences = { context.getSharedPreferences(it, Context.MODE_PRIVATE) },
    /** The account ids the database knows (queues, download origins): for placeholders. */
    private val databaseAccounts: suspend () -> List<String> = { DatabaseAccountIds.read(context) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val retryDelaysMs: List<Long> = listOf(0L, 1_000L, 5_000L)
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val listSerializer = ListSerializer(schema.serializer)

    private val records: SharedPreferences = files(RECORDS_FILE)
    private val plainTokens: SharedPreferences = files(PLAIN_TOKENS_FILE)
    private val sealedTokens: SharedPreferences by lazy { secure.open(TOKENS_FILE, TOKENS_ALIAS) }

    private val state = schema.sections.associateWith { MutableStateFlow<List<T>>(emptyList()) }
    private val _locks = MutableStateFlow<Map<AccountId, AccountLock>>(emptyMap())

    /** The signed-in accounts that have no usable token. */
    val locks: StateFlow<Map<AccountId, AccountLock>> = _locks.asStateFlow()

    /**
     * False while the old list cannot be read: the accounts shown are only those the app's other data names. Whatever removes
     * data of accounts "that are gone" must not run then.
     */
    @Volatile
    var listReadable = true
        private set

    private var databaseIds: List<String> = emptyList()
    private var retrying = true

    fun section(name: String = ""): StateFlow<List<T>> = state.getValue(name).asStateFlow()

    init {
        if (!load(firstPass = true)) {
            scope.launch { retry() }
        } else {
            retrying = false
        }
    }

    private suspend fun retry() {
        if (!listReadable) {
            databaseIds = runCatching { databaseAccounts() }.getOrDefault(emptyList())
            // Published at once: cleanup and the queues must see these accounts while the retries wait
            load(firstPass = false)
        }
        for (wait in retryDelaysMs) {
            delay(wait)
            if (load(firstPass = false)) break
        }
        synchronized(this) {
            retrying = false
            publishLocks()
        }
    }

    /**
     * Runs [block] with no reload or write in between. A caller that builds a new list from the current one does it in here:
     * [save] takes what the list no longer holds as removed, token included.
     */
    fun <R> atomic(block: () -> R): R = synchronized(this, block)

    // --- Reading

    /** True when nothing is left to retry. [firstPass]: the only one that may delete the old files. */
    @Synchronized
    private fun load(firstPass: Boolean): Boolean {
        val works = secure.works()
        val store = tokenStore(works)
        if (works) movePlainTokens()
        val migratedBefore = records.getBoolean(doneKey(), false)
        var old: Map<String, List<T>>? = null
        var oldUnreadable = false
        var migrationPending = false
        if (!migratedBefore) {
            val source = schema.oldSources.firstOrNull { runCatching { it.hasData() }.getOrDefault(true) }
            if (source == null) {
                records.edit().putBoolean(doneKey(), true).commit()
            } else {
                old = runCatching { source.read() }.getOrNull()
                if (old == null) oldUnreadable = true else migrationPending = !migrate(source, old, store)
                if (old == null || migrationPending) Log.e(TAG, "The old account list is not migrated yet: ${schema.service}")
            }
        }
        val stored = schema.sections.associateWith { readRecords(it) }
        val recordsBroken = stored.values.any { it == null }
        listReadable = !oldUnreadable && !recordsBroken
        var complete = listReadable && !migrationPending
        for (section in schema.sections) {
            val known = stored[section].orEmpty().map { record ->
                val id = schema.id(record)
                val token = readToken(store, tokenKey(section, id))
                    ?: old?.get(section)?.firstOrNull { schema.id(it) == id }?.let(schema.token)
                if (token.isNullOrEmpty()) complete = false
                schema.withToken(record, token.orEmpty())
            }
            val ids = known.mapTo(mutableSetOf(), schema.id)
            // Read from the old list but not written (the migration could not finish): usable in memory all the same
            val waiting = old?.get(section).orEmpty().filter { schema.id(it) !in ids && schema.id(it) !in dropped() }
            val guessed = if (section.isEmpty() && !listReadable) placeholders(ids + waiting.map(schema.id)) else emptyList()
            state.getValue(section).value = known + waiting + guessed
        }
        publishLocks()
        val laterStart = firstPass && migratedBefore
        if (laterStart && !recordsBroken && store != null) deleteOldSources(store)
        return complete
    }

    private fun placeholders(present: Set<String>): List<T> {
        val removed = files(REMOVED_FILE).all.keys
        return (orderKeys() + databaseIds).distinct()
            .filter { it.startsWith(schema.service + ":") && it !in present && it !in removed && it !in dropped() }
            .mapNotNull { schema.placeholder(AccountId(it)) }
    }

    private fun orderKeys(): List<String> = files(ORDER_FILE).getString(ORDER_KEY, null)
        ?.let { raw -> runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull() }
        .orEmpty()

    private fun publishLocks() {
        _locks.value = state.getValue("").value.mapNotNull { item ->
            val lock = when {
                schema.token(item).isEmpty() -> if (retrying) AccountLock.CHECKING else AccountLock.UNREADABLE
                schema.rejected(item) -> AccountLock.REJECTED
                else -> null
            }
            lock?.let { AccountId(schema.id(item)) to it }
        }.toMap()
    }

    /** The records of [section]; null when the stored value cannot be parsed (then nothing is written over it). */
    private fun readRecords(section: String): List<T>? {
        val raw = records.getString(recordsKey(section), null) ?: return emptyList()
        return runCatching { json.decodeFromString(listSerializer, raw) }
            .onFailure { Log.e(TAG, "Account records cannot be parsed") }
            .getOrNull()
    }

    private fun dropped(): Set<String> = records.getStringSet(droppedKey(), null).orEmpty()

    // --- Tokens

    /** Where tokens are written; null when the Keystore fails on a device that holds sealed data: no plain fallback there. */
    private fun tokenStore(works: Boolean = secure.works()): SharedPreferences? = when {
        works -> sealedTokens
        sealedDataExists() -> null
        else -> plainTokens
    }

    private fun sealedDataExists(): Boolean =
        files(TOKENS_FILE).all.isNotEmpty() ||
            SEALED_OLD_FILES.any { name -> files(name).all.keys.any { !it.startsWith(ANDROIDX_KEYSET) } }

    private fun readToken(store: SharedPreferences?, key: String): String? {
        if (store == null) return null
        val value = runCatching { store.getString(key, null) }.getOrNull()
        // With a working Keystore a plain value not moved yet still counts
        if (value == null && store !== plainTokens) return plainTokens.getString(key, null)?.takeIf { it.isNotEmpty() }
        return value?.takeIf { it.isNotEmpty() }
    }

    /** Committed and read back; false when either failed. */
    private fun writeToken(store: SharedPreferences, key: String, token: String): Boolean = runCatching {
        store.edit().putString(key, token).commit() && store.getString(key, null) == token
    }.getOrDefault(false)

    private fun removeToken(key: String) {
        // The raw files: removing needs no Keystore
        files(TOKENS_FILE).edit().remove(key).commit()
        plainTokens.edit().remove(key).commit()
    }

    /** Tokens of a time the Keystore did not work go into the sealed store; sealed old data, if there is any, wins. */
    private fun movePlainTokens() {
        // A Jellyfin id holds the section mark itself ("jellyfin:<server>/<user>"): both forms of a key are matched
        val prefix = schema.service + ":"
        val mine = plainTokens.all.keys.filter { it.startsWith(prefix) || it.substringAfter(SECTION_MARK).startsWith(prefix) }
        if (mine.isEmpty()) return
        if (!records.getBoolean(doneKey(), false) && schema.oldSources.any { it.encrypted && it.hasData() }) return
        for (key in mine) {
            val token = plainTokens.getString(key, null) ?: continue
            val sealed = runCatching { sealedTokens.getString(key, null) }.getOrNull()
            if (sealed != null || writeToken(sealedTokens, key, token)) plainTokens.edit().remove(key).commit()
        }
    }

    // --- Migration

    /** Tokens first, then the records, both read back, then the marker. False leaves the old files to the next start. */
    private fun migrate(source: OldAccountSource<T>, old: Map<String, List<T>>, store: SharedPreferences?): Boolean {
        if (store == null) return false
        val dropped = dropped()
        val written = records.edit()
        val expected = mutableMapOf<String, String>()
        for (section in schema.sections) {
            val present = readRecords(section) ?: return false
            val presentIds = present.mapTo(mutableSetOf(), schema.id)
            val added = mutableListOf<T>()
            for (item in old[section].orEmpty()) {
                val id = schema.id(item)
                if (id in dropped) continue
                val key = tokenKey(section, id)
                // Signed in while the migration waited: the newer token is not overwritten
                val newer = id in presentIds && readToken(store, key) != null
                val token = schema.token(item)
                if (!newer && token.isNotEmpty() && !writeToken(store, key, token)) return false
                if (id !in presentIds) added.add(schema.withToken(item, ""))
            }
            val raw = json.encodeToString(listSerializer, present + added)
            expected[recordsKey(section)] = raw
            written.putString(recordsKey(section), raw)
        }
        if (!written.commit() || expected.any { (key, raw) -> records.getString(key, null) != raw }) return false
        // In the same write as the marker: from then on the chosen source may be gone, and nothing to compare with
        return records.edit().putBoolean(doneKey(), true).putBoolean(keepPlainKey(), plainHoldsMore(source, old)).commit()
    }

    /** Whether a plain list that was not migrated names an account the migrated one does not (or cannot be read). */
    private fun plainHoldsMore(source: OldAccountSource<T>, migrated: Map<String, List<T>>): Boolean {
        val ids = migrated.values.flatten().mapTo(mutableSetOf(), schema.id)
        return schema.oldSources.filter { it !== source && !it.encrypted }.any { plain ->
            runCatching { plain.hasData() && plain.read()!!.values.flatten().any { schema.id(it) !in ids } }.getOrDefault(true)
        }
    }

    /** Only at a later start than the migration, and only once every account's new token has been read. */
    private fun deleteOldSources(store: SharedPreferences) {
        val allRead = schema.sections.all { section ->
            readRecords(section).orEmpty().all { readToken(store, tokenKey(section, schema.id(it))) != null }
        }
        if (!allRead) return
        // A plain file with an account that was never migrated is left as it is
        val keepPlain = records.getBoolean(keepPlainKey(), false)
        schema.oldSources.filter { it.encrypted || !keepPlain }
            .forEach { source -> runCatching { if (source.hasData()) source.delete() } }
    }

    // --- Writing

    /**
     * Makes [list] the content of [section]. New tokens first, then the records; false, with nothing changed, when a new
     * token could not be stored. A change without a new token is shown even if it could not be written.
     */
    @Synchronized
    fun save(list: List<T>, section: String = ""): Boolean {
        val flow = state.getValue(section)
        val before = flow.value
        if (readRecords(section) == null) return false
        val tokensBefore = before.associate { schema.id(it) to schema.token(it) }
        val fresh = list.filter { schema.token(it).isNotEmpty() && schema.token(it) != tokensBefore[schema.id(it)] }
        val rollback = if (fresh.isEmpty()) emptyList() else writeTokens(fresh, section) ?: return false
        val ids = list.mapTo(mutableSetOf(), schema.id)
        val gone = before.map(schema.id).filter { it !in ids }
        // A placeholder is a guess from the app's data, not a record: it is never stored
        val kept = list.filterNot { schema.token(it).isEmpty() && isPlaceholder(section, schema.id(it)) }
        val raw = json.encodeToString(listSerializer, kept.map { schema.withToken(it, "") })
        val rawBefore = records.getString(recordsKey(section), null)
        val editor = records.edit().putString(recordsKey(section), raw)
        // Removed while the old list still waits: the migration must not bring it back
        if (!records.getBoolean(doneKey(), false) && section.isEmpty()) editor.putStringSet(droppedKey(), dropped() - ids + gone)
        val stored = editor.commit() && records.getString(recordsKey(section), null) == raw
        if (!stored && fresh.isNotEmpty()) {
            // A failed commit still changed the copy in memory: put both back
            records.edit().putString(recordsKey(section), rawBefore).commit()
            rollback.forEach { it() }
            return false
        }
        if (stored) gone.forEach { removeToken(tokenKey(section, it)) } else Log.e(TAG, "Account records could not be written")
        flow.value = list.toList()
        publishLocks()
        return true
    }

    /** Stores the tokens of [items]; how to undo that, or null (undone already) when one could not be stored. */
    private fun writeTokens(items: List<T>, section: String): List<() -> Unit>? {
        val store = tokenStore() ?: return null
        val rollback = mutableListOf<() -> Unit>()
        for (item in items) {
            val key = tokenKey(section, schema.id(item))
            val previous = runCatching { store.getString(key, null) }.getOrNull()
            val had = store.contains(key)
            rollback += { if (previous != null) writeToken(store, key, previous) else if (!had) removeToken(key) }
            if (!writeToken(store, key, schema.token(item))) {
                rollback.forEach { it() }
                return null
            }
        }
        return rollback
    }

    private fun isPlaceholder(section: String, id: String): Boolean =
        section.isEmpty() && !listReadable && readRecords(section).orEmpty().none { schema.id(it) == id }

    private fun tokenKey(section: String, id: String) = if (section.isEmpty()) id else "$section$SECTION_MARK$id"
    private fun recordsKey(section: String) = if (section.isEmpty()) schema.service else "${schema.service}_$section"
    private fun doneKey() = "done_${schema.service}"
    private fun droppedKey() = "dropped_${schema.service}"
    private fun keepPlainKey() = "keep_plain_${schema.service}"

    companion object {
        const val RECORDS_FILE = "accounts"
        const val TOKENS_FILE = "account_tokens"
        const val PLAIN_TOKENS_FILE = "account_tokens_plain"
        const val TOKENS_ALIAS = "yamp_account_tokens"
        private const val REMOVED_FILE = "removed_accounts"
        private const val ORDER_FILE = "account_order"
        private const val ORDER_KEY = "order"
        private const val SECTION_MARK = '/'
        private const val ANDROIDX_KEYSET = "__androidx_security_crypto"
        private val SEALED_OLD_FILES = listOf("auth_secure", "auth_prefs", "jellyfin_secure")
        private const val TAG = "AccountVault"
    }
}
