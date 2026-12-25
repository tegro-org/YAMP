package org.tegro.yamp.data.account

import android.util.Log
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tegro.yamp.data.network.AccountTokenInterceptor
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.di.ProviderBaseClient
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.provider.jellyfin.JellyfinApiFactory
import org.tegro.yamp.provider.jellyfin.JellyfinAuthHeader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The "rejected" mark (docs/credential-storage.md §3): a 401 to the account's own token is confirmed by one call of its own
 * (account status / current user) before the account is locked; a rejected one is asked once more at the next start. Network
 * errors, timeouts, 403 and 451 change nothing.
 */
@Singleton
class TokenRejection internal constructor(
    private val tokenOf: (AccountId) -> String?,
    /** The HTTP status of the confirming call with [token]; null when there was no answer. */
    private val probe: suspend (AccountId, token: String) -> Int?,
    private val mark: (AccountId, Boolean) -> Unit,
    private val rejected: () -> List<AccountId>,
    private val scope: CoroutineScope
) {
    @Inject
    constructor(
        auth: AuthRepository,
        jellyfin: JellyfinAccountStore,
        @ProviderBaseClient shared: OkHttpClient,
        clients: Lazy<JellyfinClients>
    ) : this(
        { account -> if (account.provider == Provider.JELLYFIN) jellyfin.token(account) else auth.token(account) },
        { account, token -> confirm(account, token, shared, jellyfin, clients) },
        { account, value ->
            if (account.provider == Provider.JELLYFIN) jellyfin.markRejected(account, value) else auth.markRejected(account.id, value)
        },
        {
            (auth.lockedAccounts.value + jellyfin.locks.value).filterValues { it == AccountLock.REJECTED }.keys.toList()
        },
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    private val confirming = ConcurrentHashMap.newKeySet<AccountId>()
    private val rechecked = AtomicBoolean(false)

    /** The service answered 401 to [token] of [account]. */
    fun onUnauthorized(account: AccountId, token: String): Job = scope.launch {
        if (!confirming.add(account)) return@launch
        try {
            // A token replaced meanwhile (a new sign-in) is not the one that was refused
            if (probe(account, token) == UNAUTHORIZED && tokenOf(account) == token) {
                Log.i(TAG, "The service rejects an account's token")
                mark(account, true)
            }
        } finally {
            confirming.remove(account)
        }
    }

    /** Once per process: the accounts stored as rejected are asked again. */
    fun recheck(): Job = scope.launch {
        if (!rechecked.compareAndSet(false, true)) return@launch
        for (account in rejected()) {
            val token = tokenOf(account) ?: continue
            val code = probe(account, token) ?: continue
            if (code in OK && tokenOf(account) == token) mark(account, false)
        }
    }

    private companion object {
        const val TAG = "TokenRejection"
        const val UNAUTHORIZED = 401
        val OK = 200..299

        @Suppress("TooGenericExceptionCaught", "SwallowedException")
        fun confirm(
            account: AccountId,
            token: String,
            shared: OkHttpClient,
            jellyfin: JellyfinAccountStore,
            clients: Lazy<JellyfinClients>
        ): Int? = try {
            val yandex = account.provider != Provider.JELLYFIN
            val request = if (yandex) {
                Request.Builder().url("https://api.music.yandex.net/account/status").build()
            } else {
                val server = jellyfin.account(account)?.serverUrl?.takeIf { it.isNotBlank() } ?: return null
                Request.Builder().url(JellyfinApiFactory.baseUrl(server).newBuilder().addPathSegments("Users/Me").build())
                    .header(JellyfinAuthHeader.NAME, JellyfinAuthHeader.value(clients.get().info, token)).build()
            }
            val http = shared.newBuilder().apply {
                interceptors().removeAll { it is AccountTokenInterceptor }
                if (yandex) interceptors().add(0, AccountTokenInterceptor { token })
            }.followRedirects(false).build()
            http.newCall(request).execute().use { it.code }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}
