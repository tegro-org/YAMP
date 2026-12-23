package org.tegro.yamp.data.provider.yandex.repository

import android.util.Log
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.provider.yandex.toYandexTrack
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import org.tegro.yamp.data.repository.PlaylistDiff

/**
 * The user's own playlists (besides "Liked", which [LibraryRepository] handles). The list and each
 * playlist's tracks are cached per account; tracks are keyed by the playlist revision, so an unchanged
 * playlist opens without network.
 */
@Singleton
class UserPlaylistsRepository @Inject constructor(
    private val clients: YandexClients,
    private val authRepository: AuthRepository,
    private val libraryRepository: LibraryRepository,
    private val cacheManager: PlaylistCacheManager
) {
    /** [folder]'s API: an edit is made for the account whose playlist it is (docs/phase-2a-accounts.md §4). */
    private fun apiOf(folder: String): YandexMusicApi = clients.api(AccountId(folder))

    /** Serializes server refreshes and edits, so a refresh never overwrites a list mid-edit. */
    private val locks = java.util.concurrent.ConcurrentHashMap<AccountId, Mutex>()
    private fun lock(account: AccountId) = locks.getOrPut(account) { Mutex() }

    private val playlistsByAccount = java.util.concurrent.ConcurrentHashMap<String, List<UserPlaylistDto>>()

    private val changeSignals = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<Int>>()

    private fun signalOf(folder: String): MutableStateFlow<Int> = changeSignals.getOrPut(folder) { MutableStateFlow(0) }

    /**
     * [account]'s change signal: ticks after every write that changed its list or one of its playlists, and after a
     * refresh that found the list different (`MusicProvider.changes`).
     */
    fun changesOf(account: AccountId): StateFlow<Int> = signalOf(account.value).asStateFlow()

    /** [folder]'s list: held in memory, else read from its cache once. */
    private suspend fun playlistsOf(folder: String): List<UserPlaylistDto> = playlistsByAccount[folder]
        ?: cacheManager.loadUserPlaylists(folder).let { playlistsByAccount.putIfAbsent(folder, it) ?: it }

    /** [account]'s list from memory or its cache. */
    suspend fun playlistsFor(account: AccountId): List<UserPlaylistDto> {
        val session = authRepository.session(account) ?: return emptyList()
        val held = playlistsOf(account.value)
        return if (authRepository.session(account) === session) held else emptyList()
    }

    /** Clock of the read refresh below; a test moves it. */
    internal var now: () -> Long = System::currentTimeMillis
    private val readRefreshedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val refreshScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Give a fast refresh a chance, but slow servers must not hold a cached page or playlist picker. */
    suspend fun playlistsForRead(account: AccountId): List<UserPlaylistDto> {
        val session = authRepository.session(account) ?: return emptyList()
        val cached = playlistsFor(account)
        if (cached.isEmpty()) return readCurrent(account, session)
        val refresh = refreshScope.async { readCurrent(account, session) }
        val fresh = kotlinx.coroutines.withTimeoutOrNull(CACHED_READ_WAIT_MS) { refresh.await() }
        return if (authRepository.session(account) === session) fresh ?: cached else emptyList()
    }

    private suspend fun readCurrent(account: AccountId, session: Any): List<UserPlaylistDto> = lock(account).withLock {
        if (session !== authRepository.session(account)) return@withLock emptyList()
        val last = readRefreshedAt[account.value]
        if (last == null || now() - last >= READ_FRESH_MS) {
            readRefreshedAt[account.value] = now()
            refreshLocked(account, session)
        }
        if (authRepository.session(account) === session) playlistsOf(account.value) else emptyList()
    }

    /** [folder]'s playlists as the server has them now (without "Liked"). Throws on a failed request. */
    private suspend fun fetchLists(folder: String): List<UserPlaylistDto> =
        apiOf(folder).getUserPlaylists(libraryRepository.resolveUid(folder)).result.orEmpty()
            .filter { it.kindString.isNotEmpty() && it.kindString != LIKED_KIND }

    /** Accounts whose list came from the server at least once since the in-memory lists were last reset. */
    private val listedFromServer: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** @return true when the list was updated from the server. */
    suspend fun refresh(account: AccountId): Boolean = lock(account).withLock {
        refreshLocked(account, authRepository.session(account) ?: return@withLock false)
    }

    private suspend fun refreshLocked(account: AccountId, session: Any): Boolean {
        val folder = account.value
        return try {
            val list = fetchLists(folder)
            if (authRepository.session(account) !== session) return false
            publish(folder, list, changed = list != playlistsOf(folder))
            listedFromServer += folder
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Playlists refresh failed", e)
            false
        }
    }

    /**
     * Tracks in playlist order. When the server fails, the copy saved last, even of an older revision;
     * throws only when nothing was ever saved for this playlist.
     */
    suspend fun tracks(playlist: UserPlaylistDto, account: AccountId): List<TrackDetailsDto> {
        val session = authRepository.session(account) ?: return emptyList()
        val folder = account.value
        val kind = playlist.kindString
        cacheManager.loadPlaylistTracks(folder, kind, playlist.revision).takeIf { it.isNotEmpty() }?.let { return it }

        return try {
            val full = apiOf(folder).getUserPlaylist(playlist.ownerUid ?: libraryRepository.resolveUid(folder), kind).result
                ?: return emptyList()
            val tracks = resolveTracks(folder, full)
            if (authRepository.session(account) !== session) return emptyList()
            if (tracks.isNotEmpty()) cacheManager.savePlaylistTracks(folder, kind, full.revision, tracks)
            tracks
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (authRepository.session(account) !== session) return emptyList()
            val last = cacheManager.loadLastPlaylistTracks(folder, kind)
            if (last.isEmpty()) throw e
            Log.w(TAG, "Playlist $kind failed, showing the copy saved last", e)
            last
        }
    }

    /**
     * [kind]'s tracks as the server has them now, for a download's refresh (docs/downloads.md, all-or-nothing): the list and the
     * playlist are asked of the server, never read from the copy saved last, and a track whose details did not load is a failure,
     * not a shorter playlist. Null when the server answered and the playlist is not there. Throws on any failed request.
     * [owner]: another user's playlist the account liked (5b step 6b), asked by `owner:kind` and not looked up in the account's list.
     */
    suspend fun tracksFresh(kind: String, account: AccountId, owner: String? = null): List<TrackDetailsDto>? {
        val session = authRepository.session(account) ?: return null
        val folder = account.value
        val whose = owner ?: run {
            val known = fetchLists(folder).firstOrNull { it.kindString == kind } ?: return null
            known.ownerUid ?: libraryRepository.resolveUid(folder)
        }
        if (authRepository.session(account) !== session) return null
        val full = apiOf(folder).getUserPlaylist(whose, kind).result ?: error("Empty playlist $kind")
        check(full.tracks.all { it.trackId != null }) { "Playlist $kind: an entry names no track" }
        val ids = full.tracks.mapNotNull { it.trackId }.distinct()
        val tracks = resolveTracks(folder, full, if (owner != null) foreignKey(owner, kind) else kind)
        check(tracks.size == ids.size) { "Playlist $kind: ${ids.size - tracks.size} tracks did not load" }
        return tracks.takeIf { authRepository.session(account) === session }
    }

    /**
     * The tracks of another user's playlist that [account] liked (5b step 6b), in playlist order. Asked by `owner:kind`
     * (`users/{owner}/playlists/{kind}`; no list of the account's own is consulted) and cached under [foreignKey], so a playlist of
     * the account's own with the same number never meets it. The playlist is read from the server each time (its revision is not
     * known from the ref); when that fails the copy saved last is shown, and only a playlist never saved throws.
     */
    suspend fun foreignTracks(account: AccountId, owner: String, kind: String): List<TrackDetailsDto> {
        val session = authRepository.session(account) ?: return emptyList()
        val folder = account.value
        val key = foreignKey(owner, kind)
        return try {
            val full = apiOf(folder).getUserPlaylist(owner, kind).result ?: return emptyList()
            val tracks = resolveTracks(folder, full, key)
            if (authRepository.session(account) !== session) return emptyList()
            if (tracks.isNotEmpty()) cacheManager.savePlaylistTracks(folder, key, full.revision, tracks)
            tracks
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (authRepository.session(account) !== session) return emptyList()
            val last = cacheManager.loadLastPlaylistTracks(folder, key)
            if (last.isEmpty()) throw e
            Log.w(TAG, "Playlist $owner:$kind failed, showing the copy saved last", e)
            last
        }
    }

    /** Track metadata of a playlist fetched with its track list: cached for that revision, else embedded + fetched. */
    private suspend fun resolveTracks(folder: String, full: UserPlaylistDto, key: String = full.kindString): List<TrackDetailsDto> {
        cacheManager.loadPlaylistTracks(folder, key, full.revision).takeIf { it.isNotEmpty() }?.let { return it }
        val ids = full.tracks.mapNotNull { it.trackId }.distinct()
        val embedded = full.tracks.mapNotNull { it.track }.associateBy { it.idString }
        val fetched = libraryRepository.fetchMetadata(ids.filter { it !in embedded }, apiOf(folder)).associateBy { it.idString }
        return ids.mapNotNull { embedded[it] ?: fetched[it] }
    }

    // region Editing. Each call needs the network and throws on failure; the cache changes only on success.

    /** Capture the login before waiting for another edit. A re-login with the same UID is a different session. */
    private suspend inline fun <T> edit(account: AccountId, playlist: UserPlaylistDto?, block: () -> T): T {
        val session = authRepository.session(account) ?: error("Account unavailable")
        val owner = playlist?.ownerUid
        require(owner == null || owner == account.id) { "Playlist belongs to another account" }
        return lock(account).withLock {
            check(authRepository.session(account) === session) { "Login changed" }
            val result = block()
            check(authRepository.session(account) === session) { "Login changed" }
            result
        }
    }

    /** A new playlist, private (the visibility is sent, not left to the API's default). */
    suspend fun create(account: AccountId, title: String): UserPlaylistDto = edit(account, null) {
        val folder = account.value
        val known = knownListOf(folder)
        val created = apiOf(folder).createPlaylist(libraryRepository.resolveUid(folder), title.trim(), PRIVATE).result
            ?: error("Empty create response")
        publish(folder, listOf(created.copy(tracks = emptyList())) + known)
        created
    }

    /**
     * [folder]'s list to put a new playlist on. An account whose list was never loaded (nothing
     * cached, never read from the server) would be left with the new playlist alone, so the list is fetched first; when
     * that fails too, the account is marked stale instead (the next read refreshes it whatever the throttle says).
     */
    private suspend fun knownListOf(folder: String): List<UserPlaylistDto> {
        val held = playlistsOf(folder)
        if (held.isNotEmpty() || folder in listedFromServer) return held
        return try {
            fetchLists(folder).also { listedFromServer += folder }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Playlists of an account never loaded: not fetched before a create", e)
            readRefreshedAt.remove(folder)
            held
        }
    }

    suspend fun rename(account: AccountId, playlist: UserPlaylistDto, title: String): Unit = edit(account, playlist) {
        val folder = account.value
        val kind = playlist.kindString
        val renamed = apiOf(folder).renamePlaylist(libraryRepository.resolveUid(folder), kind, title.trim()).result
        val current = playlistsOf(folder).firstOrNull { it.kindString == kind } ?: playlist
        val updated = current.copy(
            title = renamed?.title ?: title.trim(),
            revision = renamed?.revision?.takeIf { it > 0 } ?: current.revision
        )
        if (updated.revision != current.revision) {
            // Same tracks under the new revision, so the playlist still opens without network
            cacheManager.loadPlaylistTracks(folder, kind, current.revision).takeIf { it.isNotEmpty() }
                ?.let { cacheManager.savePlaylistTracks(folder, kind, updated.revision, it) }
        }
        replace(folder, updated)
    }

    suspend fun delete(account: AccountId, playlist: UserPlaylistDto): Unit = edit(account, playlist) {
        val folder = account.value
        val kind = playlist.kindString
        apiOf(folder).deletePlaylist(libraryRepository.resolveUid(folder), kind)
        publish(folder, playlistsOf(folder).filterNot { it.kindString == kind })
        cacheManager.deletePlaylistTracks(folder, kind)
    }

    /** Adds [track] to the top of [playlist], like the official app. */
    /** [addTrack] for a track as the screens show it. */
    suspend fun addTrack(account: AccountId, playlist: UserPlaylistDto, track: org.tegro.yamp.domain.media.Track): AddTrackResult =
        addTrack(account, playlist, track.toYandexTrack())

    suspend fun addTrack(account: AccountId, playlist: UserPlaylistDto, track: TrackDetailsDto): AddTrackResult = edit(account, playlist) {
        val folder = account.value
        val api = apiOf(folder)
        val uid = libraryRepository.resolveUid(folder)
        val kind = playlist.kindString
        // The current server version: exact positions and revision, so an edit from another device is not lost
        val fresh = api.getUserPlaylist(uid, kind).result ?: error("Empty playlist response")
        if (fresh.tracks.any { it.trackId == track.idString }) return@edit AddTrackResult.ALREADY_THERE
        val albumId = track.albumId
            ?: libraryRepository.fetchMetadata(listOf(track.idString), api).firstOrNull()?.albumId
            ?: error("No album for track ${track.idString}")
        val before = resolveTracks(folder, fresh)
        val changed = api.changePlaylist(uid, kind, PlaylistDiff.insert(0, track.idString, albumId), fresh.revision).result
        applyTrackChange(folder, fresh, changed, listOf(track) + before)
        AddTrackResult.ADDED
    }

    /**
     * Adds [tracks] (an album, an artist's selection) to the top of [playlist] in one change, in their order; the
     * ones already there are skipped. Returns how many were added.
     */
    suspend fun addTracks(account: AccountId, playlist: UserPlaylistDto, tracks: List<org.tegro.yamp.domain.media.Track>): Int = edit(account, playlist) {
        val folder = account.value
        val api = apiOf(folder)
        val uid = libraryRepository.resolveUid(folder)
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind).result ?: error("Empty playlist response")
        val present = fresh.tracks.map { it.trackId }.toSet()
        val wanted = tracks.map { it.toYandexTrack() }.distinctBy { it.idString }.filter { it.idString !in present }
        if (wanted.isEmpty()) return@edit 0
        val missingAlbums = wanted.filter { it.albumId == null }.map { it.idString }
        val fetched = if (missingAlbums.isEmpty()) emptyMap()
        else libraryRepository.fetchMetadata(missingAlbums, api).associate { it.idString to it.albumId }
        val pairs = wanted.mapNotNull { t -> (t.albumId ?: fetched[t.idString])?.let { t.idString to it } }
        if (pairs.isEmpty()) return@edit 0
        val before = resolveTracks(folder, fresh)
        val added = wanted.filter { t -> pairs.any { it.first == t.idString } }
        val changed = api.changePlaylist(uid, kind, PlaylistDiff.insertAll(0, pairs), fresh.revision).result
        applyTrackChange(folder, fresh, changed, added + before)
        pairs.size
    }

    /** Removes every occurrence of [trackId] from [playlist]. */
    suspend fun removeTrack(account: AccountId, playlist: UserPlaylistDto, trackId: String): Unit = edit(account, playlist) {
        val folder = account.value
        val api = apiOf(folder)
        val uid = libraryRepository.resolveUid(folder)
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind).result ?: error("Empty playlist response")
        val positions = fresh.tracks.indices.filter { fresh.tracks[it].trackId == trackId }
        val after = resolveTracks(folder, fresh).filterNot { it.idString == trackId }
        val changed = if (positions.isEmpty()) null // already gone on the server
        else api.changePlaylist(uid, kind, PlaylistDiff.delete(positions), fresh.revision).result
        applyTrackChange(folder, fresh, changed, after)
    }

    /**
     * Removes the entries at [slots] (position, track id): each is checked against the server's current list first,
     * and when any entry there is not the track the caller saw nothing is saved and [PlaylistChangedException] is
     * thrown. Other copies of a track stay (unlike [removeTrack]).
     */
    suspend fun removeAt(account: AccountId, playlist: UserPlaylistDto, slots: List<Pair<Int, String>>): Unit = edit(account, playlist) {
        if (slots.isEmpty()) return@edit
        val folder = account.value
        val api = apiOf(folder)
        val uid = libraryRepository.resolveUid(folder)
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind).result ?: error("Empty playlist response")
        if (slots.any { (index, id) -> fresh.tracks.getOrNull(index)?.trackId != id }) throw PlaylistChangedException()
        val gone = slots.map { it.first }.toSet()
        val byId = resolveTracks(folder, fresh).associateBy { it.idString }
        val after = fresh.tracks.indices.filter { it !in gone }.mapNotNull { byId[fresh.tracks[it].trackId] }
        val changed = api.changePlaylist(uid, kind, PlaylistDiff.delete(gone), fresh.revision).result
        applyTrackChange(folder, fresh, changed, after)
    }

    /**
     * Moves the entry at [from] (checked to be [trackId]) so that it ends at index [to]. A stale view or a [to] past
     * the list throws [PlaylistChangedException]; nothing is saved.
     */
    suspend fun move(account: AccountId, playlist: UserPlaylistDto, from: Int, trackId: String, to: Int): Unit = edit(account, playlist) {
        val folder = account.value
        val api = apiOf(folder)
        val uid = libraryRepository.resolveUid(folder)
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind).result ?: error("Empty playlist response")
        val freshIds = fresh.tracks.mapNotNull { it.trackId }
        if (freshIds.size != fresh.tracks.size || freshIds.getOrNull(from) != trackId || to !in freshIds.indices) {
            throw PlaylistChangedException()
        }
        if (from == to) return@edit
        val target = freshIds.toMutableList().also { it.add(to, it.removeAt(from)) }
        val diff = PlaylistDiff.reorder(freshIds, target, albumLookup(api, fresh))
        val byId = resolveTracks(folder, fresh).associateBy { it.idString }
        val changed = api.changePlaylist(uid, kind, diff, fresh.revision).result
        applyTrackChange(folder, fresh, changed, target.mapNotNull { byId[it] })
    }

    /** Each track of [fresh] to its album id, asking the service for the ones the list does not carry. */
    private suspend fun albumLookup(api: YandexMusicApi, fresh: UserPlaylistDto): (String) -> String {
        val albums = fresh.tracks.associate { it.trackId to it.albumIdString }
        val missing = albums.filterValues { it == null }.keys.filterNotNull()
        val fetchedAlbums = if (missing.isEmpty()) emptyMap()
        else libraryRepository.fetchMetadata(missing, api).associate { it.idString to it.albumId }
        return { id -> albums[id] ?: fetchedAlbums[id] ?: error("No album for track $id") }
    }

    /**
     * Puts the playlist's tracks in [newOrder]. [shownOrder] is the order the user started from: if the
     * playlist changed elsewhere meanwhile, nothing is saved and [PlaylistChangedException] is thrown.
     */
    suspend fun reorder(account: AccountId, playlist: UserPlaylistDto, shownOrder: List<String>, newOrder: List<String>): Unit = edit(account, playlist) {
        require(newOrder.sorted() == shownOrder.sorted()) { "A new order must keep the same tracks" }
        val folder = account.value
        val api = apiOf(folder)
        val uid = libraryRepository.resolveUid(folder)
        val kind = playlist.kindString
        val fresh = api.getUserPlaylist(uid, kind).result ?: error("Empty playlist response")
        val freshIds = fresh.tracks.mapNotNull { it.trackId }
        if (freshIds.distinct() != shownOrder) throw PlaylistChangedException()
        // A track added twice keeps its copies together
        val target = newOrder.flatMap { id -> List(freshIds.count { it == id }) { id } }
        val diff = PlaylistDiff.reorder(freshIds, target, albumLookup(api, fresh))
        if (diff.isEmpty()) return@edit
        val byId = resolveTracks(folder, fresh).associateBy { it.idString }
        val changed = api.changePlaylist(uid, kind, diff, fresh.revision).result
        applyTrackChange(folder, fresh, changed, newOrder.mapNotNull { byId[it] })
    }

    suspend fun setPublic(account: AccountId, playlist: UserPlaylistDto, public: Boolean): Unit = edit(account, playlist) {
        val folder = account.value
        val kind = playlist.kindString
        val updated = apiOf(folder).setPlaylistVisibility(libraryRepository.resolveUid(folder), kind, if (public) "public" else PRIVATE).result
        val current = playlistsOf(folder).firstOrNull { it.kindString == kind } ?: playlist
        val revision = updated?.revision?.takeIf { it > 0 } ?: current.revision
        if (revision != current.revision) {
            cacheManager.loadPlaylistTracks(folder, kind, current.revision).takeIf { it.isNotEmpty() }
                ?.let { cacheManager.savePlaylistTracks(folder, kind, revision, it) }
        }
        replace(folder, current.copy(visibility = if (public) "public" else "private", revision = revision))
    }

    /** Stores the edited track list under the new revision and updates the playlist entry. */
    private suspend fun applyTrackChange(folder: String, fresh: UserPlaylistDto, changed: UserPlaylistDto?, tracks: List<TrackDetailsDto>) {
        val kind = fresh.kindString
        val revision = changed?.revision?.takeIf { it > 0 } ?: fresh.revision
        val current = playlistsOf(folder).firstOrNull { it.kindString == kind } ?: fresh
        val updated = current.copy(
            revision = revision,
            trackCount = tracks.size,
            cover = changed?.cover ?: current.cover,
            tracks = emptyList()
        )
        if (tracks.isEmpty()) cacheManager.deletePlaylistTracks(folder, kind)
        else cacheManager.savePlaylistTracks(folder, kind, revision, tracks)
        replace(folder, updated)
    }

    private suspend fun replace(folder: String, playlist: UserPlaylistDto) {
        val list = playlistsOf(folder)
        val kind = playlist.kindString
        publish(folder, if (list.any { it.kindString == kind }) list.map { if (it.kindString == kind) playlist else it } else listOf(playlist) + list)
    }

    /** A changed list wakes only the pages following this account. */
    private suspend fun publish(folder: String, list: List<UserPlaylistDto>, changed: Boolean = true) {
        playlistsByAccount[folder] = list
        cacheManager.saveUserPlaylists(folder, list)
        if (changed) signalOf(folder).update { it + 1 }
    }

    // endregion

    suspend fun forget(account: AccountId) = lock(account).withLock {
        playlistsByAccount.remove(account.value)
        readRefreshedAt.remove(account.value)
        listedFromServer.remove(account.value)
        Unit
    }

    enum class AddTrackResult { ADDED, ALREADY_THERE }

    /** The playlist changed on another device while the user was editing it. */
    class PlaylistChangedException : Exception("Playlist changed elsewhere")

    private companion object {
        const val TAG = "UserPlaylists"
        /**
         * The cache key of another user's playlist's tracks (5b step 6b). The account's own playlists are cached under their bare
         * kind, as always; a number alone would collide with an own playlist of the same number, so another owner's is `owner:kind`.
         */
        fun foreignKey(owner: String, kind: String) = "$owner:$kind"

        /** "Liked" is shown separately as the library itself. */
        const val LIKED_KIND = "3"
        const val PRIVATE = "private"
        /** How long another account's list read through its provider counts as fresh. */
        const val CACHED_READ_WAIT_MS = 250L
        const val READ_FRESH_MS = 20_000L
    }
}
