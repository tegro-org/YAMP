package org.tegro.yamp.data.player

import org.tegro.yamp.domain.queue.service
import android.content.Context
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionCommand
import org.tegro.yamp.R

/**
 * The player's own buttons in the notification shade, on the lock screen and in the car: "Не нравится"
 * left of the transport controls and the heart right of them, as in the app's player. A station gets
 * only the heart (its favourite).
 *
 * The heart is two commands, [LIKE] while not liked and [LIKED] once liked, both doing the same as the app's
 * heart. As one command with only its picture changed, the shade of some phones and the music widgets of head
 * units took it for the same button and kept drawing the empty heart after a like: a new command is a new button
 * to them, drawn anew (upstream 1.14.8).
 */
@UnstableApi
internal object SessionButtons {
    // Built on first use: the choice of buttons below stays plain Kotlin (and unit-testable)
    val LIKE: SessionCommand by lazy { SessionCommand(LIKE_ACTION, Bundle.EMPTY) }
    val LIKED: SessionCommand by lazy { SessionCommand(LIKED_ACTION, Bundle.EMPTY) }
    val DISLIKE: SessionCommand by lazy { SessionCommand(DISLIKE_ACTION, Bundle.EMPTY) }

    enum class Kind { DISLIKE, LIKE, UNLIKE }

    /** The command of the heart in each state: never the same for "liked" and "not liked". Pure; unit-tested. */
    fun heartActionOf(kind: Kind): String = if (kind == Kind.UNLIKE) LIKED_ACTION else LIKE_ACTION

    /** A press of the heart, whichever of its two commands: the same as the app's heart. */
    fun isHeart(action: String): Boolean = action == LIKE_ACTION || action == LIKED_ACTION

    const val LIKE_ACTION = "org.tegro.yamp.LIKE"
    const val LIKED_ACTION = "org.tegro.yamp.LIKED"
    const val DISLIKE_ACTION = "org.tegro.yamp.DISLIKE"
    const val TARGET = "org.tegro.yamp.REACTION_TARGET"

    /**
     * Which buttons to show, left to right. Pure; unit-tested.
     *
     * The heart is offered when [canHeart]: the playing track's own account can favourite tracks (5b, docs/favourites.md §7 and
     * decision 2: Jellyfin and This device tracks get the same custom action as Yandex ones). "Не нравится" belongs to Yandex
     * tracks only. A station always has its favourite heart. The default of [canHeart] is the pre-5b rule (a Yandex track).
     */
    fun kindsFor(
        track: org.tegro.yamp.domain.media.Track?,
        liked: Boolean,
        canHeart: Boolean = track?.ref?.service == org.tegro.yamp.domain.account.Provider.YANDEX
    ): List<Kind> = when {
        track == null -> emptyList()
        track.isRadio -> listOf(heartKind(liked))
        else -> buildList {
            if (track.ref.service == org.tegro.yamp.domain.account.Provider.YANDEX) add(Kind.DISLIKE)
            if (canHeart) add(heartKind(liked))
        }
    }

    private fun heartKind(liked: Boolean) = if (liked) Kind.UNLIKE else Kind.LIKE

    /** What a press of a custom action does to the playing track. */
    enum class Tap { TOGGLE_LIKE, DISLIKE }

    /**
     * The press of [action] given the [kinds] offered for the playing track, or null when that track offers no such button (a
     * stale one on a shade that still draws the previous track's, a command from an app that guessed): nothing then reaches an
     * account. Pure; unit-tested.
     */
    fun tapOf(action: String, kinds: List<Kind>): Tap? = when {
        isHeart(action) && (Kind.LIKE in kinds || Kind.UNLIKE in kinds) -> Tap.TOGGLE_LIKE
        action == DISLIKE_ACTION && Kind.DISLIKE in kinds -> Tap.DISLIKE
        else -> null
    }

    fun buttonsFor(
        context: Context,
        track: org.tegro.yamp.domain.media.Track?,
        liked: Boolean,
        canHeart: Boolean = track?.ref?.service == org.tegro.yamp.domain.account.Provider.YANDEX,
        target: String? = null
    ): List<CommandButton> =
        kindsFor(track, liked, canHeart).map { kind ->
            val station = track?.isRadio == true
            when (kind) {
                Kind.DISLIKE -> CommandButton.Builder(CommandButton.ICON_THUMB_DOWN_UNFILLED)
                    .setCustomIconResId(R.drawable.ic_notification_dislike)
                    .setDisplayName(context.getString(R.string.cd_ne_nravitsya))
                    .setSessionCommand(DISLIKE.forTarget(target))
                    .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
                    .build()
                Kind.LIKE, Kind.UNLIKE -> CommandButton.Builder(
                    if (kind == Kind.UNLIKE) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
                )
                    .setCustomIconResId(if (kind == Kind.UNLIKE) R.drawable.ic_notification_liked else R.drawable.ic_notification_like)
                    .setDisplayName(
                        context.getString(
                            when {
                                kind == Kind.UNLIKE && station -> R.string.notification_station_unfavorite
                                kind == Kind.UNLIKE -> R.string.notification_unlike
                                station -> R.string.notification_station_favorite
                                else -> R.string.cd_nravitsya
                            }
                        )
                    )
                    // Liked and not liked are two commands, so every shade and widget draws the change
                    .setSessionCommand((if (kind == Kind.UNLIKE) LIKED else LIKE).forTarget(target))
                    .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                    .build()
            }
        }

    // Media3 compares commands by action, ignoring extras. Legacy clients can also drop the
    // bundle. Bind the action itself to the displayed entry, including when only the name returns.
    private fun actionFor(action: String, target: String): String =
        "$action.${java.util.UUID.nameUUIDFromBytes(target.toByteArray())}"

    private fun SessionCommand.forTarget(target: String?): SessionCommand =
        if (target == null) this else SessionCommand(actionFor(customAction, target), Bundle().apply { putString(TARGET, target) })

    fun commandsFor(item: PlayingItem?): SessionCommands {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
        if (item != null) {
            for (command in listOf(LIKE, LIKED, DISLIKE)) commands.add(command.forTarget(item.reactionKey))
        }
        return commands.build()
    }

    fun actionForItem(command: SessionCommand, item: PlayingItem): String? {
        val target = command.customExtras.getString(TARGET)
        if (target != null && target != item.reactionKey) return null
        return listOf(LIKE_ACTION, LIKED_ACTION, DISLIKE_ACTION).firstOrNull {
            command.customAction == actionFor(it, item.reactionKey)
        }
    }
}

/** Queue ownership is permanent. Two users can play the very same catalogue ref. */
internal val PlayingItem.reactionKey: String
    get() = "$queueId:$entryId:${track.ref.value}"
