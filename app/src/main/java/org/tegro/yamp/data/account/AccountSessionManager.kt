package org.tegro.yamp.data.account

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import org.tegro.yamp.BuildConfig
import org.tegro.yamp.data.diagnostics.logHash
import org.tegro.yamp.data.download.DownloadActivity
import org.tegro.yamp.data.download.DownloadCleanup
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.favourites.FavouriteTriggers
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaybackJournal
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Login lifecycle is independent of queue selection. Every network job belongs to a particular login. */
@Singleton
class AccountSessionManager @Inject constructor(
    private val clients: YandexClients,
    private val authRepository: AuthRepository,
    private val playbackController: PlaybackController,
    private val libraryRepository: LibraryRepository,
    private val playlistsRepository: UserPlaylistsRepository,
    private val cacheManager: PlaylistCacheManager,
    private val downloadCleanup: DownloadCleanup,
    private val downloadTriggers: DownloadTriggers,
    private val likedDownloadActivity: DownloadActivity,
    private val directory: SignedInAccounts,
    private val jellyfinLists: org.tegro.yamp.data.provider.jellyfin.cache.JellyfinDatabases,
    private val accountKeys: AccountKeyMigration,
    private val streamCache: StreamCache,
    private val plusGate: PlusGate,
    private val journal: PlaybackJournal,
    private val providers: dagger.Lazy<ProviderRegistry>,
    private val favouriteTriggers: dagger.Lazy<FavouriteTriggers>
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Session job failed", e) }
    )
    private val errors = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    val storageErrors = errors.receiveAsFlow()

    fun storageFailed() {
        errors.trySend(Unit)
    }

    private val statusLocks = ConcurrentHashMap<AccountId, Mutex>()
    private val refreshed = ConcurrentHashMap<AccountId, Any>()
    private val plusThrottle = PlusAskThrottle(PLUS_RECHECK_MS)
    private val _plusNotice = MutableStateFlow<String?>(null)
    val plusNotice = _plusNotice.asStateFlow()

    fun dismissPlusNotice() {
        _plusNotice.value = null
    }

    init {
        libraryRepository.likesChanged.onEach { downloadTriggers.likesChanged(it) }.launchIn(scope)
        val initial = authRepository.getAllAccounts().mapNotNull { authRepository.session(it.accountId()) }.toSet()
        loginAdditions(authRepository).onEach { user ->
            val id = user.accountId()
            val session = authRepository.session(id) ?: return@onEach
            scope.launch { refreshStatus(user, session) }
            if (user.hasRealUid) {
                authRepository.forgetRemovedAccount(id.value)
                playbackController.ensureWaveQueue(id)
                if (session !in initial) {
                    scope.launch { refreshLibrary(id, session) }
                    if (id == chartAccount()) scope.launch { libraryRepository.refreshCharts(id) }
                    favouriteTriggers.get().onAccountsChanged()
                }
            }
        }.launchIn(scope)
    }

    /** A removal or refresh is not cut short when its screen closes. */
    fun launch(action: suspend AccountSessionManager.() -> Unit) {
        scope.launch { action() }
    }

    private fun namedAccounts() = authRepository.getAllAccounts().filter { it.hasRealUid }.map { it.accountId() }
    private fun chartAccount() = directory.current().firstOrNull { it.provider == Provider.YANDEX }?.id

    suspend fun loadCached() {
        namedAccounts().forEach {
            libraryRepository.loadCached(it)
            playlistsRepository.playlistsFor(it)
        }
    }

    fun syncAll() = refreshAll(forceFavourites = false)

    private fun refreshAll(forceFavourites: Boolean) {
        scope.launch { refreshProfileIfIncomplete() }
        namedAccounts().forEach { account ->
            val session = authRepository.session(account) ?: return@forEach
            scope.launch { refreshLibrary(account, session) }
        }
        chartAccount()?.let { scope.launch { libraryRepository.refreshCharts(it) } }
        if (forceFavourites) favouriteTriggers.get().onPull() else favouriteTriggers.get().onAccountsChanged()
    }

    private suspend fun refreshLibrary(account: AccountId, session: Any) = coroutineScope {
        plusGate.awaitReady()
        if (plusGate.blocks(account) || session !== authRepository.session(account)) return@coroutineScope
        launch { playlistsRepository.playlistsForRead(account) }
        syncAccountLikes(listOf(account), plusGate::blocks) { libraryRepository.refreshLikes(it, LIKES_TTL_MS) }
    }

    suspend fun syncLikes() {
        plusGate.awaitReady()
        syncAccountLikes(namedAccounts(), plusGate::blocks) { libraryRepository.refreshLikes(it, 0L) }
    }

    fun refreshPlusIfStale() {
        if (plusThrottle.due(SystemClock.elapsedRealtime())) recheckPlus()
    }

    fun recheckPlus() {
        plusThrottle.asked(SystemClock.elapsedRealtime())
        scope.launch { refreshProfiles(force = true) }
    }

    suspend fun refreshProfileIfIncomplete() = refreshProfiles(force = false)

    private suspend fun refreshProfiles(force: Boolean) = coroutineScope {
        authRepository.getAllAccounts().forEach { user ->
            val session = authRepository.session(user.accountId()) ?: return@forEach
            launch { refreshStatus(user, session, force) }
        }
    }

    private suspend fun refreshStatus(user: UserAccount, session: Any, force: Boolean = false) = withContext(Dispatchers.IO) {
        val id = user.accountId()
        statusLocks.computeIfAbsent(id) { Mutex() }.withLock {
            if (session !== authRepository.session(id) || (!force && refreshed[id] === session)) return@withLock
            val tag = logHash(user.uid)
            journal.record(PlaybackJournal.Kind.PLUS, detail = "asked $tag")
            val api = clients.api(id)
            val status = requestOrNull { api.getAccountStatus().result }
            val plus = status?.hasPlus?.takeIf { status.plusKnown }
            val answer = when (plus) {
                true -> "yes"
                false -> "no"
                null -> "unknown"
            }
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: $answer")
            if (status == null || authRepository.session(id) !== session) return@withLock
            val avatar = status.avatarUrl ?: user.avatarUrl ?: requestOrNull { api.getYandexLoginInfo().avatarUrl }
            val uid = AccountStatusWriter.accept(
                authRepository, accountKeys, user, session,
                StatusAnswer(status.uidString, status.account?.login, status.displayUserName, plus), avatar
            ) ?: return@withLock
            val named = AccountId.yandex(uid)
            authRepository.session(named)?.let { refreshed[named] = it }
            if (named != id) {
                statusLocks.remove(id)
                clients.forget(id)
                if (plus == false && plusGate.blocks(named)) {
                    _plusNotice.value = status.displayUserName.ifBlank { user.displayName }.ifBlank { uid }
                }
            }
        }
    }

    suspend fun logoutAll(expectedUids: Set<String> = authRepository.getAllAccounts().map { it.uid }.toSet()) {
        AccountStatusWriter.membership.withLock {
            val users = authRepository.getAllAccounts()
            if (users.map { it.uid }.toSet() == expectedUids) signOut(users)
        }
    }

    suspend fun removeAccount(uid: String) = remove(uid, keepCredentials = false)

    suspend fun hideAccount(uid: String) {
        if (BuildConfig.DEBUG) remove(uid, keepCredentials = true)
    }

    private suspend fun remove(uid: String, keepCredentials: Boolean) {
        AccountStatusWriter.membership.withLock {
            val user = authRepository.getAllAccounts().firstOrNull { it.uid == uid } ?: return@withLock
            signOut(listOf(user), keepCredentials)
        }
    }

    suspend fun unhideAccount(uid: String) {
        if (!BuildConfig.DEBUG) return
        AccountStatusWriter.membership.withLock {
            if (authRepository.getAllAccounts().any { it.uid == uid }) return@withLock
            if (!withContext(Dispatchers.IO) { authRepository.restoreHiddenAccount(uid) }) storageFailed()
        }
    }

    /** Exclude the entire leaving set before asking playback to preserve the cursor and choose a replacement. */
    private suspend fun signOut(leaving: List<UserAccount>, keepCredentials: Boolean = false) {
        if (leaving.isEmpty()) return
        val ids = leaving.map { it.accountId() }.toSet()
        val fallback = playbackController.fallbackAccount(ids)
        val saved = withContext(Dispatchers.IO) {
            authRepository.removeAccounts(leaving.map { it.uid }.toSet(), keepCredentials)
        }
        if (!saved) return storageFailed()
        if (!keepCredentials) likedDownloadActivity.leaving(ids)
        try {
            ids.forEach { playbackController.leaveAccount(it, fallback) }
            leaving.forEach { user ->
                val id = user.accountId()
                authRepository.rememberRemovedAccount(id.value, user.displayName.ifBlank { user.login })
                refreshed.remove(id)
                statusLocks.remove(id)
                providers.get().forget(id)
                libraryRepository.stopSync(id)
                playlistsRepository.forget(id)
            }
            withContext(Dispatchers.IO) {
                ids.forEach { id ->
                    if (!keepCredentials) {
                        downloadCleanup.removeAccount(id)
                        streamCache.removeAccount(id.value)
                    }
                    cacheManager.clearUserCache(id.value)
                    clients.forget(id)
                }
            }
        } finally {
            if (!keepCredentials) likedDownloadActivity.left(ids)
        }
    }

    /** Only rebuildable remote lists, never local sources, queue state, pending writes or downloads. */
    suspend fun clearMusicCache() {
        directory.current().filter { it.provider == Provider.JELLYFIN }.forEach { jellyfinLists.clearLists(it.id) }
        namedAccounts().forEach { id ->
            libraryRepository.invalidateLists(id)
            playlistsRepository.forget(id)
        }
        refreshAll(forceFavourites = true)
    }

    private companion object {
        const val TAG = "AccountSession"
        const val LIKES_TTL_MS = 5 * 60_000L
        const val PLUS_RECHECK_MS = 60_000L
    }
}

/** Snapshot differences also see the second provisional login while the first one is still resolving. */
internal fun loginAdditions(auth: AuthRepository): Flow<UserAccount> = flow {
    var previous = emptyMap<AccountId, Any?>()
    auth.allAccounts.collect { accounts ->
        val sessions = accounts.associate { it.accountId() to auth.session(it.accountId()) }
        accounts.filter { previous[it.accountId()] !== sessions[it.accountId()] }.forEach { emit(it) }
        previous = sessions
    }
}

private suspend fun <T> requestOrNull(request: suspend () -> T): T? = try {
    request()
} catch (e: IOException) {
    Log.d("AccountSession", "No connection: ${e.javaClass.simpleName}")
    null
} catch (e: HttpException) {
    Log.d("AccountSession", "Request refused: ${e.code()}")
    null
} catch (e: SerializationException) {
    Log.w("AccountSession", "Unreadable answer: ${e.javaClass.simpleName}")
    null
}

/** A blocked, disconnected or removed account does not prevent the next account from syncing. */
internal suspend fun syncAccountLikes(
    accounts: List<AccountId>,
    blocks: (AccountId) -> Boolean,
    sync: suspend (AccountId) -> Unit
) {
    for (account in accounts) {
        if (blocks(account)) continue
        try {
            requestOrNull { sync(account) }
        } catch (_: kotlinx.coroutines.CancellationException) {
            kotlin.coroutines.coroutineContext.ensureActive()
        } catch (e: IllegalStateException) {
            Log.w("AccountSession", "Likes unavailable", e)
        }
    }
}
