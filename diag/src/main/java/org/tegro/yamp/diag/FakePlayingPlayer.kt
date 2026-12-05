package org.tegro.yamp.diag

import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Variants A and B: a player that reports a track and PLAYING without decoding anything, so the probe can test
 * whether the unit reacts to the media session's state alone (D1 of the design: "report playing").
 */
class FakePlayingPlayer(looper: Looper, item: MediaItem) : SimpleBasePlayer(looper) {

    private val data = MediaItemData.Builder("probe")
        .setMediaItem(item)
        .setDurationUs(3L * 60 * C.MICROS_PER_SECOND)
        .build()

    @Volatile
    private var playing = true

    override fun getState(): State = State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlaylist(listOf(data))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(0)
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setAudioAttributes(AudioAttributes.DEFAULT)
            .setVolume(0f)
            .build()

    fun setPlaying(value: Boolean) {
        playing = value
        invalidateState()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        playing = playWhenReady
        return Futures.immediateVoidFuture()
    }

    private companion object {
        val COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM
            )
            .build()
    }
}
