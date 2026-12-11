package org.tegro.yamp.data.network

import android.app.Application
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Moving the app between the head unit's screens destroys the activity and cancels this flow; the cancellation must
 * only unregister the callback, not run `awaitClose` a second time (b421 crash, 2026-12-08).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkMonitorTest {

    @Test
    fun aCancelledCollectorUnregistersWithoutCrashing() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val monitor = NetworkMonitor(context)

        val job = launch { monitor.isConnectedFlow.collect { } }
        runCurrent()
        assertEquals(1, Shadows.shadowOf(connectivity).networkCallbacks.size)

        job.cancelAndJoin()
        assertEquals(0, Shadows.shadowOf(connectivity).networkCallbacks.size)
    }
}
