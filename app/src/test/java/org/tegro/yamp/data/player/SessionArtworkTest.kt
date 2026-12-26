package org.tegro.yamp.data.player

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.provider.jellyfin.JellyfinCover
import org.tegro.yamp.provider.jellyfin.JellyfinRefs
import java.io.IOException

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SessionArtworkTest {
    private val cover = JellyfinCover("https://music.example/", "song", "tag")
    private val song = Track(JellyfinRefs("test").track("song"), "Song", emptyList(), null, 30000L, cover, false)

    private val owner = AccountId("jellyfin:test:second")

    @After
    fun resetStore() {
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
        assertEquals("content://${BrowseArtwork.AUTHORITY}/stored/$hash", coverUrlFor(song, owner))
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
    fun embeddedThumbnailIsUsedOnlyWhenTheLargeCoverIsUnavailable() {
        val embedded = MediaMetadata.Builder().setArtworkData(byteArrayOf(1), MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
        val both = embedded.buildUpon().setArtworkUri(Uri.parse(coverUrlFor(song, owner)!!)).build()
        val online = SessionArtworkLoader(Images(offline = false))
        val offline = SessionArtworkLoader(Images(offline = true))
        assertEquals(1000, online.loadBitmapFromMetadata(both)!!.get().width)
        assertEquals(200, offline.loadBitmapFromMetadata(both)!!.get().width)
        assertEquals(200, online.loadBitmapFromMetadata(embedded)!!.get().width)
        assertNull(online.loadBitmapFromMetadata(MediaMetadata.EMPTY))
    }
}
