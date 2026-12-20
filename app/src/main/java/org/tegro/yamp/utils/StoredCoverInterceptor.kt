package org.tegro.yamp.utils

import coil3.intercept.Interceptor
import coil3.request.ImageResult
import org.tegro.yamp.data.download.StoredCovers

/**
 * Serves a downloaded item's cover from its local file (5c-3, docs/phase-5c-download-covers-and-badges.md §5). A request whose data is a
 * cover URL that a download stored an image for continues with the file as its data; everything else, and a cover whose file is gone,
 * continues untouched and loads from the network as before. The request keeps its memory-cache keys (they name the remote URL), so a
 * local and a remote load of one cover share one memory entry.
 *
 * Thread: Coil 3.6.3 runs a request's interceptors in the caller's context (`interceptorCoroutineContext` is empty by default), which
 * for a composable cover is the main thread. The lookup is a map read; the file check is [StoredCovers.fileFor], which moves to IO
 * and only for a cover that has an image, so a cover with none costs no thread switch.
 */
internal class StoredCoverInterceptor(private val covers: () -> StoredCovers?) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val cover = chain.request.data as? String ?: return chain.proceed()
        val file = covers()?.fileFor(cover) ?: return chain.proceed()
        return chain.withRequest(chain.request.newBuilder().data(file).build()).proceed()
    }
}
