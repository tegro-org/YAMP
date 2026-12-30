package org.tegro.yamp.presentation.queues

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.presentation.main.SaveAsPlaylistResult

/** What the snackbar says after "Save as playlist": all saved, or "Saved N of M tracks" when other providers' tracks were skipped. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SavedMessageTest {
    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    @Test
    fun `all tracks saved says the playlist was created`() {
        assertEquals("Created playlist “Solo drive”", savedMessage(resources, "Solo drive", SaveAsPlaylistResult.Saved(20, 20)))
    }

    @Test
    fun `skipped tracks say how many of the queue went in`() {
        assertEquals("Saved 18 of 20 tracks", savedMessage(resources, "Solo drive", SaveAsPlaylistResult.Saved(18, 20)))
        assertEquals("Saved 0 of 3 tracks", savedMessage(resources, "Solo drive", SaveAsPlaylistResult.Saved(0, 3)))
    }

    @Test
    @Config(qualifiers = "ru")
    fun `the Russian count follows the total`() {
        assertEquals("Сохранено 18 из 20 треков", savedMessage(resources, "Solo drive", SaveAsPlaylistResult.Saved(18, 20)))
        assertEquals("Сохранено 20 из 21 трека", savedMessage(resources, "Solo drive", SaveAsPlaylistResult.Saved(20, 21)))
    }

    @Test
    fun `a failure was already said`() {
        assertNull(savedMessage(resources, "Solo drive", SaveAsPlaylistResult.NotSaved))
    }
}
