package org.tegro.yamp.data.download

import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.player.OfflineMix
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.artistTracks
import org.tegro.yamp.domain.queue.MediaRef
import javax.inject.Inject
import javax.inject.Singleton

/** What an item holds as the service gave it. */
data class Expanded(
    val tracks: List<Track>,
    /**
     * Every part of the item came from the service and nothing of it is known to be missing. Only then may a refresh take
     * members out (docs/downloads.md, "A refresh is all-or-nothing"); otherwise it only adds.
     */
    val complete: Boolean,
    val title: String? = null,
    val coverUrl: String? = null
)

/** The answer to "what is in this item": its tracks, that it is gone for good, or that it could not be read. */
sealed interface Expansion {
    data class Found(val value: Expanded) : Expansion

    /** The service answered and the item is not there (a playlist deleted elsewhere): the only answer that removes an item. */
    data object Gone : Expansion

    /** Any failure: nothing is known, nothing is changed. */
    data class Failed(val error: ProviderError? = null) : Expansion
}

/**
 * The tracks of an album, artist, playlist or folder, read through the account that owns it (docs/downloads.md, Flows 2):
 * what the size popup counts and what a refresh compares with. A refresh ([fresh]) never reads a copy kept for the session or
 * saved earlier (a Jellyfin answer served from its own cache while the server is away is an error, not a list).
 * An artist is the add-to-queue expansion ([artistTracks]): every release of the full discography, only the tracks that
 * credit the artist, no limit of its own.
 */
@Singleton
class ItemExpansion internal constructor(private val providerOf: (AccountId) -> MusicProvider?) {
    @Inject
    constructor(registry: ProviderRegistry) : this({ registry.provider(it) })

    suspend fun expand(account: AccountId, type: String, ref: MediaRef, expand: String?, fresh: Boolean): Expansion {
        val provider = providerOf(account) ?: return Expansion.Failed()
        // A refresh reads through the providers' fresh variants: the service's answer of this call, never a saved or session copy
        return read(provider, type, ref, expand, fresh)
    }

    private suspend fun read(provider: MusicProvider, type: String, ref: MediaRef, expand: String?, fresh: Boolean): Expansion = when (type) {
        Downloads.ALBUM -> {
            val catalog = provider.catalog
            when (val album = if (fresh) catalog?.albumFresh(ref) else catalog?.album(ref)) {
                is Outcome.Ok -> Expansion.Found(
                    Expanded(
                        album.value.tracks,
                        complete = album.value.trackCount <= 0 || album.value.tracks.size >= album.value.trackCount,
                        title = album.value.title, coverUrl = album.value.cover?.key
                    )
                )
                is Outcome.Err -> Expansion.Failed(album.error)
                null -> Expansion.Failed()
            }
        }
        Downloads.PLAYLIST -> playlist(provider, ref, fresh)
        Downloads.FOLDER -> when (val tracks = if (fresh) provider.folders?.tracksFresh(ref) else provider.folders?.tracks(ref)) {
            is Outcome.Ok -> Expansion.Found(Expanded(tracks.value, complete = tracks.value.size < FOLDER_CAP))
            is Outcome.Err -> Expansion.Failed(tracks.error)
            null -> Expansion.Failed()
        }
        Downloads.ARTIST -> artist(provider, ref, expand, fresh)
        else -> Expansion.Failed()
    }

    private suspend fun playlist(provider: MusicProvider, ref: MediaRef, fresh: Boolean): Expansion {
        val library = provider.library
        val answer = when {
            library != null -> if (fresh) library.playlistTracksFresh(ref) else library.playlistTracks(ref)
            else -> when (val shown = provider.catalog?.playlist(ref)) {
                is Outcome.Ok -> Outcome.Ok(shown.value.tracks)
                is Outcome.Err -> shown
                null -> return Expansion.Failed()
            }
        }
        return when (answer) {
            is Outcome.Ok -> Expansion.Found(Expanded(answer.value, complete = true))
            // Only a successful answer says "gone"; a refresh sees it, a user's tap just fails
            is Outcome.Err -> if (answer.error == ProviderError.NotFound && fresh) Expansion.Gone else Expansion.Failed(answer.error)
        }
    }

    private suspend fun artist(provider: MusicProvider, ref: MediaRef, expand: String?, fresh: Boolean): Expansion {
        val catalog = provider.catalog ?: return Expansion.Failed()
        val page = when (val shown = if (fresh) catalog.artistFresh(ref) else catalog.artist(ref)) {
            is Outcome.Ok -> shown.value
            is Outcome.Err -> return Expansion.Failed(shown.error)
        }
        val title = page.artist.name
        val cover = page.artist.cover?.key
        if (expand == Downloads.EXPAND_POPULAR) return Expansion.Found(Expanded(page.popularTracks, complete = true, title = title, coverUrl = cover))
        val withExtras = expand == Downloads.EXPAND_EXTRAS
        val load: suspend (MediaRef) -> List<Track>? = { release ->
            val loaded = if (fresh) provider.catalog?.albumFresh(release) else provider.catalog?.album(release)
            (loaded as? Outcome.Ok)?.value?.tracks
        }
        // A release that failed to load: what did load can be added, nothing may be taken away
        var failed = false
        val all = artistTracks(page, withExtras) { release -> load(release).also { if (it == null) failed = true } }
        return Expansion.Found(Expanded(all, complete = !failed && page.releasesComplete, title = title, coverUrl = cover))
    }

    private companion object {
        /** The Jellyfin client stops listing a folder at this many tracks: an answer of that size is cut. */
        const val FOLDER_CAP = 10_000
    }
}

/** A track as a download row says it. */
fun Track.toDownloadTrack(): DownloadTrack = OfflineMix.snapshotOf(this).let {
    DownloadTrack(ref.id, it.ref, it.title.ifEmpty { ref.id }, it.artist, it.album, it.coverUrl, it.durationMs)
}
