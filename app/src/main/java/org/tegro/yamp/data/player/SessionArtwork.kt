package org.tegro.yamp.data.player

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import coil3.SingletonImageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.utils.CoverSize
import org.tegro.yamp.utils.cover

// Keep the player's request private, including for downloaded covers whose public URI only names a file.
// Only current and prepared items need this mapping. Coil owns the actual image cache.
private class JellyfinArtwork(val url: String, val owner: AccountId?)
private val sessionCovers = LruCache<Uri, JellyfinArtwork>(16)

/**
 * The engine item becomes the session's current item, including at a crossfade. Queue rows keep their own size.
 * [owner] is the account the track plays under: a Jellyfin cover is asked for with its token (R2-10).
 */
internal fun coverUrlFor(track: Track, owner: AccountId?): String? {
    val url = track.cover?.url(CoverSize.Large.px) ?: return null
    if (track.ref.service == Provider.JELLYFIN) {
        // Two users can share a URL, and even different providers can share a downloaded file.
        // Keep their session requests distinct without changing the provider path or Coil's cache key.
        val publicUri = BrowseArtwork.uriFor(url, owner) ?: return null
        val uri = publicUri.buildUpon().fragment(BrowseArtwork.keyOf("${owner?.value.orEmpty()}\n$url")).build()
        sessionCovers.put(uri, JellyfinArtwork(url, owner))
        return uri.toString()
    }
    return BrowseArtwork.storedUri(url) ?: url
}

/** Media3 normally picks embedded artwork first, even when it is a tiny thumbnail. */
@UnstableApi
internal class SessionArtworkLoader(
    private val delegate: BitmapLoader,
    private val scope: CoroutineScope,
    private val context: Context,
    private val log: (String) -> Unit,
    private val execute: suspend (ImageRequest) -> ImageResult = { SingletonImageLoader.get(context).execute(it) }
) : BitmapLoader by delegate {
    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val cover = sessionCovers.get(uri) ?: return delegate.loadBitmap(uri)
        val future = SettableFuture.create<Bitmap>()
        val job = scope.launch {
            try {
                val (bitmap, source) = withContext(Dispatchers.IO) {
                    val request = ImageRequest.Builder(context).cover(cover.url, CoverSize.Large, cover.owner)
                        .allowHardware(false).build()
                    when (val result = execute(request)) {
                        is SuccessResult -> result.image.toBitmap() to result.dataSource
                        is ErrorResult -> throw result.throwable
                    }
                }
                log("Jellyfin Coil $source ${bitmap.width}x${bitmap.height}")
                future.set(bitmap)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                // The provider may still have the file in its car artwork cache.
                log("Jellyfin Coil failed ${failure.javaClass.simpleName}, trying provider")
                future.setFuture(delegate.loadBitmap(uri))
            }
        }
        job.invokeOnCompletion { if (it is CancellationException) future.cancel(false) }
        future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
        return future
    }

    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
        val uri = metadata.artworkUri ?: return delegate.loadBitmapFromMetadata(metadata)
        val embedded = metadata.artworkData ?: return loadBitmap(uri)
        return Futures.catchingAsync(
            loadBitmap(uri),
            Exception::class.java,
            { failure ->
                if (failure is CancellationException) Futures.immediateCancelledFuture()
                else delegate.decodeBitmap(embedded)
            },
            MoreExecutors.directExecutor()
        )
    }
}
