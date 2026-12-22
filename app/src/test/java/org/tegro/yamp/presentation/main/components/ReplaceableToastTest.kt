package org.tegro.yamp.presentation.main.components

import android.app.Application
import android.widget.Toast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.tegro.yamp.R
import org.tegro.yamp.presentation.SettingsAt
import org.tegro.yamp.presentation.accountsUi

/** The version row's toasts replace each other, so a quick run of taps leaves no backlog of stale counts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h1100dp", application = Application::class)
class ReplaceableToastTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun aSecondToastCancelsTheFirstAndOnlyTheLatestIsCurrent() {
        val toast = ReplaceableToast(context)

        toast.show("3 more taps")
        val first = ShadowToast.getLatestToast()
        toast.show("2 more taps")
        val second = ShadowToast.getLatestToast()

        assertTrue(shadowOf(first).isCancelled)
        assertFalse(shadowOf(second).isCancelled)
        assertEquals("2 more taps", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun theVersionRowCountsDownInOneToastAndTheUnlockReplacesIt() {
        compose.setContent { SettingsAt(SettingsPage.ABOUT, accountsUi(), SettingsUiState()) }
        val version = compose.onNodeWithText(context.getString(R.string.settings_version, org.tegro.yamp.BuildConfig.VERSION_NAME))
        val seen = mutableListOf<Toast>()

        repeat(7) {
            version.performClick()
            ShadowToast.getLatestToast()?.takeIf { it !in seen }?.let { seen += it }
        }

        // Taps 4, 5 and 6 each showed a count, the 7th the unlock message: four toasts, the last one alone is current
        assertEquals(4, seen.size)
        assertTrue(seen.dropLast(1).all { shadowOf(it).isCancelled })
        assertFalse(shadowOf(seen.last()).isCancelled)
        assertEquals(context.getString(R.string.developer_enabled), ShadowToast.getTextOfLatestToast())
    }
}
