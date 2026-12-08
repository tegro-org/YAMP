package org.tegro.yamp.data.provider.yandex

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import javax.inject.Inject
import javax.inject.Singleton

/** A playlist as the screens show it, with the service's revision that says when its tracks must be reloaded. */
data class PlaylistEntry(val playlist: Playlist, val revision: Int)

/**
 * The context account's playlists by ref (docs/phase-3-providers.md step 17): the screens hold neutral
 * [Playlist]s and open them by [MediaRef]; the service's own objects stay here. It only reads: every edit goes through
 * the account's `PlaylistEdit` capability (docs/playlist-editing.md).
 */
@Singleton
class YandexPlaylists @Inject constructor(private val repository: UserPlaylistsRepository) {

    /** The playlist last opened: it stays reachable while it is not in the list (another account's link). */
    private val ctx: AccountId get() = repository.contextAccount()

    @Volatile private var lastOpened: UserPlaylistDto? = null

    val entries: Flow<List<PlaylistEntry>> = repository.playlists.map { list -> list.mapNotNull { it.toEntry() } }

    /** The account context, whose list [entries] is. */
    fun contextAccount(): AccountId = ctx

    fun currentEntries(): List<PlaylistEntry> = repository.playlists.value.mapNotNull { it.toEntry() }

    fun entry(ref: MediaRef): PlaylistEntry? = serviceOf(ref)?.toEntry()

    /** [ref]'s tracks in playlist order; throws on a failed load (the screen says why). Null when it is gone. */
    suspend fun tracks(ref: MediaRef): List<Track>? {
        val service = serviceOf(ref) ?: return null
        lastOpened = service
        return repository.tracks(service).map { it.toTrack() }
    }

    suspend fun refresh() {
        repository.refresh()
    }

    private fun serviceOf(ref: MediaRef): UserPlaylistDto? =
        repository.playlists.value.firstOrNull { it.toPlaylist()?.ref == ref }
            ?: lastOpened?.takeIf { it.toPlaylist()?.ref == ref }

    private fun UserPlaylistDto.toEntry(): PlaylistEntry? = toPlaylist()?.let { PlaylistEntry(it, revision) }
}
