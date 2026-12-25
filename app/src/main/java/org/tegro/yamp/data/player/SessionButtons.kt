package org.tegro.yamp.data.player

import org.tegro.yamp.domain.queue.service
import android.content.Context
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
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
    enum class Kind { DISLIKE, LIKE, UNLIKE }

    /** The command of the heart in each state: never the same for "liked" and "not liked". Pure; unit-tested. */
    fun heartActionOf(kind: Kind): String = if (kind == Kind.UNLIKE) LIKED_ACTION else LIKE_ACTION

    /** A press of the heart, whichever of its two commands: the same as the app's heart. */
    fun isHeart(action: String): Boolean = action == LIKE_ACTION || action == LIKED_ACTION

    const val LIKE_ACTION = "org.tegro.yamp.LIKE"
    const val LIKED_ACTION = "org.tegro.yamp.LIKED"
    const val DISLIKE_ACTION = "org.tegro.yamp.DISLIKE"

    /**
     * The action as it is sent out, bound to the entry [target] it was drawn for (R2-7). Media3 compares commands by their
     * action alone and a legacy controller sends back nothing but the name, so the target is part of the name. Pure.
     */
    fun boundTo(action: String, target: String): String =
        "$action.${java.util.UUID.nameUUIDFromBytes(target.toByteArray())}"

    /** The plain action of a pressed [customAction], or null when it was drawn for another entry than [target]. Pure. */
    fun actionFor(customAction: String, target: String): String? =
        listOf(LIKE_ACTION, LIKED_ACTION, DISLIKE_ACTION).firstOrNull { boundTo(it, target) == customAction }

    /** What a controller that may react is offered while [target] is shown: without one, no reaction at all. */
    fun commandsFor(target: String?): SessionCommands {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
        if (target != null) {
            listOf(LIKE_ACTION, LIKED_ACTION, DISLIKE_ACTION).forEach { commands.add(command(it, target)) }
        }
        return commands.build()
    }

    private fun command(action: String, target: String) = SessionCommand(boundTo(action, target), Bundle.EMPTY)

    /**
     * Which buttons to show, left to right. Pure; unit-tested.
     *
     * The heart is offered when [canHeart]: the playing track's own account can favourite tracks (5b, docs/favourites.md §7 and
     * decision 2: Jellyfin and This device tracks get the same custom action as Yandex ones). "Не нравится" is offered when
     * [canDislike]: the Yandex dislike, or, for a track of Jellyfin or This device, the removal of the playing entry from the queue
     * (Phase 11-a, D119; before it was Yandex's alone). A station always has its favourite heart and nothing else. The default of
     * [canHeart] is the pre-5b rule (a Yandex track); [canDislike] has none, so a caller cannot forget it.
     */
    fun kindsFor(
        track: org.tegro.yamp.domain.media.Track?,
        liked: Boolean,
        canHeart: Boolean = track?.ref?.service == org.tegro.yamp.domain.account.Provider.YANDEX,
        canDislike: Boolean
    ): List<Kind> = when {
        track == null -> emptyList()
        track.isRadio -> listOf(heartKind(liked))
        else -> buildList {
            if (canDislike) add(Kind.DISLIKE)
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
        canDislike: Boolean,
        /** The key of the entry the buttons are drawn for; null (nothing shown) draws none. No default: a button is always bound. */
        target: String?
    ): List<CommandButton> =
        kindsFor(track.takeIf { target != null }, liked, canHeart, canDislike).map { kind ->
            val station = track?.isRadio == true
            when (kind) {
                Kind.DISLIKE -> CommandButton.Builder(CommandButton.ICON_THUMB_DOWN_UNFILLED)
                    .setCustomIconResId(R.drawable.ic_notification_dislike)
                    .setDisplayName(context.getString(R.string.cd_ne_nravitsya))
                    .setSessionCommand(command(DISLIKE_ACTION, checkNotNull(target)))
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
                    .setSessionCommand(command(heartActionOf(kind), checkNotNull(target)))
                    .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                    .build()
            }
        }
}
