package org.tegro.yamp.data.provider.yandex.repository

import android.util.Log
import org.tegro.yamp.data.account.AccountStatusWriter
import org.tegro.yamp.data.account.StatusAnswer
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.providerErrorOf
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import org.tegro.yamp.data.repository.PendingReaction
import org.tegro.yamp.data.repository.PendingReactions
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.MediaRef

/**
 * The user's library (liked tracks) and the catalog charts, shared by all screens.
 *
 * Every load is single-flight: concurrent callers join the request already running instead of starting
 * another one, so app start produces one sync instead of the 2-4 duplicated loads it used to.
 * Likes are synced incrementally: one light request for the liked IDs and the revision; metadata is
 * fetched only for tracks that are not cached yet.
 */
@Singleton
class LibraryRepository @Inject constructor(
    private val clients: YandexClients,
    private val authRepository: AuthRepository,
    private val cacheManager: PlaylistCacheManager,
    /** Re-keys a provisional account's data once its uid is known (Phase 2a); tests pass none. */
    private val accountKeys: org.tegro.yamp.data.cache.CacheKeyMigration = org.tegro.yamp.data.cache.CacheKeyMigration.None
) {
    /** [folder]'s API: every call is made for the account whose data it changes (docs/phase-2a-accounts.md §4). */
    private fun apiOf(folder: String): YandexMusicApi = clients.api(AccountId(folder))

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Library job failed", e) }
    )

    private val _isSyncingLikes = MutableStateFlow(false)
    /** Aggregate progress for the root; individual pages use their own refresh outcome. */
    val isSyncingLikes: StateFlow<Boolean> = _isSyncingLikes.asStateFlow()
    private val _likesSyncFailed = MutableStateFlow(false)
    val likesSyncFailed: StateFlow<Boolean> = _likesSyncFailed.asStateFlow()

    private val _likesChanged = MutableSharedFlow<AccountId>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** An account whose likes a sync found changed: its files follow. */
    val likesChanged: SharedFlow<AccountId> = _likesChanged.asSharedFlow()

    private class Likes(val tracks: List<TrackDetailsDto>, val ids: Set<String>)
    private val likesByAccount = MutableStateFlow<Map<String, Likes>>(emptyMap())

    /** The state of one account's sync (5a-5): each account loads, fails and retries on its own. */
    private data class SyncState(val syncing: Boolean = false, val failure: Throwable? = null, val syncedAtNanos: Long? = null)
    private val syncStates = java.util.concurrent.ConcurrentHashMap<String, SyncState>()

    private class SyncResult(val changed: Boolean, val failure: Throwable? = null)

    private val likesMutex = Mutex()
    /** One sync per account at a time; another account's sync runs beside it. */
    private class SyncRun(val session: Any, val job: Deferred<SyncResult>)
    private val likesSyncs = java.util.concurrent.ConcurrentHashMap<String, SyncRun>()
    private val charts = java.util.concurrent.ConcurrentHashMap<AccountId, Charts>()

    private class ChartList(val queries: List<String>) {
        val tracks = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
        val paging = Mutex()
        var next = 2
    }

    private class Charts {
        val hits = ChartList(HITS_QUERIES)
        val trends = ChartList(TRENDS_QUERIES)
        val refresh = Mutex()
        var loaded = false
    }

    private fun chartsOf(account: AccountId) = charts.computeIfAbsent(account) { Charts() }
    fun weeklyHits(account: AccountId) = chartsOf(account).hits.tracks.asStateFlow()
    fun trendTracks(account: AccountId) = chartsOf(account).trends.tracks.asStateFlow()

    /**
     * [folder]'s likes: held in memory, else read from its cache once. Null when the cache could not be read: a storage error
     * is not an empty list, so it is neither returned as one nor remembered as one.
     */
    private suspend fun likesOrNull(folder: String): Likes? {
        val session = authRepository.session(AccountId(folder)) ?: return null
        likesByAccount.value[folder]?.let { return it }
        val cached = cacheManager.loadLikedTracksOrNull(folder) ?: return null
        if (session !== authRepository.session(AccountId(folder))) return null
        val loaded = Likes(cached, cached.map { it.idString }.toSet())
        likesByAccount.update { if (folder in it) it else it + (folder to loaded) }
        return likesByAccount.value[folder] ?: loaded
    }

    /** [likesOrNull] for what only shows the likes: an unreadable cache shows as empty this once and is read again next time. */
    private suspend fun likesOf(folder: String): Likes = likesOrNull(folder) ?: Likes(emptyList(), emptySet())

    /**
     * [account]'s saved liked ids in the list's order, for the downloads' keep rule: from memory, else from the cache; null
     * when the cache could not be read (never an empty list then). A list never saved is an empty one.
     */
    suspend fun likedIdsOrNull(account: AccountId): Set<String>? {
        likesByAccount.value[account.value]?.let { return it.ids }
        return cacheManager.loadLikedIdsOrNull(account.value)?.let { LinkedHashSet(it) }
    }

    /** [account]'s liked tracks from memory or its cache. */
    suspend fun likedTracksOf(account: AccountId): List<TrackDetailsDto> = likesOf(account.value).tracks

    fun likedIdsOf(account: AccountId): Set<String> = likesByAccount.value[account.value]?.ids.orEmpty()

    /** The cache is read on first collect. */
    fun likedIdsFlow(account: AccountId): Flow<Set<String>> =
        likesByAccount.map { held -> (held[account.value] ?: likesOf(account.value)).ids }.distinctUntilChanged()

    fun likedTracksFlow(account: AccountId): Flow<List<TrackDetailsDto>> =
        likesByAccount.map { held -> (held[account.value] ?: likesOf(account.value)).tracks }.distinctUntilChanged()

    /** The account's liked albums, newest first (gap (e): Library and the car's Albums tab). Throws on a network error. */
    suspend fun likedAlbumsOf(account: AccountId): List<org.tegro.yamp.data.dto.AlbumDto> {
        val folder = account.value
        val session = authRepository.session(account) ?: error("Account unavailable")
        return apiOf(folder).getLikedAlbums(resolveUid(folder)).result.orEmpty().mapNotNull { it.album }
            .also { if (authRepository.session(account) === session) likedAlbumsByAccount[folder] = it }
    }

    /** What [likedAlbumsOf] last answered for the account, without a request. */
    fun knownLikedAlbums(account: AccountId): List<org.tegro.yamp.data.dto.AlbumDto>? = likedAlbumsByAccount[account.value]

    /** The account's liked artists. Throws on a network error. */
    suspend fun likedArtistsOf(account: AccountId): List<org.tegro.yamp.data.dto.ArtistDto> {
        val folder = account.value
        return apiOf(folder).getLikedArtists(resolveUid(folder)).result.orEmpty()
    }

    private val likedAlbumsByAccount = java.util.concurrent.ConcurrentHashMap<String, List<org.tegro.yamp.data.dto.AlbumDto>>()

    private fun putLikes(folder: String, tracks: List<TrackDetailsDto>, ids: Set<String> = tracks.map { it.idString }.toSet()) {
        likesByAccount.update { it + (folder to Likes(tracks, ids)) }
    }

    suspend fun loadCached(account: AccountId) {
        likesOrNull(account.value)
    }

    /**
     * Brings the likes up to date. Joins a sync already in progress.
     * @return true when the liked list changed.
     */
    suspend fun syncLikes(account: AccountId): Boolean = runSync(account.value).changed

    /**
     * [syncLikes] for [account] unless its likes were read within [maxAgeMs]; true when the list changed. Throws what
     * the sync failed with (the caller says it).
     */
    suspend fun refreshLikes(account: AccountId, maxAgeMs: Long): Boolean {
        val folder = account.value
        if (isFresh(folder, maxAgeMs)) return false
        val result = runSync(folder)
        result.failure?.let { throw it }
        return result.changed
    }

    /** Whether [account]'s likes were ever read from the service. */
    suspend fun likesLoaded(account: AccountId): Boolean =
        syncStates[account.value]?.syncedAtNanos != null || cacheManager.loadLikesRevision(account.value) != null

    /** Some account's last sync failed for want of a connection: worth another try when the network is back. */
    fun likesWaitForNetwork(): Boolean = syncStates.values.any { it.failure is java.io.IOException }

    private fun isFresh(folder: String, maxAgeMs: Long): Boolean {
        if (likesSyncs[folder]?.session !== authRepository.session(AccountId(folder))) return false
        val state = syncStates[folder] ?: return false
        val at = state.syncedAtNanos ?: return false
        return state.failure == null && System.nanoTime() - at < maxAgeMs * NANOS_PER_MS
    }

    private suspend fun runSync(folder: String): SyncResult {
        val account = AccountId(folder)
        val session = authRepository.session(account) ?: return SyncResult(false, IllegalStateException("Account unavailable"))
        if (accountOf(folder)?.hasRealUid != true) return SyncResult(false, IllegalStateException("Account unavailable"))
        val running = likesMutex.withLock {
            if (session !== authRepository.session(account)) return SyncResult(false, IllegalStateException("Login changed"))
            val previous = likesSyncs[folder]
            if (previous != null && previous.session !== session) {
                previous.job.cancelAndJoin()
                syncStates.remove(folder)
            }
            previous?.job?.takeIf { it.isActive } ?: scope.async { doSyncLikes(folder, session) }
                .also { likesSyncs[folder] = SyncRun(session, it) }
        }
        return running.await()
    }

    private fun changeSyncState(folder: String, change: (SyncState) -> SyncState) {
        syncStates[folder] = change(syncStates[folder] ?: SyncState())
        publishSyncState()
    }

    fun likesSyncFailed(account: AccountId): Boolean = syncStates[account.value]?.failure != null

    @Synchronized
    private fun publishSyncState() {
        _isSyncingLikes.value = syncStates.values.any { it.syncing }
        _likesSyncFailed.value = syncStates.values.any { it.failure != null }
    }

    private fun synced(folder: String) =
        changeSyncState(folder) { it.copy(failure = null, syncedAtNanos = System.nanoTime()) }

    private suspend fun doSyncLikes(folder: String, session: Any): SyncResult {
        val account = AccountId(folder)
        if (session !== authRepository.session(account)) return SyncResult(false, IllegalStateException("Login changed"))
        val api = apiOf(folder)
        changeSyncState(folder) { it.copy(syncing = true) }
        try {
            // Broken metadata is repairable from the server. An unreadable index is a storage failure.
            val cached = likesOrNull(folder)
            if (cached == null && cacheManager.loadLikedIdsOrNull(folder) == null) {
                return failed(folder, IllegalStateException("Unreadable likes index"))
            }
            // First what was done without a connection, or the sync would take it back
            flushPendingReactions(account)
            if (cacheManager.loadPendingReactions(folder).isNotEmpty()) throw java.io.IOException("Reactions still pending")
            val uid = resolveUid(folder)
            val response = try {
                api.getLikedTracks(uid, richTracks = false)
            } catch (e: retrofit2.HttpException) {
                // Some accounts answer only as "me". A refusal of the account itself (451, no Plus) is the answer:
                // "me" says 403 to it, which would hide why
                if (uid != "me" && providerErrorOf(e) !is ProviderError.Unavailable) api.getLikedTracks("me", richTracks = false) else throw e
            }
            if (session !== authRepository.session(account)) return SyncResult(false)
            val result = response.result ?: return failed(folder, IllegalStateException("Empty likes answer"))
            changeSyncState(folder) { it.copy(failure = null) }
            val held = cached?.let { likesOf(folder) } ?: Likes(emptyList(), emptySet())
            val revision = result.library?.revision ?: result.revision
            var ids = result.allTracks.map { it.idString }.filter { it.isNotEmpty() }.distinct()

            // Tracks saved before 1.12 lack loudness and the explicit mark: fetched again once
            val metaCurrent = cached != null && cacheManager.likesMetaIsCurrent(folder)
            // Likes unchanged since the last sync and everything is cached: nothing else to do
            if (metaCurrent && revision != null && revision == cacheManager.loadLikesRevision(folder) &&
                ids.toSet() == held.ids && held.tracks.size == ids.size
            ) {
                Log.d(TAG, "Likes unchanged (revision $revision), ${ids.size} tracks")
                synced(folder)
                return SyncResult(false)
            }

            if (ids.isEmpty()) {
                // Some accounts expose likes only through the "Liked" playlist (kind 3). If that request fails, or answers
                // nothing, the likes are not known to be empty: the sync fails and nothing is stored (a download held by a
                // like must never lose it to an empty list that was only a failure)
                val raw = api.getPlaylistRaw(uid, "3").result
                if (raw == null) return failed(folder, IllegalStateException("Empty liked playlist answer"))
                ids = extractTrackIds(raw)
            }

            // A failed refresh keeps what was cached: never fewer details than before
            val previousById = held.tracks.associateBy { it.idString }
            val cachedById = if (metaCurrent) previousById else emptyMap()
            val embedded = result.allTracks.mapNotNull { it.track }.associateBy { it.idString }
            val missing = ids.filter { it !in cachedById && it !in embedded }
            val fetched = fetchMetadata(missing, api).associateBy { it.idString }
            Log.d(TAG, "Likes changed (revision $revision): ${ids.size} tracks, metadata fetched for ${missing.size}")

            // Keep the server's order (most recent like first)
            val tracks = ids.map { id ->
                cachedById[id] ?: embedded[id] ?: fetched[id] ?: previousById[id]
                    ?: TrackDetailsDto(id = kotlinx.serialization.json.JsonPrimitive(id))
            }
            currentCoroutineContext().ensureActive()
            if (session !== authRepository.session(account)) return SyncResult(false)
            if (cached == null && missing.any { it !in fetched }) {
                return failed(folder, IllegalStateException("Incomplete metadata during likes repair"))
            }
            putLikes(folder, tracks, ids.toSet())
            cacheManager.saveLikedTracks(folder, tracks)
            revision?.let { cacheManager.saveLikesRevision(folder, it) }
            if (!metaCurrent && fetched.size >= missing.size / 2) cacheManager.markLikesMetaCurrent(folder)
            synced(folder)
            _likesChanged.tryEmit(AccountId(folder))
            return SyncResult(true)
        } catch (e: java.io.IOException) {
            return failed(folder, e)
        } catch (e: retrofit2.HttpException) {
            return failed(folder, e)
        } catch (e: kotlinx.serialization.SerializationException) {
            return failed(folder, e)
        } finally {
            if (syncStates[folder]?.syncing == true) changeSyncState(folder) { it.copy(syncing = false) }
        }
    }

    private fun failed(folder: String, failure: Throwable): SyncResult {
        Log.w(TAG, "Likes of $folder not read: ${failure.javaClass.simpleName}")
        changeSyncState(folder) { it.copy(failure = failure) }
        return SyncResult(false, failure)
    }

    private fun accountOf(folder: String): UserAccount? =
        authRepository.getAllAccounts().firstOrNull { it.accountId().value == folder }

    internal suspend fun fetchMetadata(ids: List<String>, api: YandexMusicApi): List<TrackDetailsDto> {
        val out = mutableListOf<TrackDetailsDto>()
        for (chunk in ids.chunked(METADATA_CHUNK)) {
            val meta = readTracks { api.getTracksMetadata(chunk).result.orEmpty() }
                .ifEmpty { readTracks { api.getTracksMetadataQuery(chunk.joinToString(",")).result.orEmpty() } }
            out += meta
        }
        return out
    }

    /**
     * The account UID needed by the likes endpoints. Taken from the saved account; asks the server only
     * once for an account that was saved before its UID was known.
     */
    internal suspend fun resolveUid(folder: String): String {
        val account = accountOf(folder) ?: error("Account unavailable")
        if (account.hasRealUid) return account.uid
        val session = authRepository.session(account.accountId()) ?: error("Account unavailable")
        val api = apiOf(folder)
        val status = api.getAccountStatus().result ?: error("Missing account status")
        val answer = StatusAnswer(status.uidString, status.account?.login, status.displayUserName, status.hasPlus.takeIf { status.plusKnown })
        return AccountStatusWriter.accept(authRepository, accountKeys, account, session, answer, status.avatarUrl)
            ?: error("Login changed")
    }

    /**
     * Like/unlike with an optimistic update; reverted if the server call fails. [account] = whose like it is
     * (the playing queue's or a library page's).
     */
    fun setLiked(track: TrackDetailsDto, liked: Boolean, account: AccountId, onDone: (Boolean) -> Unit = {}) =
        changeLike(track, liked, account) { onDone(it == null) }

    /**
     * [setLiked] that says why: [onResult] gets null when the change stands (sent, or kept to be sent later), else what
     * the service refused it with. The heart of an account whose likes are in memory changes before this returns; the
     * likes of another one are read from its cache first.
     */
    fun changeLike(track: TrackDetailsDto, liked: Boolean, account: AccountId, onResult: (Throwable?) -> Unit) {
        val id = track.idString
        val folder = account.value
        val session = authRepository.session(account) ?: return onResult(IllegalStateException("Account unavailable"))
        val uid = accountOf(folder)?.takeIf { it.hasRealUid }?.uid ?: return onResult(IllegalStateException("Login unresolved"))
        val before = likesByAccount.value[folder]?.also { applyLike(folder, track, liked) }
        val api = apiOf(folder)
        launchReaction(account) reaction@{
            if (session !== authRepository.session(account)) return@reaction onResult(IllegalStateException("Login changed"))
            val previous = before ?: likesOrNull(folder)?.also { applyLike(folder, track, liked) }
                ?: return@reaction onResult(IllegalStateException("Likes unavailable"))
            cacheManager.saveLikedTracks(folder, likesOf(folder).tracks)
            val failure = reactionFailure {
                if (liked) api.likeTrack(uid, id) else api.unlikeTrack(uid, id)
            }
            // No connection: the like stands and is sent later. The server refusing it is another matter
            if (session !== authRepository.session(account)) return@reaction onResult(IllegalStateException("Login changed"))
            if (failure is java.io.IOException) {
                addPendingReaction(folder, PendingReaction(id, if (liked) PendingReaction.Kind.LIKE else PendingReaction.Kind.UNLIKE))
                onResult(null)
                return@reaction
            }
            if (failure != null) {
                takeBack(folder, id, previous)
                cacheManager.saveLikedTracks(folder, likesOf(folder).tracks)
            }
            onResult(failure)
        }
    }

    private fun applyLike(folder: String, track: TrackDetailsDto, liked: Boolean) {
        val id = track.idString
        val held = likesByAccount.value[folder] ?: return
        val others = held.tracks.filter { it.idString != id }
        putLikes(folder, if (liked) listOf(track) + others else others, if (liked) held.ids + id else held.ids - id)
    }

    /** A refused change: only that track goes back to how it was, whatever else changed meanwhile. */
    private suspend fun takeBack(folder: String, id: String, previous: Likes) {
        val now = likesOf(folder)
        val was = id in previous.ids
        if (was == (id in now.ids)) return
        val tracks = if (was) {
            val at = previous.tracks.indexOfFirst { it.idString == id }
            val track = previous.tracks.getOrNull(at)
            if (track == null) now.tracks else now.tracks.toMutableList().apply { add(at.coerceAtMost(size), track) }
        } else {
            now.tracks.filter { it.idString != id }
        }
        putLikes(folder, tracks, if (was) now.ids + id else now.ids - id)
    }

    /**
     * Likes, unlikes, dislikes and their Undo go out one at a time in the order they were made, so an Undo
     * sent right after a dislike reaches the server after it.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val reactionCalls = Dispatchers.IO.limitedParallelism(1)

    /** Taken first thing on [reactionCalls], so it is taken in the order the calls were made, and held throughout. */
    private val reactionLocks = java.util.concurrent.ConcurrentHashMap<AccountId, Mutex>()

    private fun launchReaction(account: AccountId, block: suspend () -> Unit) {
        val lock = reactionLocks.computeIfAbsent(account) { Mutex() }
        scope.launch(reactionCalls) { lock.withLock { block() } }
    }

    private suspend fun reactionFailure(write: suspend () -> Unit): Throwable? = try {
        write()
        null
    } catch (e: java.io.IOException) {
        e
    } catch (e: retrofit2.HttpException) {
        e
    } catch (e: kotlinx.serialization.SerializationException) {
        e
    }

    /**
     * Undo of [dislike]: the track leaves the account's dislikes and, if [wasLiked], becomes liked again (locally
     * at once, on the server in the background). Without a connection the like is queued like any other.
     */
    fun undoDislike(track: TrackDetailsDto, wasLiked: Boolean, account: AccountId) {
        val id = track.idString
        val folder = account.value
        val session = authRepository.session(account) ?: return
        val uid = accountOf(folder)?.takeIf { it.hasRealUid }?.uid ?: return
        val api = apiOf(folder)
        launchReaction(account) {
            if (session !== authRepository.session(account)) return@launchReaction
            reactionFailure { api.removeDislikeTrack(uid, id) }?.let { Log.e(TAG, "Undo of a dislike failed for $id", it) }
        }
        if (wasLiked) setLiked(track, true, account)
    }

    /** Dislikes [track] (an existing like goes first); returns whether it was liked, for [undoDislike]. */
    fun dislike(track: TrackDetailsDto, account: AccountId): Boolean {
        val id = track.idString
        val folder = account.value
        val session = authRepository.session(account) ?: return false
        val uid = accountOf(folder)?.takeIf { it.hasRealUid }?.uid ?: return false
        val held = likesByAccount.value[folder]
        val wasLiked = held?.ids?.contains(id) == true
        val tracks = held?.tracks.orEmpty().filter { it.idString != id }
        if (held != null) putLikes(folder, tracks, held.ids - id)
        val api = apiOf(folder)
        launchReaction(account) {
            if (session !== authRepository.session(account)) return@launchReaction
            if (held != null) cacheManager.saveLikedTracks(folder, tracks)
            reactionFailure {
                if (wasLiked) api.unlikeTrack(uid, id)
                api.dislikeTrack(uid, id)
            }?.let {
                Log.e(TAG, "Dislike failed for $id", it)
                if (it is java.io.IOException && session === authRepository.session(account)) {
                    addPendingReaction(folder, PendingReaction(id, PendingReaction.Kind.DISLIKE))
                }
            }
        }
        return wasLiked
    }

    /** Keeps [reaction] for later in the shared favourites queue (Phase 5b): the track's earlier word is replaced, this one goes last. */
    private suspend fun addPendingReaction(folder: String, reaction: PendingReaction) {
        val account = cacheManager.accountKey(folder)
        if (reaction.trackId.isEmpty()) return
        val item = MediaRef(MediaRef.PROVIDER_YANDEX, MediaRef.KIND_TRACK, reaction.trackId)
        cacheManager.withFavourites { queue(account, FavKind.TRACK, item, PendingReactions.wantedOf(reaction)) }
    }

    /** Each login flushes only its own pending writes. */
    suspend fun flushAllPendingReactions() {
        for (user in authRepository.getAllAccounts().filter { it.hasRealUid }) {
            flushPendingReactions(user.accountId())
        }
    }

    /** Sends what was liked and disliked without a connection, oldest first; what still cannot go stays. */
    suspend fun flushPendingReactions(account: AccountId) {
        val folder = account.value
        val session = authRepository.session(account) ?: return
        val uid = accountOf(folder)?.takeIf { it.hasRealUid }?.uid ?: return
        val api = apiOf(folder)
        val owner = cacheManager.accountKey(folder)
        if (cacheManager.loadPendingReactions(folder).isEmpty()) return
        cacheManager.withFavourites {
            flush(owner, setOf(FavKind.TRACK)) { change ->
                if (session !== authRepository.session(account)) return@flush Outcome.Err(ProviderError.Network)
                val reaction = PendingReactions.of(change) ?: return@flush Outcome.Err(ProviderError.Unknown("not a Yandex track"))
                try {
                    when (reaction.kind) {
                        PendingReaction.Kind.LIKE -> api.likeTrack(uid, reaction.trackId)
                        PendingReaction.Kind.UNLIKE -> api.unlikeTrack(uid, reaction.trackId)
                        PendingReaction.Kind.DISLIKE -> {
                            api.unlikeTrack(uid, reaction.trackId)
                            api.dislikeTrack(uid, reaction.trackId)
                        }
                    }
                    if (session === authRepository.session(account)) Outcome.Ok(Unit) else Outcome.Err(ProviderError.Network)
                } catch (e: java.io.IOException) {
                    Log.w(TAG, "Still no connection for the saved reactions", e)
                    Outcome.Err(ProviderError.Network)
                } catch (e: retrofit2.HttpException) {
                    // The server refused this one: sending it again will not help
                    Log.e(TAG, "Saved reaction refused for ${reaction.trackId}", e)
                    Outcome.Err(providerErrorOf(e))
                }
            }
        }
    }

    /** Search captures the account before the first page. Reordering never reassigns an existing list. */
    suspend fun refreshCharts(account: AccountId, force: Boolean = false) {
        val session = authRepository.session(account) ?: return
        val state = chartsOf(account)
        val api = clients.api(account)
        state.refresh.withLock {
            if (state.loaded && !force) return
            if (state.hits.tracks.value.isEmpty()) state.hits.tracks.value = cacheManager.loadWeeklyHits(account)
            if (state.trends.tracks.value.isEmpty()) state.trends.tracks.value = cacheManager.loadTrendTracks(account)
            if (session !== authRepository.session(account) || charts[account] !== state) return
            supervisorScope {
                listOf(state.hits, state.trends).map { list ->
                    async {
                        list.paging.withLock {
                            val tracks = list.queries.take(2).map { async { searchTracks(api, it, 0) } }
                                .flatMap { it.await() }.distinctBy { it.idString }
                            if (tracks.isEmpty() || session !== authRepository.session(account) || charts[account] !== state) return@async false
                            list.tracks.value = tracks
                            list.next = 2
                            if (list === state.hits) cacheManager.saveWeeklyHits(account, tracks)
                            else cacheManager.saveTrendTracks(account, tracks)
                            true
                        }
                    }
                }.map { it.await() }.also { results -> state.loaded = results.all { it } }
            }
        }
    }

    private suspend fun searchTracks(api: YandexMusicApi, query: String, page: Int): List<TrackDetailsDto> =
        readTracks { api.search(query, page = page).result?.tracks?.results.orEmpty() }

    private suspend fun readTracks(request: suspend () -> List<TrackDetailsDto>): List<TrackDetailsDto> =
        try {
            request()
        } catch (_: java.io.IOException) {
            emptyList()
        } catch (_: retrofit2.HttpException) {
            emptyList()
        } catch (_: kotlinx.serialization.SerializationException) {
            emptyList()
        }

    fun loadMoreHits(account: AccountId) = loadMore(account, chartsOf(account).hits)

    fun loadMoreTrends(account: AccountId) = loadMore(account, chartsOf(account).trends)

    private fun loadMore(account: AccountId, list: ChartList) {
        val session = authRepository.session(account) ?: return
        val api = clients.api(account)
        if (!list.paging.tryLock()) return
        scope.launch {
            try {
                val page = list.next++
                val more = searchTracks(api, list.queries[page % list.queries.size], page / list.queries.size)
                if (session === authRepository.session(account)) {
                    list.tracks.update { (it + more).distinctBy { track -> track.idString } }
                }
            } finally {
                list.paging.unlock()
            }
        }
    }

    /** Sign-out: [account]'s running sync ends before its cache is cleared, so it cannot write it back. */
    suspend fun stopSync(account: AccountId) {
        likesMutex.withLock { likesSyncs.remove(account.value) }?.job?.cancelAndJoin()
        // A write already in progress must finish before sign-out clears its persisted rows.
        reactionLocks.remove(account)?.withLock { Unit }
        syncStates.remove(account.value)
        likedAlbumsByAccount.remove(account.value)
        charts.remove(account)?.let {
            it.hits.tracks.value = emptyList()
            it.trends.tracks.value = emptyList()
        }
        likesByAccount.update { it - account.value }
        publishSyncState()
    }

    suspend fun invalidateLists(account: AccountId) {
        likesMutex.withLock { likesSyncs.remove(account.value) }?.job?.cancelAndJoin()
        syncStates.remove(account.value)
        likedAlbumsByAccount.remove(account.value)
        charts[account]?.let { state ->
            state.refresh.withLock {
                state.loaded = false
                state.hits.tracks.value = emptyList()
                state.trends.tracks.value = emptyList()
            }
        }
        cacheManager.invalidateLibraryLists(account)
        publishSyncState()
    }

    private fun extractTrackIds(element: kotlinx.serialization.json.JsonElement?): List<String> {
        if (element == null) return emptyList()
        val ids = mutableListOf<String>()
        fun search(el: kotlinx.serialization.json.JsonElement) {
            when (el) {
                is kotlinx.serialization.json.JsonObject -> {
                    val trackObj = el["track"]
                    if (trackObj is kotlinx.serialization.json.JsonObject) {
                        (trackObj["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }?.let { ids += it }
                    }
                    val directId = el["id"] ?: el["trackId"]
                    if (directId is kotlinx.serialization.json.JsonPrimitive && directId.content.length > 2 &&
                        directId.content.all { it.isDigit() || it == ':' || it == '-' } &&
                        (el.containsKey("albumId") || el.containsKey("timestamp"))
                    ) {
                        ids += directId.content
                    }
                    el.values.forEach { search(it) }
                }
                is kotlinx.serialization.json.JsonArray -> el.forEach { search(it) }
                else -> Unit
            }
        }
        search(element)
        return ids.distinct()
    }

    private companion object {
        const val TAG = "LibraryRepository"
        const val METADATA_CHUNK = 100
        const val NANOS_PER_MS = 1_000_000L
        val HITS_QUERIES = listOf("чарт", "топ 100", "главные хиты", "суперхиты")
        val TRENDS_QUERIES = listOf("новинки", "премьеры", "в тренде", "горячие новинки")
    }
}
