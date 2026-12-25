package org.tegro.yamp.data.provider.jellyfin

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.provider.jellyfin.JellyfinApiFactory
import org.tegro.yamp.provider.jellyfin.JellyfinAuthHeader
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Who a cover request is for (R2-10): the account that owns the item on screen, named on the request in a header that
 * [JellyfinImageAuth] takes off before anything is sent. It is no part of any cache key.
 */
object CoverOwner {
    const val HEADER = "X-Yamp-Cover-Owner"

    /** The header's value; null when [account] is not one whose covers need a token. */
    fun headerValue(account: AccountId?): String? = account?.takeIf { it.provider == Provider.JELLYFIN }?.value
}

/**
 * Covers of a Jellyfin server (docs/phase-3-providers.md step 23, D79): the image loader's requests for an item's image get
 * the owning account's `Authorization` header — and only those (C6): the same scheme, host and port as that account's server
 * and the path `Items/{id}/Images/Primary` under it. With no owner named (or one that is not on that server) the server's
 * first signed-in user stands in. An owner that must sign in again (D126) makes no request: the placeholder shows, saved
 * copies still do. Every other image host gets nothing. The token is read per request, so a sign-out stops it at once.
 */
@Singleton
class JellyfinImageAuth @Inject constructor(
    private val store: JellyfinAccountStore,
    private val clients: JellyfinClients
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val asked = chain.request()
        val owner = asked.header(CoverOwner.HEADER)
        val request = asked.newBuilder().removeHeader(CoverOwner.HEADER).build()
        val serving = store.accounts.value.filter { serves(it, request.url) }
        if (serving.isEmpty()) return chain.proceed(request)
        val account = serving.firstOrNull { it.id.value == owner } ?: serving.firstOrNull(::usable)
        if (account == null || !usable(account)) throw IOException("Sign in again")
        return chain.proceed(
            request.newBuilder().header(JellyfinAuthHeader.NAME, JellyfinAuthHeader.value(clients.info, account.token)).build()
        )
    }

    private fun usable(account: JellyfinAccount) = account.token.isNotEmpty() && account.id !in store.locks.value

    private fun serves(account: JellyfinAccount, url: HttpUrl): Boolean {
        val server = runCatching { JellyfinApiFactory.baseUrl(account.serverUrl) }.getOrNull() ?: return false
        return server.scheme == url.scheme && server.host == url.host && server.port == url.port &&
            url.encodedPath.startsWith(server.encodedPath) && IMAGE_PATH.matches(url.encodedPath.removePrefix(server.encodedPath))
    }

    private companion object {
        val IMAGE_PATH = Regex("Items/[^/]+/Images/Primary")
    }
}
