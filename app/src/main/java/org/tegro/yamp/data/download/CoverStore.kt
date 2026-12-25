package org.tegro.yamp.data.download

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.data.provider.jellyfin.CoverOwner
import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tegro.yamp.di.ProviderBaseClient
import org.tegro.yamp.utils.CoverSize
import org.tegro.yamp.utils.toCoverUrl
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** A cover image on disk: its SHA-256 [hash] and whether this call wrote the file ([created]) or found it there. */
internal data class SavedCover(val hash: String, val created: Boolean)

/**
 * The local images of downloaded items (5c-2, docs/phase-5c-download-covers-and-badges.md §2): one file per distinct image,
 * `filesDir/download-covers/<sha256>.img`, whatever its source or format (the image loader decodes by content). The name is the
 * content hash, so the same bytes fetched under another URL (Jellyfin has one URL per song and the same picture behind them)
 * are one file; which rows use it is in the cache database (`coverHash`), not here.
 *
 * Background work only: a call blocks on the network and the disk, never from the main thread. It never throws and never writes
 * a half image: the bytes go to a temporary file in the same folder and are renamed into place.
 */
@Singleton
class CoverStore internal constructor(
    private val dir: File,
    private val client: OkHttpClient
) {
    /**
     * [client] is the providers' base client (no Yandex credentials, [ProviderBaseClient]) with the Jellyfin image auth in front
     * of it: a signed-in account's server gets that account's header and no other host gets anything ([auth] looks at the host).
     */
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ProviderBaseClient base: OkHttpClient,
        auth: org.tegro.yamp.data.provider.jellyfin.JellyfinImageAuth
    ) : this(File(context.filesDir, DIR), clientFor(base, auth))

    /** The file of the image with [hash]; it may not be there (a missing file is for the caller to fall back from). */
    fun file(hash: String): File = File(dir, "$hash$EXTENSION")

    /** Every file in the folder, images and leftover temporary files alike: what the orphan sweep ([CoverCleanup]) goes through. */
    internal fun entries(): List<File> = dir.listFiles()?.filter { it.isFile }.orEmpty()

    /** Deletes the image with [hash]; true when a file was there and went. [CoverCleanup] decides whether anything still uses it. */
    internal fun delete(hash: String): Boolean = file(hash).delete()

    /**
     * Fetches the cover at [url] and keeps it: the hash of the image, or null when it could not be had (no connection, an HTTP
     * error, not an image, over the size cap, a disk error). Cover placeholders are resolved at the canonical 1000 px
     * ([CoverSize.Large]); a fixed-size URL is fetched as it is. A file already there for that hash is not written again.
     */
    suspend fun store(url: String, owner: AccountId? = null): String? = save(url, owner)?.hash

    internal suspend fun save(url: String, owner: AccountId?): SavedCover? = withContext(Dispatchers.IO) {
        val target = fetchUrl(url) ?: return@withContext null
        try {
            val bytes = fetch(target, owner) ?: return@withContext null
            val hash = sha256(bytes)
            val file = file(hash)
            if (file.exists()) return@withContext SavedCover(hash, created = false)
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return@withContext null
            write(bytes, file)?.let { SavedCover(hash, created = true) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            // The URL may carry a tag or a key: only the kind of failure is logged
            Log.w(TAG, "A cover was not stored: ${e.javaClass.simpleName}")
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "A cover was not stored: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The URL to fetch for a stored cover key: placeholders at 1000 px; null for what is not a web address (a bundled image). */
    private fun fetchUrl(url: String): String? =
        url.toCoverUrl(CoverSize.Large)?.takeIf { it.startsWith("https://") || it.startsWith("http://") }

    private fun fetch(url: String, owner: AccountId?): ByteArray? {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .apply { CoverOwner.headerValue(owner)?.let { header(CoverOwner.HEADER, it) } }.build()
        return client.newCall(request).execute().use { response ->
            val body = response.body
            val image = body.contentType()?.type == "image"
            when {
                !response.isSuccessful || !image -> null
                body.contentLength() > MAX_BYTES -> null
                else -> body.byteStream().readCapped(MAX_BYTES)
            }
        }
    }

    /** Writes [bytes] to a temporary file next to [file] and renames it; the temporary file never stays. Null on a disk error. */
    private fun write(bytes: ByteArray, file: File): File? {
        val part = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, dir)
        return try {
            part.outputStream().use { it.write(bytes) }
            // Same folder, so the rename is atomic: a reader sees the whole image or none
            if (part.renameTo(file) || file.exists()) file else null
        } finally {
            part.delete()
        }
    }

    companion object {
        /** The folder under `filesDir`; the orphan sweep ([CoverCleanup]) lists it. */
        const val DIR = "download-covers"
        const val EXTENSION = ".img"
        const val TEMP_PREFIX = "cover"
        const val TEMP_SUFFIX = ".tmp"

        /** The size cap of one image: a 1000 px cover is about 60 KB; what is larger is not a cover (the car provider's cap). */
        const val MAX_BYTES = 4L * 1024 * 1024
        private const val TIMEOUT_S = 20L
        private const val TAG = "CoverStore"
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android) YAMP"
        private const val HEX = 16
        private const val BYTE_MASK = 0xff

        /**
         * The client of the store: [base] with [auth] in front, so the account's header is on the request before anything else
         * sees it (the logging interceptor redacts it). Not the app's default client, which carries the Yandex token.
         */
        internal fun clientFor(base: OkHttpClient, auth: Interceptor): OkHttpClient = base.newBuilder()
            .apply { interceptors().add(0, Interceptor { chain -> auth.intercept(chain) }) }
            .connectTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .build()

        internal fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { (it.toInt() and BYTE_MASK).toString(HEX).padStart(2, '0') }
    }
}

/** At most [max] bytes of the stream; null when there are more. */
private fun InputStream.readCapped(max: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        total += n
        if (total > max) return null
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

private const val BUFFER = 8 * 1024
