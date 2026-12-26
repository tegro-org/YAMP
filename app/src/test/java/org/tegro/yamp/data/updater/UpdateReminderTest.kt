package org.tegro.yamp.data.updater

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UpdateReminderTest {
    @Test
    fun laterSurvivesReopeningPreferencesForOneVersionOnly() {
        val app = RuntimeEnvironment.getApplication()
        val now = 1000L
        UpdateSchedule.postpone(app, "1.2", now)
        val reopened: Context = app.createPackageContext(app.packageName, 0)
        assertTrue(UpdateSchedule.postponed(reopened, "1.2", now + 86_399_999))
        assertFalse(UpdateSchedule.postponed(reopened, "1.3", now + 1))
        assertFalse(UpdateSchedule.postponed(reopened, "1.2", now + 86_400_000))
    }
}
