package org.tegro.yamp.data.account

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.tegro.yamp.R
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.security.SecureStorage
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.model.UserAccount

/** The two services' records and where versions up to 0.12.0 kept them (docs/credential-storage.md §4). */
internal object AccountSchemas {

    /** The debug "Hide (test sign-out)" stash (D62): kept like the accounts, shown as signed out. */
    const val HIDDEN = "hidden"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private const val YANDEX_LIST = "accounts_list_json"
    private const val YANDEX_HIDDEN = "debug_hidden_accounts_json"
    /** The single token of before Phase 2a. */
    private const val YANDEX_TOKEN = "yandex_token"
    private val YANDEX_KEYS = listOf(YANDEX_LIST, YANDEX_TOKEN, YANDEX_HIDDEN)
    private const val YANDEX_ALIAS = "yandex_music_lite_auth"
    private const val JELLYFIN_LIST = "jellyfin_accounts_json"
    private const val JELLYFIN_ALIAS = "yamp_jellyfin_accounts"

    fun yandex(context: Context, secure: SecureStorage) = AccountSchema(
        service = "yandex",
        sections = listOf("", HIDDEN),
        serializer = UserAccount.serializer(),
        id = { AccountId.yandex(it.uid).value },
        token = { it.token },
        withToken = { account, token -> account.copy(token = token) },
        rejected = { it.rejected },
        oldSources = listOf(
            OldPrefsSource.sealed(context, secure, "auth_secure", YANDEX_ALIAS, YANDEX_KEYS) { parseYandex(context, it) },
            OldPrefsSource.androidx(context, secure, "auth_prefs", YANDEX_KEYS) { parseYandex(context, it) },
            OldPrefsSource.plain(context, "auth_prefs_fallback", YANDEX_KEYS) { parseYandex(context, it) }
        ),
        placeholder = { id ->
            UserAccount(uid = id.id, displayName = context.getString(R.string.account_unnamed_yandex), token = "")
        }
    )

    fun jellyfin(context: Context, secure: SecureStorage) = AccountSchema(
        service = "jellyfin",
        sections = listOf(""),
        serializer = JellyfinAccount.serializer(),
        id = { it.id.value },
        token = { it.token },
        withToken = { account, token -> account.copy(token = token) },
        rejected = { it.rejected },
        oldSources = listOf(
            OldPrefsSource.sealed(context, secure, "jellyfin_secure", JELLYFIN_ALIAS, listOf(JELLYFIN_LIST), ::parseJellyfin),
            OldPrefsSource.plain(context, "jellyfin_prefs_fallback", listOf(JELLYFIN_LIST), ::parseJellyfin)
        ),
        placeholder = { id ->
            // "<serverId>/<userId>"; the server's address is not known: the sign-in asks for it
            val server = id.id.substringBefore('/', "")
            val user = id.id.substringAfter('/', "")
            if (server.isEmpty() || user.isEmpty()) null else JellyfinAccount(
                serverUrl = "", serverId = server, serverName = "", userId = user,
                userName = context.getString(R.string.account_unnamed_jellyfin), token = "", addedAt = 0L
            )
        }
    )

    /**
     * The list, or, with none recorded, the account the single old token stands for. Throws when the list (or, without one,
     * that token) cannot be read or parsed; other values that cannot be read are skipped.
     */
    private fun parseYandex(context: Context, values: Map<String, String?>): Map<String, List<UserAccount>> {
        val serializer = ListSerializer(UserAccount.serializer())
        val listed = values[YANDEX_LIST]?.takeIf { it.isNotEmpty() }?.let { json.decodeFromString(serializer, it) }.orEmpty()
        val token = values[YANDEX_TOKEN]
        check(if (YANDEX_LIST in values) values[YANDEX_LIST] != null else YANDEX_TOKEN !in values || token != null) {
            "The account list cannot be read"
        }
        val accounts = if (listed.isEmpty() && !token.isNullOrEmpty()) {
            listOf(UserAccount(uid = "me", displayName = context.getString(R.string.account_unnamed_yandex), token = token))
        } else {
            listed
        }
        // The debug stash alone is no reason to hold the accounts back
        val hidden = values[YANDEX_HIDDEN]?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()
        return mapOf("" to accounts, HIDDEN to hidden)
    }

    private fun parseJellyfin(values: Map<String, String?>): Map<String, List<JellyfinAccount>> {
        check(JELLYFIN_LIST !in values || values[JELLYFIN_LIST] != null) { "The account list cannot be read" }
        return mapOf("" to values[JELLYFIN_LIST]?.let { json.decodeFromString(ListSerializer(JellyfinAccount.serializer()), it) }.orEmpty())
    }
}
