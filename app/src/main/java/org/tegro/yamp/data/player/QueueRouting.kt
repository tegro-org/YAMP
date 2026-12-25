package org.tegro.yamp.data.player

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.fitsQueueOf

/** A queue of the user's own lists: not My Wave, a radio or an offline mix, whose content the app owns. */
internal fun isOrdinaryQueue(queue: PlayQueue): Boolean =
    queue.kind == QueueKind.STATIC && queue.origin != PlaybackController.OFFLINE_MIX_ORIGIN

/**
 * Whether the user's "Play next" / "Add to end" / "Add to queue…" may put [track] of [source] into [queue] (D124,
 * [fitsQueueOf] with both accounts). The offline mix takes none: its content is the app's. Pure; unit-tested.
 */
internal fun queueAcceptsEdit(track: TrackRef, source: AccountId, queue: PlayQueue): Boolean =
    queue.origin != PlaybackController.OFFLINE_MIX_ORIGIN && track.fitsQueueOf(queue.account?.let(::AccountId), source)

/**
 * Whether [queue] itself takes a tapped row of [rowAccount] (History, Search) instead of the row's own account's queue
 * (D35, D57, D84): the track fits the queue's account ([fitsQueueOf]), the queue is an ordinary one ([isOrdinaryQueue]: the
 * wave, a radio and the offline mix are never written into), and — a Jellyfin ref names the server, not the user — a
 * Jellyfin track whose row recorded a user goes to that user's queue only. A row with no account recorded (null) leaves a
 * Jellyfin track to the server. Pure; unit-tested.
 */
internal fun queueTakesRow(track: TrackRef, rowAccount: AccountId?, queue: PlayQueue): Boolean {
    val queueAccount = queue.account?.let(::AccountId)
    if (!track.fitsQueueOf(queueAccount) || !isOrdinaryQueue(queue)) return false
    val jellyfin = queueAccount?.provider == Provider.JELLYFIN
    return !jellyfin || rowAccount == null || rowAccount == queueAccount
}

/**
 * The account whose favourites the heart of a queue row writes to (Phase 11-a A): [queueAccount] — the queue's, or for the
 * Now playing row the playing entry's — when [track] fits it ([fitsQueueOf]: a radio / FM entry fits no account, a Jellyfin
 * track only an account on its own server, a local file only This device, a Yandex track any Yandex account), else null: the
 * row has no heart. A null [queueAccount] gives null: nothing to write to, and null never means "current". Pure; unit-tested.
 */
internal fun queueRowAccount(track: Track, queueAccount: AccountId?): AccountId? =
    queueAccount?.takeIf { track.ref.fitsQueueOf(it) }
