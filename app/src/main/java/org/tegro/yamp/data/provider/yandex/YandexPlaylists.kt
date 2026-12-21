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
 * A Yandex account's playlists by ref (docs/phase-3-providers.md step 17): the screens hold neutral [Playlist]s and open
 * them by [MediaRef]; the service's own objects stay here. Every call names its account (Phase 11, D115); there is no
 * "current" one. It only reads: every edit goes through the account's `PlaylistEdit` capability (docs/playlist-editing.md).
 */
@Singleton
class YandexPlaylists @Inject constructor(private val repository: UserPlaylistsRepository) {

    /** The playlist last opened, with its account: it stays reachable while it is not in the account's list (another user's link). */
    @Volatile private var lastOpened: Pair<AccountId, UserPlaylistDto>? = null

    /** [account]'s playlists, live. */
    fun entries(account: AccountId): Flow<List<PlaylistEntry>> = repository.playlistsFlow(account).map { list -> list.mapNotNull { it.toEntry() } }

    /** [account]'s playlists as held in memory now; null until they are read. */
    fun currentEntries(account: AccountId): List<PlaylistEntry>? = repository.heldPlaylists(account)?.mapNotNull { it.toEntry() }

    fun entry(account: AccountId, ref: MediaRef): PlaylistEntry? = serviceOf(account, ref)?.toEntry()

    /** [ref]'s tracks of [account] in playlist order; throws on a failed load (the screen says why). Null when it is gone. */
    suspend fun tracks(account: AccountId, ref: MediaRef): List<Track>? {
        val service = serviceOf(account, ref) ?: return null
        lastOpened = account to service
        return repository.tracks(service, account).map { it.toTrack() }
    }

    suspend fun refresh(account: AccountId) {
        repository.refresh(account)
    }

    private fun serviceOf(account: AccountId, ref: MediaRef): UserPlaylistDto? =
        repository.heldPlaylists(account).orEmpty().firstOrNull { it.toPlaylist()?.ref == ref }
            ?: lastOpened?.takeIf { it.first == account && it.second.toPlaylist()?.ref == ref }?.second

    private fun UserPlaylistDto.toEntry(): PlaylistEntry? = toPlaylist()?.let { PlaylistEntry(it, revision) }
}
