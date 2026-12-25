package org.tegro.yamp.data.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * On one account's own client (docs/credential-storage.md §3, §5): a locked account makes no request at all, so no anonymous
 * answer is taken for its own; and a 401 of the service to its token is reported to be confirmed. [observed] names the
 * service's own addresses: a 401 of a media host says nothing about the token.
 */
class AccountLockInterceptor(
    private val locked: () -> Boolean,
    private val token: () -> String?,
    private val observed: (HttpUrl) -> Boolean,
    private val onUnauthorized: (token: String) -> Unit
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        if (locked()) throw IOException("Sign in again")
        val sent = token()
        val response = chain.proceed(chain.request())
        if (response.code == UNAUTHORIZED && !sent.isNullOrEmpty() && observed(chain.request().url)) onUnauthorized(sent)
        return response
    }

    private companion object {
        const val UNAUTHORIZED = 401
    }
}
