package org.tegro.yamp.utils

import android.content.Context
import coil3.SingletonImageLoader
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import org.tegro.yamp.BuildConfig
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.common.isRadio

private const val RESOURCE_SCHEME = "android.resource://"

/** The size placeholder of a Jellyfin cover template (`JellyfinCover.SIZE`). */
private const val SIZE_PLACEHOLDER = "{px}"

/** Application ids YAMP shipped under before the current one (D16, D55). */
private val LEGACY_APP_IDS = setOf("org.tegro.yamp")

/**
 * The three sizes a cover is ever loaded in. One cover used to be fetched in six sizes (100…1000 px),
 * each a separate download; with three, every screen that shows a cover at a similar size shares one
 * file in the cache.
 */
enum class CoverSize(val px: Int) {
    /** Track rows, the mini-player, the queue, the blurred background, the colour of the app. */
    Small(200),
    /** Cards, playlist and album covers, the notification and the car's browse lists. */
    Medium(400),
    /** The full-screen player and the car's big cover. */
    Large(1000);

    internal val spec: String get() = "${px}x$px"

    /** The memory-cache key of [url] at this size: the same for every screen that shows it. */
    fun memoryKey(url: String): String = "$url|$px"

    companion object {
        /** The size tier for an image shown about [px] pixels wide. Pure; unit-tested. */
        fun forPixels(px: Int): CoverSize = when {
            px <= Small.px -> Small
            px <= Medium.px -> Medium
            else -> Large
        }
    }
}

/**
 * A loadable URL for a cover: a bundled `android.resource://` image as it is, a Yandex template
 * ("…/%%") at [size], anything else unchanged.
 */
fun String?.toCoverUrl(size: CoverSize): String? {
    if (this == null) return null
    if (startsWith(RESOURCE_SCHEME)) {
        // A bundled image saved under an earlier application id points at our own resources: re-home it
        val authority = removePrefix(RESOURCE_SCHEME).substringBefore('/')
        return if (authority in LEGACY_APP_IDS) {
            RESOURCE_SCHEME + BuildConfig.APPLICATION_ID + removePrefix(RESOURCE_SCHEME + authority)
        } else {
            this
        }
    }
    // A Jellyfin cover (step 23): the server scales it, the size goes into the query
    if (contains(SIZE_PLACEHOLDER)) return replace(SIZE_PLACEHOLDER, size.px.toString())
    if (!contains("%%")) return this
    return (if (startsWith("http")) this else "https://$this").replace("%%", size.spec)
}

/** A Jellyfin image URL resolved at one of the three sizes: `fillWidth=400&fillHeight=400`. */
private val JELLYFIN_SIZED = Regex("fillWidth=(200|400|1000)&fillHeight=\\1(?=&|$)")
private const val JELLYFIN_TEMPLATE = "fillWidth={px}&fillHeight={px}"

/**
 * A Jellyfin image: `scheme://host[:port][/subpath]/Items/<id>/Images/…`, or that key already without its server (idempotent). Group 1 is
 * `Items/<id>/Images/…`, everything the server does not decide: the id, the image type and the query (size, tag). The host, the port,
 * any user info and a reverse proxy's sub-path before `Items/` are the server's address and not part of the image.
 */
private val JELLYFIN_IMAGE = Regex("^(?:(?i:https?)://[^/?#]+(?:/[^?#]*?)?/)?(Items/[^/?#]+/Images/.*)$")

/** A Yandex image URL resolved at one of the three sizes: the last segment `400x400`. */
private val YANDEX_SIZED = Regex("/(200|400|1000)x\\1$")
private val URL_SCHEME = Regex("^https?://")
private const val YANDEX_PLACEHOLDER = "%%"

/**
 * Whether [cover] is a size template and not one fixed URL: a Jellyfin `{px}` key, a Yandex `%%` key, or any Jellyfin image URL or key
 * (a Jellyfin cover is always the one image at every size, whichever host it was addressed to, see [normalizeCoverKey]). Only a template
 * stands for the image at every size: a fixed URL that merely ends in `/200x200` is that one URL (docs/phase-5c §5).
 */
fun isCoverTemplate(cover: String): Boolean =
    cover.contains(SIZE_PLACEHOLDER) || cover.endsWith(YANDEX_PLACEHOLDER) || JELLYFIN_IMAGE.matches(cover)

/**
 * The key one image has at every size and on every server (5c-3): a Jellyfin image `scheme://host[:port][/subpath]/Items/<id>/Images/…`
 * becomes `Items/<id>/Images/…` (host, port and any sub-path dropped, the query with its `tag` kept) and its
 * `fillWidth=(200|400|1000)&fillHeight=\1` becomes `{px}`; so a cover the app saved before the server's address changed, and the same
 * cover under the new address, are one key. A Yandex trailing `/(200|400|1000)x\1` becomes `/%%` and its scheme is dropped (a stored key
 * has none, the URL the image loader sees has one). A key already in that form is returned as it is. Anything else is returned as it is.
 * Pure. A FIXED url that ends in `/200x200` is normalised like any other, so the caller decides which keys may be compared in this form:
 * `StoredCovers` files only [isCoverTemplate] keys under it and keeps a fixed key as it is.
 *
 * A Jellyfin key is relative to a server. Callers must also retain its stable server ID.
 */
fun normalizeCoverKey(cover: String): String {
    JELLYFIN_IMAGE.matchEntire(cover)?.let { return JELLYFIN_SIZED.replace(it.groupValues[1], JELLYFIN_TEMPLATE) }
    // Another address shape that carries a Jellyfin-sized query keeps its host (as before)
    if (JELLYFIN_SIZED.containsMatchIn(cover)) return JELLYFIN_SIZED.replace(cover, JELLYFIN_TEMPLATE)
    if (cover.endsWith("/$YANDEX_PLACEHOLDER") || YANDEX_SIZED.containsMatchIn(cover)) {
        return YANDEX_SIZED.replace(cover.replace(URL_SCHEME, ""), "/$YANDEX_PLACEHOLDER")
    }
    return cover
}

/**
 * A cover request at one of the three sizes. Its memory key is shared by every screen, and while a
 * bigger cover loads the small one already in memory (from a row or the mini-player) shows in its
 * place, so the cover never appears as an empty square.
 */
fun ImageRequest.Builder.cover(uri: String?, size: CoverSize, owner: AccountId? = null): ImageRequest.Builder {
    val url = uri.toCoverUrl(size) ?: return data(null)
    val account = owner?.takeIf { it.provider == Provider.JELLYFIN && JELLYFIN_IMAGE.matches(url) }
    fun cacheKey(at: String): String {
        val relative = JELLYFIN_IMAGE.matchEntire(at)?.groupValues?.get(1)
        return if (account == null || relative == null) at else "${account.value}|$relative"
    }
    if (account == null) data(url) else {
        data(OwnedCover(url, account))
        diskCacheKey(cacheKey(url))
    }
    size(size.px)
    memoryCacheKey(size.memoryKey(cacheKey(url)))
    if (size != CoverSize.Small) {
        uri.toCoverUrl(CoverSize.Small)?.let { placeholderMemoryCacheKey(CoverSize.Small.memoryKey(cacheKey(it))) }
    }

    return this
}

internal data class OwnedCover(val url: String, val owner: AccountId)

/**
 * Fetches covers before they are shown: the playing track and the next ones in the player's size and
 * in the small one, so opening the player or moving on finds them ready.
 */
fun prefetchCovers(context: Context, tracks: List<Track>, sizes: List<CoverSize>, owner: AccountId? = null) {
    val loader = SingletonImageLoader.get(context)
    for (track in tracks) {
        if (track.isRadio) continue
        for (size in sizes) loader.enqueue(ImageRequest.Builder(context).cover(track.coverUri, size, owner).build())
    }
}

private val BROWSER_USER_AGENT_HEADERS = coil3.network.NetworkHeaders.Builder()
    .set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
    .build()

/** Some radio logo hosts (Wikimedia) reject requests without a browser User-Agent. */
fun ImageRequest.Builder.browserUserAgent(): ImageRequest.Builder = httpHeaders(BROWSER_USER_AGENT_HEADERS)
