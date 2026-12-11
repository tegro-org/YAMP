package org.tegro.yamp.data.provider.yandex

import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository.PlaylistChangedException
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.PlaylistUnavailableReason
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.gated
import org.tegro.yamp.domain.queue.MediaRef
import kotlin.coroutines.cancellation.CancellationException

/**
 * One Yandex account's playlist editing (docs/playlist-editing.md): [UserPlaylistsRepository]'s edits for [account],
 * whichever account the screens show. Everything is supported, unless the Plus gate refuses the account (read-only, reason NO_SUBSCRIPTION). A new playlist is private. Removing and moving go by
 * position and are checked against the server's current list (the repository's diff and revision handling):
 * a playlist that changed meanwhile, like a slot that no longer matches, is a [ProviderError.Conflict].
 */
class YandexPlaylistEditor(
    private val account: AccountId,
    private val repository: UserPlaylistsRepository,
    /** The Plus gate refuses this account (D101): the service answers every request of it with 451, so nothing is offered. */
    private val blockedByPlus: () -> Boolean = { false }
) : PlaylistEdit {

    override val supports: Set<PlaylistOp> get() = if (blockedByPlus()) emptySet() else PlaylistOp.entries.toSet()

    override val unavailableReason: PlaylistUnavailableReason? get() =
        if (blockedByPlus()) PlaylistUnavailableReason.NO_SUBSCRIPTION else null

    /** A playlist of another user that the account only liked is read-only; the editing calls would find nothing of it in the list anyway. */
    override fun canEdit(playlist: MediaRef): Boolean = !account.isForeignPlaylist(playlist)

    override suspend fun create(title: String, tracks: List<Track>): Outcome<Playlist> = gated(PlaylistOp.CREATE) {
        edited {
            val created = repository.create(account, title)
            // The playlist exists even if filling it fails: the failure is reported, the list shows it (as the screens did)
            val own = ownTracks(tracks)
            if (own.isNotEmpty()) repository.addTracks(account, created, own)
            val shown = repository.playlistsFor(account).firstOrNull { it.kindString == created.kindString } ?: created
            shown.toPlaylist() ?: return Outcome.Err(ProviderError.Unknown("The service sent a playlist without an id"))
        }
    }

    override suspend fun add(playlist: MediaRef, tracks: List<Track>): Outcome<Int> = gated(PlaylistOp.ADD) {
        edited {
            val dto = dtoOf(playlist) ?: return Outcome.Err(ProviderError.NotFound)
            repository.addTracks(account, dto, ownTracks(tracks))
        }
    }

    override suspend fun remove(playlist: MediaRef, at: List<PlaylistSlot>): Outcome<Unit> = gated(PlaylistOp.REMOVE) {
        edited {
            val dto = dtoOf(playlist) ?: return Outcome.Err(ProviderError.NotFound)
            repository.removeAt(account, dto, at.map { it.index to it.track.id })
        }
    }

    override suspend fun move(playlist: MediaRef, from: PlaylistSlot, to: Int): Outcome<Unit> = gated(PlaylistOp.MOVE) {
        edited {
            val dto = dtoOf(playlist) ?: return Outcome.Err(ProviderError.NotFound)
            repository.move(account, dto, from.index, from.track.id, to)
        }
    }

    override suspend fun rename(playlist: MediaRef, title: String): Outcome<Unit> = gated(PlaylistOp.RENAME) {
        edited {
            val dto = dtoOf(playlist) ?: return Outcome.Err(ProviderError.NotFound)
            repository.rename(account, dto, title)
        }
    }

    override suspend fun setPublic(playlist: MediaRef, public: Boolean): Outcome<Unit> = gated(PlaylistOp.SET_PUBLIC) {
        edited {
            val dto = dtoOf(playlist) ?: return Outcome.Err(ProviderError.NotFound)
            repository.setPublic(account, dto, public)
        }
    }

    override suspend fun delete(playlist: MediaRef): Outcome<Unit> = gated(PlaylistOp.DELETE) {
        edited {
            val dto = dtoOf(playlist) ?: return Outcome.Err(ProviderError.NotFound)
            repository.delete(account, dto)
        }
    }

    /** Only this service's tracks can be in its playlists (a radio station or another provider's track cannot). */
    private fun ownTracks(tracks: List<Track>): List<Track> = tracks.filter { it.ref.provider == MediaRef.PROVIDER_YANDEX }

    /** The account's playlist for [ref]: as held, else once more from the server (a list never loaded). */
    private suspend fun dtoOf(ref: MediaRef): UserPlaylistDto? {
        fun List<UserPlaylistDto>.match() = firstOrNull { it.toPlaylist()?.ref == ref }
        return repository.playlistsFor(account).match() ?: repository.playlistsForRead(account).match()
    }
}

/** A repository edit as an [Outcome]: [PlaylistChangedException] is a [ProviderError.Conflict], a 403 Forbidden. */
// The provider boundary (D73): whatever a repository throws stops here and becomes an error value
// The conflict exception only means "reload"; its kind is the whole message
@Suppress("TooGenericExceptionCaught", "SwallowedException")
private inline fun <T> edited(block: () -> T): Outcome<T> = try {
    Outcome.Ok(block())
} catch (e: CancellationException) {
    throw e
} catch (e: PlaylistChangedException) {
    Outcome.Err(ProviderError.Conflict)
} catch (e: Exception) {
    Outcome.Err(editErrorOf(e))
}
