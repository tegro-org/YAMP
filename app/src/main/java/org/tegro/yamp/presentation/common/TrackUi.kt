package org.tegro.yamp.presentation.common

import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.service

/*
 * What screens read off a neutral Track (docs/phase-3-providers.md steps 12–15): the same values the screens took
 * from the Yandex track DTO before, so the migration changes no pixel.
 */

/**
 * The provider's own id of the track (the Yandex `12345` / `12345:678`, the station id of an FM station). Read off
 * the ref's text, so a track the service sent without an id gives "" instead of failing to parse.
 */
val Track.id: String get() = ref.value.substringAfter(':').substringAfter(':')

/** An FM station dressed as a track: no duration, a logo instead of a cover. */
val Track.isRadio: Boolean get() = ref.value.startsWith(MediaRef.PROVIDER_RADIO + ":")

/**
 * The pre-5b rule: like and dislike for Yandex tracks only. The player's heart is now decided by the track's own account
 * (`TrackHearts`, docs/favourites.md §7); this stays the default of a screen drawn without the app's providers (a preview, a
 * screenshot test) and the rule of [supportsDislikes].
 */
val Track.supportsLikes: Boolean get() = !isRadio && ref.service == org.tegro.yamp.domain.account.Provider.YANDEX

/**
 * The pre-Phase 11-a "Не нравится" rule: a Yandex track only. Revised by Phase 11-a (2026-12-23, D119): a track of a signed-in Jellyfin or
 * This device account has a dislike too (it removes the playing entry from the queue); the app asks `TrackReactions.dislikeOffered` with
 * the playing entry's account. This stays the default of a screen drawn without the app's providers (a preview, a screenshot test). Not
 * the wave's gate: that is [supportsWaveControl], so "Start radio" stays Yandex's (docs/phase-11a-queue-and-player.md §B).
 */
val Track.supportsDislikes: Boolean get() = supportsLikes

/**
 * "Start radio" and the wave's own controls: Yandex tracks only (D54 / D65), whatever sources get a dislike.
 */
val Track.supportsWaveControl: Boolean get() = supportsLikes

/** The cover as the image helpers take it (a size template, a bundled image or a full URL); null without one. */
val Track.coverUri: String? get() = cover?.key

/** The artists' names, comma-separated; empty when the track names none. */
val Track.artistNames: String get() = artists.joinToString { it.name }

/** "Artist · Album" — the artist alone when the album is unknown, the album alone when no artist is named; empty when neither. */
val Track.artistAlbumLine: String
    get() = listOf(artistNames, album?.title.orEmpty().trim()).filter { it.isNotEmpty() }.joinToString(" · ")

/** A playlist's cover as the image helpers take it; null without one. */
val Playlist.coverUri: String? get() = cover?.key
