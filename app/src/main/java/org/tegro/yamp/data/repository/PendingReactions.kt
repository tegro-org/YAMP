package org.tegro.yamp.data.repository

import org.tegro.yamp.data.favourites.PendingFavourite
import org.tegro.yamp.data.favourites.Wanted
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef

/** A like or dislike that could not reach the server yet. */
data class PendingReaction(val trackId: String, val kind: Kind) {
    enum class Kind { LIKE, UNLIKE, DISLIKE }

    val saved: String get() = "${kind.name}:$trackId"
}

/**
 * The Yandex track reactions made without a connection. Since Phase 5b step 1 they are rows of the shared `pending_favourites`
 * queue (kind TRACK, ref `yandex:track:<id>`); this is the Yandex track's view of a row and the pure rule of the queue. Unit-tested.
 */
object PendingReactions {
    /** Only the last word about a track counts: a like taken back before it was sent is never sent. */
    fun add(queue: List<PendingReaction>, new: PendingReaction): List<PendingReaction> =
        queue.filterNot { it.trackId == new.trackId } + new

    fun parse(saved: String): PendingReaction? {
        val kind = PendingReaction.Kind.entries.firstOrNull { it.name == saved.substringBefore(':') } ?: return null
        val id = saved.substringAfter(':', "").takeIf { it.isNotEmpty() } ?: return null
        return PendingReaction(id, kind)
    }

    fun wantedOf(reaction: PendingReaction): Wanted = Wanted.valueOf(reaction.kind.name)

    /** The shared queue's row of a Yandex track as a reaction; null for a row of another kind or provider. */
    fun of(change: PendingFavourite): PendingReaction? {
        if (change.kind != FavKind.TRACK || change.item.provider != MediaRef.PROVIDER_YANDEX) return null
        return PendingReaction(change.item.id, PendingReaction.Kind.valueOf(change.wanted.name))
    }
}
