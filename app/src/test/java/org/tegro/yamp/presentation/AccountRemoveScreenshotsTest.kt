package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.presentation.account.AccountEntry
import org.tegro.yamp.presentation.account.RemoveAccountDialog
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** The Remove confirmation in both languages (R2-9), for a Yandex and a Jellyfin account. */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class AccountRemoveScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private val yandex = accountEntries(listOf(testYandex()), emptyList(), emptyList()).single()
    private val jellyfin = accountEntries(emptyList(), listOf(testJellyfinRow()), emptyList()).single()

    private fun snap(entry: AccountEntry, name: String) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                Box(Modifier.fillMaxSize()) { RemoveAccountDialog(entry, onlySource = false, onConfirm = {}, onDismiss = {}) }
            }
        }
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        captureScreenRoboImage("src/test/screenshots/$name.png", options)
    }

    @Test
    fun removeYandex() = snap(yandex, "account-remove-yandex")

    @Test
    fun removeJellyfin() = snap(jellyfin, "account-remove-jellyfin")

    @Test
    @Config(qualifiers = "+ru")
    fun removeYandexInRussian() = snap(yandex, "account-remove-yandex-ru")

    @Test
    @Config(qualifiers = "+ru")
    fun removeJellyfinInRussian() = snap(jellyfin, "account-remove-jellyfin-ru")
}
