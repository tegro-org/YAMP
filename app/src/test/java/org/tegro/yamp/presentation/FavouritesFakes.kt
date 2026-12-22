package org.tegro.yamp.presentation

import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Folder
import org.tegro.yamp.domain.media.FolderLevel
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Folders
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/** A track of the fakes; [available] false is a file that is gone (listed, but not to be played). */
internal fun favTrack(id: String, available: Boolean = true) =
    Track(TrackRef.of("test", id), "Track $id", emptyList(), album = null, durationMs = null, cover = null, explicit = false, available = available)

/**
 * A provider whose favourites ([liked]) and folders ([folders]) the test controls, for the Play / Shuffle of the Library and of
 * Home's groups (Phase 11 B7). [liked] may suspend, to make a read slow.
 */
internal class FavouritesProvider(
    override val account: AccountId,
    private val liked: suspend () -> Outcome<List<Track>>,
    override val folders: Folders? = null
) : MusicProvider {
    override val streams = object : StreamResolver {
        override fun cached(track: TrackRef): ResolvedStream? = null
        override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
        override fun invalidate(track: TrackRef) = Unit
    }
    override val library = object : Library {
        override suspend fun likedTracks(): Outcome<List<Track>> = liked()
        override suspend fun playlists(): Outcome<List<Playlist>> = Outcome.Ok(emptyList())
        override suspend fun playlistTracks(playlist: MediaRef): Outcome<List<Track>> = Outcome.Err(ProviderError.NotFound)
    }
}

/** A tree of "This device": the root's own [rootTracks] and one folder per entry of [folderTracks] (null: that folder fails to read). */
internal class FakeFolders(
    private val folderTracks: Map<String, List<Track>?>,
    private val rootTracks: List<Track> = emptyList(),
    private val rootFails: Boolean = false
) : Folders {
    private fun ref(id: String) = MediaRef("test", "folder", id)
    override suspend fun root(): Outcome<FolderLevel> =
        if (rootFails) Outcome.Err(ProviderError.Network)
        else Outcome.Ok(FolderLevel(folderTracks.keys.map { Folder(ref(it), it, cover = null) }, rootTracks))
    override suspend fun level(folder: MediaRef): Outcome<FolderLevel> = Outcome.Err(ProviderError.NotFound)
    override suspend fun tracks(folder: MediaRef): Outcome<List<Track>> =
        folderTracks[folder.id]?.let { Outcome.Ok(it) } ?: Outcome.Err(ProviderError.Network)
}
