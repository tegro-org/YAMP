package org.tegro.yamp.presentation.account

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Hide / Unhide test rows: a debug build with the Developer section on, never a release. */
class ShowDebugAccountRowsTest {
    @Test
    fun aDebugBuildShowsThemOnlyWithDeveloperMode() {
        assertTrue(showDebugAccountRows(isDebug = true, developerMode = true))
        assertFalse(showDebugAccountRows(isDebug = true, developerMode = false))
    }

    @Test
    fun aReleaseBuildNeverShowsThem() {
        assertFalse(showDebugAccountRows(isDebug = false, developerMode = true))
        assertFalse(showDebugAccountRows(isDebug = false, developerMode = false))
    }
}
