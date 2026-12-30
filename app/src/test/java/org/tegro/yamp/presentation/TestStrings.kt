package org.tegro.yamp.presentation

import android.app.Application
import androidx.annotation.StringRes
import androidx.test.core.app.ApplicationProvider
import org.tegro.yamp.R

/** Resolve labels using the locale of the current Robolectric test. */
internal fun testString(@StringRes id: Int, vararg args: Any): String =
    ApplicationProvider.getApplicationContext<Application>().getString(id, *args)

internal fun testTracks(count: Int): String =
    ApplicationProvider.getApplicationContext<Application>().resources.getQuantityString(R.plurals.queue_tracks, count, count)
