package org.tegro.yamp.domain.provider

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.AlbumKind
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import java.util.Locale

// "All of an artist": the one expansion behind play now, play next, add to end, "Add to queue…" and
// "Add to playlist…", and for whatever else takes a whole artist (the artist download).

private const val PARALLEL_ALBUM_LOADS = 4

/**
 * The releases "all albums" takes, oldest first (a release without a year last, the page's order kept among
 * equals): proper albums, plus singles, compilations and appearances when [withExtras].
 */
fun artistReleases(page: ArtistPage, withExtras: Boolean): List<Album> {
    val releases = if (withExtras) page.albums + page.alsoAlbums else page.albums.filter { it.kind == AlbumKind.ALBUM }
    return releases.distinctBy { it.ref }.sortedWith(compareBy(nullsLast()) { it.year })
}

/** The releases the artist only appears on: in [ArtistPage.alsoAlbums] and not among their own. */
fun artistAppearances(page: ArtistPage): List<Album> {
    val own = page.albums.mapTo(HashSet()) { it.ref }
    return page.alsoAlbums.filter { it.ref !in own }.distinctBy { it.ref }
}

/**
 * Whether [track] credits the page's artist: by id. Where ids come from tags ([ArtistPage.matchNames]) also a
 * credit that names them among several ("A & B", "A, B" left as one name, or a second record of the same artist).
 */
private fun creditsArtist(page: ArtistPage, track: Track): Boolean = track.artists.any { credit ->
    credit.ref == page.artist.ref || (page.matchNames && nameParts(page.artist.name) in nameParts(credit.name))
}

/** A track that names no artist at all. */
private fun isUncredited(page: ArtistPage, track: Track): Boolean =
    track.artists.all { it.ref != null && it.ref == page.unknownArtist }

/**
 * What the artist gives of one release's [tracks], in their order: those crediting them (features and
 * collaborations among them), whoever's release it is. A track naming nobody stays only on an [own] release, so a
 * badly tagged album of theirs does not vanish. May be empty.
 */
private fun artistTracksOn(page: ArtistPage, own: Boolean, tracks: List<Track>): List<Track> =
    tracks.filter { creditsArtist(page, it) || (own && isUncredited(page, it)) }

/** A name cut at the joints of a shared credit, "|a|b|", so that one name can be looked up inside another. */
private fun nameParts(name: String): String {
    val plain = WHITESPACE.replace(name.trim().lowercase(Locale.ROOT).replace('ё', 'е'), " ")
    return "|" + JOINTS.split(plain).filter { it.isNotEmpty() }.joinToString("|") + "|"
}

private val WHITESPACE = Regex("""\s+""")

/** What stands between the artists of one credit; the words only between spaces or after a bracket. */
private val JOINTS = Regex("""\s*(?:[;,&/+()\[\]\u0000]|(?<=[\s(\[])(?:feat\.?|ft\.?|featuring|with|vs\.?|x)(?=\s))\s*""")

/**
 * The artist's tracks of every release [artistReleases] names, release after release. [albumTracks] loads one
 * release (a few at a time); one that gives null is left out. The same song on two releases comes twice.
 */
suspend fun artistTracks(
    page: ArtistPage,
    withExtras: Boolean,
    albumTracks: suspend (MediaRef) -> List<Track>?
): List<Track> = coroutineScope {
    val notOwn = artistAppearances(page).mapTo(HashSet()) { it.ref } + page.guestAlbums
    val gate = Semaphore(PARALLEL_ALBUM_LOADS)
    artistReleases(page, withExtras).map { release ->
        async {
            val tracks = gate.withPermit { albumTracks(release.ref) }.orEmpty()
            artistTracksOn(page, release.ref !in notOwn, tracks)
        }
    }.awaitAll().flatten()
}
