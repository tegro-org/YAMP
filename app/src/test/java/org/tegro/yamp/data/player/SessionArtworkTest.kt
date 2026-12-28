package org.tegro.yamp.data.player

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import coil3.asImage
import coil3.decode.DataSource
import coil3.network.httpHeaders
import coil3.request.SuccessResult
import coil3.request.allowHardware
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.provider.jellyfin.CoverOwner
import org.tegro.yamp.data.provider.yandex.YandexCover
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.jellyfin.JellyfinCover
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import java.io.IOException
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SessionArtworkTest {
    private val cover = JellyfinCover("https://music.example/", "song", "tag")
    private val song = Track(JellyfinRefs("test").track("song"), "Song", emptyList(), null, 30000L, cover, false)

    private val owner = AccountId("jellyfin:test:second")
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @After
    fun resetStore() {
        scope.cancel()
        BrowseArtwork.storedHash = { null }
    }

    @Test
    fun jellyfinUsesTheLargeAuthenticatedCoverOrTheDownloadedFile() {
        val uri = Uri.parse(coverUrlFor(song, owner)!!)
        assertEquals(BrowseArtwork.AUTHORITY, uri.authority)
        assertEquals(cover.url(1000), BrowseArtwork.urlOf(uri.lastPathSegment!!))
        assertEquals("asked for with the playing account's token", owner.value, BrowseArtwork.ownerOf(uri.lastPathSegment!!))
        val hash = "a".repeat(64)
        BrowseArtwork.storedHash = { url -> if (url == cover.url(1000)) hash else null }
        val stored = Uri.parse(coverUrlFor(song, owner)!!)
        assertEquals(BrowseArtwork.AUTHORITY, stored.authority)
        assertEquals(listOf("stored", hash), stored.pathSegments)
        assertNull(coverUrlFor(song.copy(cover = null), owner))
    }

    private class Images(val offline: Boolean) : BitmapLoader {
        override fun supportsMimeType(mimeType: String) = true
        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
            if (offline) Futures.immediateFailedFuture(IOException())
            else Futures.immediateFuture(Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888))

        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
            Futures.immediateFuture(Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888))
    }

    @Test
    fun jellyfinLoadsThroughThePlayerEvenWhenTheProviderFails() {
        val loader = SessionArtworkLoader(Images(offline = true), scope, context, log = {}) { request ->
            assertEquals(cover.url(1000), request.data)
            assertEquals(owner.value, request.httpHeaders[CoverOwner.HEADER])
            assertEquals(false, request.allowHardware)
            val image = Bitmap.createBitmap(900, 900, Bitmap.Config.ARGB_8888)
            SuccessResult(image.asImage(), request, DataSource.MEMORY_CACHE)
        }
        val uri = Uri.parse(coverUrlFor(song, owner)!!)
        // A second account preparing the same image must not change the first request's owner.
        coverUrlFor(song, AccountId.jellyfin("test", "another"))
        val both = embedded.buildUpon().setArtworkUri(uri).build()
        assertEquals(900, loader.loadBitmapFromMetadata(both)!!.get(5, TimeUnit.SECONDS).width)
        BrowseArtwork.storedHash = { "b".repeat(64) }
        val downloaded = MediaMetadata.Builder().setArtworkUri(Uri.parse(coverUrlFor(song, owner)!!)).build()
        assertEquals(900, loader.loadBitmapFromMetadata(downloaded)!!.get(5, TimeUnit.SECONDS).width)
    }

    private val embedded = MediaMetadata.Builder().setArtworkData(byteArrayOf(1), MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()

    @Test
    fun providerThenEmbeddedThumbnailAreFallbacksForJellyfin() {
        val both = embedded.buildUpon().setArtworkUri(Uri.parse(coverUrlFor(song, owner)!!)).build()
        fun loader(offline: Boolean) = SessionArtworkLoader(Images(offline), scope, context, log = {}) { throw IOException() }
        assertEquals(1000, loader(false).loadBitmapFromMetadata(both)!!.get(5, TimeUnit.SECONDS).width)
        assertEquals(200, loader(true).loadBitmapFromMetadata(both)!!.get(5, TimeUnit.SECONDS).width)
        assertEquals(200, loader(true).loadBitmapFromMetadata(embedded)!!.get().width)
        assertNull(loader(true).loadBitmapFromMetadata(MediaMetadata.EMPTY))
    }

    @Test
    fun yandexStillUsesMedia3Directly() {
        val track = song.copy(ref = TrackRef.yandex("song"), cover = YandexCover("covers.example/song/%%"))
        val url = coverUrlFor(track, AccountId.yandex("1"))
        assertEquals("https://covers.example/song/1000x1000", url)
        val both = embedded.buildUpon().setArtworkUri(Uri.parse(url)).build()
        val loader = SessionArtworkLoader(Images(offline = false), scope, context, log = {}) {
            throw AssertionError("Unexpected Jellyfin request")
        }
        assertEquals(1000, loader.loadBitmapFromMetadata(both)!!.get(5, TimeUnit.SECONDS).width)
        BrowseArtwork.storedHash = { "b".repeat(64) }
        coverUrlFor(song, owner)
        val stored = Uri.parse(coverUrlFor(track, AccountId.yandex("1"))!!)
        assertEquals(1000, loader.loadBitmap(stored).get(5, TimeUnit.SECONDS).width)
    }

    @Test
    fun stoppingTheServiceCancelsPendingArtwork() {
        val loader = SessionArtworkLoader(Images(offline = false), scope, context, log = {}) { awaitCancellation() }
        val both = embedded.buildUpon().setArtworkUri(Uri.parse(coverUrlFor(song, owner)!!)).build()
        val pending = loader.loadBitmapFromMetadata(both)!!
        scope.cancel()
        assertThrows(CancellationException::class.java) { pending.get(5, TimeUnit.SECONDS) }
    }
}
