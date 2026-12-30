package org.tegro.yamp.presentation

import android.app.Application
import org.tegro.yamp.R
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.DownloadPlan
import org.tegro.yamp.data.download.ItemPhase
import org.tegro.yamp.data.download.ItemState
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.download.CountingDialog
import org.tegro.yamp.presentation.download.DownloadAsk
import org.tegro.yamp.presentation.download.SizeDialog
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.HiFiDialogDefaults
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.presentation.media.ItemDownloadMenu
import org.tegro.yamp.presentation.media.MediaMenuContent
import org.tegro.yamp.presentation.media.MediaTarget
import org.tegro.yamp.presentation.media.itemDownloadMenu
import org.tegro.yamp.presentation.media.mediaMenuRows
import org.tegro.yamp.ui.theme.YandexMusicTheme

/**
 * Per-item downloads (5a-6, boards `p5-dl-*`): the item menus in each download state, the size popup (counting, size, not
 * enough space). The first-run Cancel prompt and the removal confirmations are drawn by the same dialogs in [DownloadHost].
 */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class DownloadScreenshotsTest {
    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF2E5A3A), Color(0xFF1B3A2A))
    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        content()
                    }
                }
            }
        }
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    private val anna = AccountId.yandex("301")

    @Composable
    private fun Sheet(target: MediaTarget, download: ItemDownloadMenu) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(HiFiDialogDefaults.Container).padding(top = 20.dp)
            ) { MediaMenuContent(org.tegro.yamp.presentation.hifi.rememberMenuSheetLayout(), target, mediaMenuRows(target, true, download = download), null, download) {} }
        }
    }

    private val album = MediaTarget(
        MediaRef(MediaRef.PROVIDER_YANDEX, "album", "1"), "Night Drive", testString(R.string.media_album_word) + " · Мельница · 2009", null, isArtist = false,
        account = anna, artistRef = MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9"), artistName = "Мельница"
    )
    private val artist = MediaTarget(MediaRef(MediaRef.PROVIDER_YANDEX, "artist", "9"), "Мельница", testString(R.string.media_artist_word), null, isArtist = true, account = anna)
    private val playlist = MediaTarget.of(
        Playlist(MediaRef(MediaRef.PROVIDER_YANDEX, "playlist", "7"), "Road trip", 42, null, false), testString(R.string.media_playlist_word) + " · " + testTracks(42), anna,
        setOf(PlaylistOp.RENAME, PlaylistOp.DELETE)
    )

    private fun state(pending: Int, ended: Boolean, phase: ItemPhase = ItemPhase.RUNNING, done: Int = 12, type: String = Downloads.PLAYLIST) = ItemState(
        origin = DownloadOriginEntity(id = 1, account = anna.value, type = type, itemRef = playlist.ref.value, title = "Road trip", createdAt = 0),
        total = 42, done = done, pending = pending, failed = 0, bytes = 0, phase = phase, firstRunEnded = ended
    )

    @Test
    fun albumMenuWithDownload() {
        show { Sheet(album, itemDownloadMenu(album, anna, emptyList())) }
        snap("download_menu_album")
    }

    @Test
    fun artistMenuWithDownload() {
        show { Sheet(artist, itemDownloadMenu(artist, anna, emptyList())) }
        snap("download_menu_artist")
    }

    @Test
    fun playlistMenuWithDownload() {
        show { Sheet(playlist, itemDownloadMenu(playlist, anna, emptyList())) }
        snap("download_menu_playlist")
    }

    @Test
    fun menuDuringTheFirstRun() {
        show { Sheet(playlist, ItemDownloadMenu(active = state(pending = 30, ended = false))) }
        snap("download_menu_progress")
    }

    @Test
    fun menuAfterTheFirstRunWithRemove() {
        show { Sheet(playlist, ItemDownloadMenu(active = state(pending = 2, ended = true, done = 40), remove = true)) }
        snap("download_menu_sync")
    }

    @Test
    fun menuWhileWaitingForItsTurn() {
        show { Sheet(playlist, ItemDownloadMenu(active = state(pending = 42, ended = false, phase = ItemPhase.WAITING, done = 0))) }
        snap("download_menu_waiting")
    }

    @Test
    fun menuOfADownloadedItemOffersRemove() {
        show { Sheet(album, ItemDownloadMenu(remove = true)) }
        snap("download_menu_remove")
    }

    @Test
    fun popupCounting() {
        show { CountingDialog(DownloadAsk.Counting("Night Drive")) {} }
        snap("download_popup_counting")
    }

    @Test
    fun popupSize() {
        show { SizeDialog(DownloadAsk.Size("Night Drive", DownloadPlan(tracks = 6, onDevice = 2, bytes = 46_000_000, freeBytes = 38_200_000_000)), {}, {}) }
        snap("download_popup_size")
    }

    @Test
    fun popupNotEnoughSpace() {
        show { SizeDialog(DownloadAsk.Size("Мельница", DownloadPlan(tracks = 147, onDevice = 0, bytes = 1_600_000_000, freeBytes = 900_000_000)), {}, {}) }
        snap("download_popup_low")
    }

    private val names: (AccountId) -> String = { "Anna" }

    @Test
    fun cancelPromptOfAnItemInItsFirstRun() {
        val item = state(pending = 30, ended = false)
        show { org.tegro.yamp.presentation.download.CancelRunDialog(DownloadAsk.CancelRun(listOf(item), listOf("Road trip"), likes = false), names, {}, {}, {}) }
        snap("download_cancel_item")
    }

    @Test
    fun cancelPromptOfTheLikesSaysItTurnsAutoDownloadOff() {
        val item = state(pending = 30, ended = false, type = Downloads.LIKES)
        show { org.tegro.yamp.presentation.download.CancelRunDialog(DownloadAsk.CancelRun(listOf(item), listOf("Anna"), likes = true), names, {}, {}, {}) }
        snap("download_cancel_likes")
    }

    @Test
    fun removeConfirmationNamesTheDownloadAndWhatItFrees() {
        val item = state(pending = 0, ended = true, done = 42, type = Downloads.ALBUM)
        show { org.tegro.yamp.presentation.download.RemoveDialog(DownloadAsk.Remove(item, "Night Drive", 46_000_000), names, {}, {}) }
        snap("download_remove_album")
    }

    @Test
    fun removeConfirmationOfTheLikesSaysAutoDownloadGoesOff() {
        val item = state(pending = 0, ended = true, done = 168, type = Downloads.LIKES)
        show { org.tegro.yamp.presentation.download.RemoveDialog(DownloadAsk.Remove(item, "Anna", 1_200_000_000), names, {}, {}) }
        snap("download_remove_likes")
    }
}
