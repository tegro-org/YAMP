package org.tegro.yamp.data.player

import android.graphics.Bitmap
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.utils.CoverSize

/**
 * The engine item becomes the session's current item, including at a crossfade. Queue rows keep their own size.
 * [owner] is the account the track plays under: a Jellyfin cover is asked for with its token (R2-10).
 */
internal fun coverUrlFor(track: Track, owner: AccountId?): String? {
    val url = track.cover?.url(CoverSize.Large.px) ?: return null
    // Media3 cannot send Jellyfin credentials. Use the same authenticated provider as the car browser.
    if (track.ref.service == Provider.JELLYFIN) return BrowseArtwork.uriFor(url, owner)?.toString()
    return BrowseArtwork.storedUri(url) ?: url
}

/** Media3 normally picks embedded artwork first, even when it is a tiny thumbnail. */
@UnstableApi
internal class SessionArtworkLoader(private val delegate: BitmapLoader) : BitmapLoader by delegate {
    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
        val uri = metadata.artworkUri ?: return delegate.loadBitmapFromMetadata(metadata)
        val embedded = metadata.artworkData ?: return delegate.loadBitmap(uri)
        return Futures.catchingAsync(
            delegate.loadBitmap(uri),
            Exception::class.java,
            { delegate.decodeBitmap(embedded) },
            MoreExecutors.directExecutor()
        )
    }
}
