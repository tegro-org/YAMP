package org.tegro.yamp.data.provider.jellyfin

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.provider.jellyfin.JellyfinApiFactory
import org.tegro.yamp.provider.jellyfin.JellyfinAuthHeader
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** An OkHttp tag, never part of a remote URL or a request header. */
internal data class ImageOwner(val account: AccountId)

internal fun Request.Builder.imageOwner(owner: AccountId?): Request.Builder =
    tag(ImageOwner::class.java, owner?.takeIf { it.provider == Provider.JELLYFIN }?.let(::ImageOwner))

/** Per network hop, including redirects. Only the named user's own image endpoint can receive its token. */
@Singleton
class JellyfinImageAuth @Inject constructor(
    private val store: JellyfinAccountStore,
    private val clients: JellyfinClients
) : Interceptor {

    /** Resolve saved absolute URLs once, before DNS. Redirects must still pass the per-hop check below. */
    internal fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .addInterceptor { chain ->
            val request = chain.request()
            val owner = request.tag(ImageOwner::class.java)
            chain.proceed(if (owner == null) request else currentImage(request, owner))
        }
        .addNetworkInterceptor(this)

    private fun currentImage(request: Request, owner: ImageOwner): Request {
        val account = store.account(owner.account) ?: throw IOException("Image owner unavailable")
        val url = request.url
        val path = IMAGE_SUFFIX.find(url.encodedPath)?.groupValues?.get(1)
            ?: throw IOException("Unsupported Jellyfin image path")
        // Only the item and its rendering parameters belong to the saved cover. The owner supplies the whole base URL.
        val current = serverOf(account).newBuilder().addEncodedPathSegments(path).encodedQuery(url.encodedQuery).build()
        return if (current == url) request else request.newBuilder().url(current).build()
    }

    private fun serverOf(account: JellyfinAccount): HttpUrl =
        runCatching { JellyfinApiFactory.baseUrl(account.serverUrl) }.getOrNull()
            ?: throw IOException("Image server unavailable")

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val owner = request.tag(ImageOwner::class.java) ?: return chain.proceed(request)
        val account = store.account(owner.account) ?: throw IOException("Image owner unavailable")
        val server = serverOf(account)
        val sameOrigin = server.scheme == url.scheme && server.host == url.host && server.port == url.port
        val imagePath = url.encodedPath.startsWith(server.encodedPath) &&
            IMAGE.matches(url.encodedPath.removePrefix(server.encodedPath))
        if (!sameOrigin || !imagePath) throw IOException("Image outside the configured server")
        return chain.proceed(
            request.newBuilder().header(JellyfinAuthHeader.NAME, JellyfinAuthHeader.value(clients.info, account.token)).build()
        )
    }

    internal companion object {
        private val IMAGE = Regex("Items/[A-Za-z0-9_-]+/Images/Primary")
        private val IMAGE_SUFFIX = Regex("/(${IMAGE.pattern})$")
    }
}
