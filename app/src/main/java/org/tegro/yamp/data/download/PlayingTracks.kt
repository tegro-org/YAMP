package org.tegro.yamp.data.download

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * The tracks the player has open or is about to open: the playing one and the next (docs/downloads.md, "Hard constraint"). A file
 * of one of them is never deleted or moved from under it; the delete or move waits until the track leaves. Read from what the
 * controller already exposes: nothing here touches playback.
 */
interface PlayingTracks {
    /** The ids now. Memory only. */
    fun now(): Set<String>

    /** The ids each time they change. */
    val changes: Flow<Set<String>>

    /** Nothing is playing (tests, nothing wired). */
    object None : PlayingTracks {
        override fun now(): Set<String> = emptySet()
        override val changes: Flow<Set<String>> = emptyFlow()
    }
}
