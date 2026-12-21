package org.tegro.yamp.data.network

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.tegro.yamp.di.NetworkModule
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.repository.AuthRepository
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi

/**
 * One Yandex API per account (docs/phase-2a-accounts.md §3, D60): every call says whose it is, and only that
 * account's token and network cache are used for it. With one account everything resolves to it.
 */
interface YandexClients {
    /** The API that sends [account]'s token; `null` sends none (nobody signed in). */
    fun api(account: AccountId?): YandexMusicApi

    /** [account]'s HTTP client, for the raw requests beside the API (a stream's download-info XML). */
    fun http(account: AccountId?): OkHttpClient

    /** Empties every account's network cache. */
    fun evictCaches()

    /** Sign-out (D62): [account]'s client goes, and its network cache with its directory. */
    fun forget(account: AccountId) = Unit
}

/**
 * Clients made lazily from the providers' networking base ([org.tegro.yamp.di.ProviderBaseClient]): same connection
 * pool, dispatcher, timeouts and logging as the shared client, plus an [AuthInterceptor] bound to the account and a
 * cache of its own in
 * `http_cache_accounts/<id>` — beside, not inside, the shared `http_cache`, whose eviction deletes its directory.
 */
@Singleton
class YandexClientsImpl @Inject constructor(
    @org.tegro.yamp.di.ProviderBaseClient private val shared: OkHttpClient,
    private val json: Json,
    private val authRepository: AuthRepository,
    @ApplicationContext private val context: Context
) : YandexClients {

    private class Client(val http: OkHttpClient, val api: YandexMusicApi, val session: Any?)

    private val clients = ConcurrentHashMap<String, Client>()

    override fun api(account: AccountId?): YandexMusicApi = client(account).api

    override fun http(account: AccountId?): OkHttpClient = client(account).http

    private fun client(account: AccountId?): Client {
        val session = account?.let(authRepository::session)
        return clients.compute(account?.value ?: SIGNED_OUT) { _, previous ->
            if (previous != null && previous.session === session) previous else build(account, session, previous?.http?.cache)
        }!!
    }

    override fun evictCaches() {
        clients.values.forEach { client -> client.http.cache?.let { runCatching { it.evictAll() } } }
    }

    override fun forget(account: AccountId) {
        clients.remove(account.value)?.http?.cache?.let { cache -> runCatching { cache.delete() } }
        // Also when no client was made in this run: the directory of an earlier one
        File(context.cacheDir, "$CACHE_ROOT/${cacheDirName(account)}").deleteRecursively()
    }

    private fun build(account: AccountId?, session: Any?, cache: Cache?): Client {
        val auth = AuthInterceptor {
            account?.let {
                synchronized(authRepository) {
                    if (session == null || authRepository.session(it) !== session) throw java.io.InterruptedIOException("Login changed")
                    authRepository.token(it)
                }
            }
        }
        val http = shared.newBuilder()
            // Install before logging and before a test transport that may answer directly.
            .apply { interceptors().removeAll { it is AuthInterceptor }; interceptors().add(0, auth) }
            .apply {
                if (account != null) interceptors().add(1, okhttp3.Interceptor { chain ->
                    val response = chain.proceed(chain.request())
                    if (authRepository.session(account) !== session) {
                        response.close()
                        throw java.io.InterruptedIOException("Login changed")
                    }
                    response
                })
            }
            .cache(cache ?: Cache(File(context.cacheDir, "$CACHE_ROOT/${cacheDirName(account)}"), CACHE_BYTES))
            .build()
        return Client(http, NetworkModule.yandexRetrofit(http, json).create(YandexMusicApi::class.java), session)
    }

    companion object {
        private const val SIGNED_OUT = "none"
        private const val CACHE_ROOT = "http_cache_accounts"
        private const val CACHE_BYTES = 20L * 1024 * 1024

        /** A directory name from the account id: "yandex:123" → "yandex_123"; nobody signed in → "none". */
        internal fun cacheDirName(account: AccountId?): String =
            account?.value?.replace(Regex("[^A-Za-z0-9_-]"), "_") ?: SIGNED_OUT
    }
}
