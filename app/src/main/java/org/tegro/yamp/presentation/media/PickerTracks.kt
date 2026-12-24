package org.tegro.yamp.presentation.media

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.tegro.yamp.domain.media.Track

/**
 * The tracks an "Add to playlist…" of the album / artist menu waits for. Each request has its own receiver: after Back, or a newer
 * request, an earlier one's answer is dropped, so what was chosen first cannot be added for the second choice.
 */
@Stable
internal class PickerTracks {
    /** What the current request loaded; null until it has. */
    var tracks by mutableStateOf<List<Track>?>(null)
        private set
    private var generation = 0

    class Request(val deliver: (List<Track>) -> Unit, val isCurrent: () -> Boolean)

    /** A new request: what an earlier one loaded, or will load, no longer counts. */
    fun request(): Request {
        drop()
        val mine = generation
        return Request(deliver = { if (mine == generation) tracks = it }, isCurrent = { mine == generation })
    }

    /** Back out of the picker: nothing is waited for. */
    fun drop() {
        generation++
        tracks = null
    }
}
