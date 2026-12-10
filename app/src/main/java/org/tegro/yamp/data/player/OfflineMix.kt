package org.tegro.yamp.data.player

import org.tegro.yamp.domain.media.AlbumBrief
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Cover
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.QueueSummary
import org.tegro.yamp.domain.queue.TrackRef

/**
 * The offline mix's tracks from the Playback cache (docs/playback-cache.md, "Offline mix"): what a cached track is is
 * kept as a [TrackSnapshot] with its entry, so the mix can name and show it with no network. Pure; unit-tested.
 */
internal object OfflineMix {
    /**
     * The complete [entries] in the order to play them with no signal: what has not been heard first, then what was
     * heard longest ago ([heardLately] by track id). A track that no snapshot names cannot be shown and is left out, and
     * a track cached under two accounts is listed once.
     */
    fun playOrder(entries: Collection<CachedTrack>, heardLately: (String) -> Boolean): List<CachedTrack> =
        entries.filter { it.snapshot != null }
            .sortedWith(compareBy({ heardLately(it.trackId) || it.played != null }, { it.played ?: it.added }))
            .distinctBy { it.snapshot?.ref }

    /**
     * One account's mix (docs/downloads.md, "The offline mix"): its [cached] tracks first (what has not been heard first, as
     * [playOrder] gave them) that are not downloads too, then its [downloaded] tracks that play, shuffled; each track once.
     * [playable] says whether a downloaded copy plays in the sound the account uses.
     */
    fun mixOf(
        cached: List<Track>,
        downloaded: List<Track>,
        playable: (String) -> Boolean,
        shuffle: (List<Track>) -> List<Track> = { it.shuffled() }
    ): List<Track> = (cached.filterNot { playable(it.idString) } + shuffle(downloaded.filter { playable(it.idString) })).distinctBy { it.idString }

    /** How many tracks [mixOf] gives, from ids alone (the queue list's row): [cached] with a snapshot, [downloadedIds] that play. */
    fun countOf(cached: Collection<CachedTrack>, downloadedIds: Collection<String>, playable: (String) -> Boolean): Int =
        (cached.filter { it.snapshot != null }.map { it.trackId }.filterNot(playable) + downloadedIds.filter(playable)).toSet().size

    /** The mix queue [account] owns, if it has one: the queue the fallback and the row play in (a mix holds its own account's tracks). */
    fun queueOf(queues: List<QueueSummary>, account: String): QueueSummary? =
        queues.firstOrNull { it.queue.origin == PlaybackController.OFFLINE_MIX_ORIGIN && it.queue.account == account }

    fun snapshotOf(track: Track): TrackSnapshot = TrackSnapshot(
        ref = track.ref.value,
        title = track.title,
        artist = track.artists.joinToString { it.name },
        album = track.album?.title,
        coverUrl = track.coverUri,
        durationMs = track.durationMs
    )

    fun trackOf(snapshot: TrackSnapshot): Track = Track(
        ref = TrackRef(snapshot.ref),
        title = snapshot.title,
        artists = snapshot.artist.takeIf { it.isNotEmpty() }?.let { listOf(ArtistBrief(null, it)) }.orEmpty(),
        album = snapshot.album?.let { AlbumBrief(null, it) },
        durationMs = snapshot.durationMs,
        cover = snapshot.coverUrl?.let(::SnapshotCover),
        explicit = false
    )

    /**
     * A cover as the snapshot kept it: the provider's own key, a size template (`%%` for Yandex, `{px}` for Jellyfin) or
     * a URL that has one size.
     */
    private data class SnapshotCover(override val key: String) : Cover {
        override fun url(sizePx: Int): String = when {
            key.contains(YANDEX_SIZE) -> (if (key.startsWith("http")) key else "https://$key").replace(YANDEX_SIZE, "${sizePx}x$sizePx")
            else -> key.replace(JELLYFIN_SIZE, sizePx.toString())
        }
    }

    private const val YANDEX_SIZE = "%%"
    private const val JELLYFIN_SIZE = "{px}"
}
