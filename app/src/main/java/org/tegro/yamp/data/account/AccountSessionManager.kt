package org.tegro.yamp.data.account

import org.tegro.yamp.BuildConfig
import android.util.Log
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.download.DownloadCleanup
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.player.PlaybackJournal
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The signed-in session: syncing the user's data, and switching or leaving accounts. Everything that
 * is per user (likes, playlists, wave queue, history, caches) is reset here, in one place, so the
 * screens only ask for an action.
 */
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
    private val likedDownloadActivity: org.tegro.yamp.data.download.DownloadActivity,
    private val httpClient: dagger.Lazy<okhttp3.OkHttpClient>,
    private val accountKeys: AccountKeyMigration,
    private val streamCache: org.tegro.yamp.data.player.StreamCache,
    private val plusGate: PlusGate,
    private val journal: PlaybackJournal,
    /** A signed-out account's provider and favourites sync are dropped, a new one is read (5b); lazy: neither is needed to start. */
    private val providers: dagger.Lazy<org.tegro.yamp.data.provider.ProviderRegistry>,
    private val favouriteTriggers: dagger.Lazy<org.tegro.yamp.data.favourites.FavouriteTriggers>
) {
    /** The account context's API; calls name their own account from Phase 2a step 4 on. */
    private val api: YandexMusicApi get() = clients.current()

    /** Syncs outlive any screen. */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Session job failed", e) }
    )

    /** One status refresh at a time: a fresh sign-in is seen by two callers, and its provisional id is adopted once. */
    private val statusLock = Mutex()

    private val refreshGate = StatusRefreshGate()

    private val _plusNotice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /**
     * The name of an account just signed in that has no Plus, until the one-time notice is dismissed (D101): the
     * sign-in is allowed, the notice says what will not play and that nothing is lost.
     */
    val plusNotice: kotlinx.coroutines.flow.StateFlow<String?> = _plusNotice

    fun dismissPlusNotice() {
        _plusNotice.value = null
    }

    /** Accounts whose Plus was asked at session init in this process. */
    private val plusAsked = mutableSetOf<String>()

    /** Accounts whose My Wave queue was ensured in this process. */
    private val wavesEnsured = mutableSetOf<AccountId>()

    init {
        // An account's likes changed by a sync (start, pull, an account entered, its page opened): that account's likes download
        // follows (5a-6): its fresh list takes back what it lost (the keep rule decides the files), and what is new joins it when
        // its switch is on. No other account is touched, and nothing stopped is queued again
        libraryRepository.likesChanged.onEach { account -> downloadTriggers.likesChanged(account) }.launchIn(scope)
        // The user moved into another account by making a queue of it active (D56): show that account's lists
        playbackController.accountEntered.onEach {
            loadCached()
            syncAll()
        }.launchIn(scope)
        // A second account signed in: "authorized" was already true, so nothing else notices. The server names it
        // here, its My Wave queue is created and the user is taken into it (D63)
        freshSignIns(authRepository.activeAccount).onEach { refreshAccountStatus() }.launchIn(scope)
        // Every named account has its My Wave queue (D63): also one named elsewhere (the likes' uid lookup) and one
        // signed in by a build that missed it — a start repairs that
        authRepository.allAccounts.onEach { accounts ->
            accounts.filter { it.hasRealUid }.map { it.accountId() }.filter { wavesEnsured.add(it) }
                .forEach { playbackController.ensureWaveQueue(it) }
        }.launchIn(scope)
        // Every signed-in Yandex account is asked about Plus once per start (D101); the active one is asked by its status refresh
        authRepository.allAccounts.onEach { accounts ->
            val activeUid = authRepository.getActiveAccount()?.uid
            accounts.filter { it.hasRealUid && it.uid != activeUid && plusAsked.add(it.uid) }.forEach { account ->
                scope.launch { statusLock.withLock { askPlus(account) } }
            }
        }.launchIn(scope)
    }

    /** Runs [action] in the session scope: an account change is never cut short by a closing screen. */
    fun launch(action: suspend AccountSessionManager.() -> Unit) {
        scope.launch { action() }
    }

    /** Cached library and playlists, shown before any network. */
    suspend fun loadCached() {
        libraryRepository.loadCached()
        playlistsRepository.loadCached()
    }

    /** Likes, charts, playlists and the My Wave queue. Concurrent calls join the requests already running. */
    fun syncAll() {
        scope.launch { refreshAccountStatus() }
        // The other accounts' likes only when they were not read lately: this runs on every account entered
        scope.launch { syncLikes(othersMaxAgeMs = OTHER_LIKES_TTL_MS) }
        scope.launch { libraryRepository.refreshCharts() }
        scope.launch {
            playlistsRepository.loadCached()
            playlistsRepository.refresh()
        }
        // A signed-in account whose favourites no mirror has read yet gets them read (cheap: nothing read twice)
        favouriteTriggers.get().onAccountsChanged()
        playbackController.primeWave()
    }

    /**
     * Likes only (pull-to-refresh); new likes are downloaded when their account's auto-download is on. Returns once the
     * context account's are in; every other Yandex account's follow in the background (5a-5), unless read within
     * [othersMaxAgeMs].
     */
    suspend fun syncLikes(othersMaxAgeMs: Long = 0L) {
        libraryRepository.loadCached()
        libraryRepository.syncLikes()
        scope.launch { syncOtherLikes(othersMaxAgeMs) }
    }

    private suspend fun syncOtherLikes(maxAgeMs: Long) {
        plusGate.awaitReady()
        syncLikesOfOthers(
            accounts = authRepository.getAllAccounts().filter { it.hasRealUid }.map { it.accountId() },
            context = authRepository.getActiveAccount()?.accountId(),
            blocks = plusGate::blocks
        ) { libraryRepository.refreshLikes(it, maxAgeMs) }
    }

    /** Refreshes account subscription status (hasPlus) and profile info from the server. */
    suspend fun refreshAccountStatus() = statusLock.withLock { refreshAccountStatusNow() }

    private suspend fun refreshAccountStatusNow(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (authRepository.getToken().isNullOrEmpty()) return@withContext
        val active = authRepository.getActiveAccount() ?: return@withContext
        // Startup, the account entered, the profile check and a fresh sign-in all ask: one refresh per account
        if (!force && !refreshGate.shouldRefresh(active)) return@withContext
        // The account being signed in, not the context: a fresh sign-in is still provisional here
        val api = clients.api(active.accountId())
        val tag = org.tegro.yamp.data.diagnostics.logHash(active.uid)
        journal.record(PlaybackJournal.Kind.PLUS, detail = "asked $tag")
        try {
            val status = api.getAccountStatus().result ?: return@withContext
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: ${plusWord(status.plusKnown, status.hasPlus)}")
            val avatar = status.avatarUrl ?: runCatching { api.getYandexLoginInfo().avatarUrl }.getOrNull()
            // The answer may come back after a switch or a sign-out: it never reactivates an account (D101)
            val uid = AccountStatusWriter.apply(authRepository, active, StatusAnswer(status.uidString, status.account?.login, status.displayUserName, if (status.plusKnown) status.hasPlus else null), avatar, System.currentTimeMillis()) ?: return@withContext
            // What was saved under the provisional id follows the account (D59)
            if (uid != active.uid) accountKeys.adoptRealUid(active, uid)
            val account = AccountId.yandex(uid)
            // Signed in again: its hidden queues are back (D62), so is its marker
            authRepository.forgetRemovedAccount(account.value)
            // Its My Wave queue exists from sign-in on (D63); a fresh sign-in takes the user into the account, and
            // the first start with no queue at all opens the first account's My Wave
            playbackController.ensureWaveQueue(account)
            playbackController.enterAccount(account, onlyWhenNoQueue = uid == active.uid)
            refreshGate.done(uid)
            if (!active.hasRealUid && plusGate.blocks(account)) {
                _plusNotice.value = status.displayUserName.ifBlank { active.displayName }.ifBlank { active.login }.ifBlank { uid }
            }
            Log.i(TAG, "Account status refreshed: hasPlus=${status.hasPlus} (known=${status.plusKnown})")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: unknown (${e.javaClass.simpleName})")
            Log.d(TAG, "Account status refresh: ${e.message}")
        }
    }

    private fun plusWord(known: Boolean, hasPlus: Boolean): String = when {
        !known -> "unknown"
        hasPlus -> "yes"
        else -> "no"
    }

    private val plusThrottle = PlusAskThrottle(PLUS_RECHECK_MS)

    /**
     * Asks again whether the accounts have Plus, unless that was asked less than [PLUS_RECHECK_MS] ago (the app came
     * to the screen). The per-process status gate does not apply: a re-check is exactly a repeated question, and a
     * partial answer must not hide an expired (or a renewed) Plus.
     */
    fun refreshPlusIfStale() {
        if (plusThrottle.due(android.os.SystemClock.elapsedRealtime())) recheckPlus()
    }

    /** Asks at once, without the throttle: the user came back from the subscribe page (D101). */
    fun recheckPlus() {
        plusThrottle.asked(android.os.SystemClock.elapsedRealtime())
        scope.launch { statusLock.withLock { askPlusOfAll() } }
    }

    /** The active account's refresh also brings its profile; every other Yandex account is only asked about Plus. */
    private suspend fun askPlusOfAll() {
        refreshAccountStatusNow(force = true)
        val activeUid = authRepository.getActiveAccount()?.uid
        authRepository.getAllAccounts().filter { it.hasRealUid && it.uid != activeUid }.forEach { askPlus(it) }
    }

    /** One account's Plus answer, kept only when the server gave a clear one (a failure or a partial answer keeps what was known). */
    private suspend fun askPlus(account: UserAccount) = withContext(Dispatchers.IO) {
        val tag = org.tegro.yamp.data.diagnostics.logHash(account.uid)
        journal.record(PlaybackJournal.Kind.PLUS, detail = "asked $tag")
        try {
            val status = clients.api(account.accountId()).getAccountStatus().result ?: return@withContext
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: ${plusWord(status.plusKnown, status.hasPlus)}")
            if (!status.plusKnown) return@withContext
            authRepository.updatePlus(account.uid, status.hasPlus, System.currentTimeMillis())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: unknown (${e.javaClass.simpleName})")
            Log.d(TAG, "Plus check for ${account.uid}: ${e.message}")
        }
    }

    /** Fills in the name and avatar of an account saved before they were known. */
    suspend fun refreshProfileIfIncomplete() = withContext(Dispatchers.IO) {
        refreshAccountStatus()
    }

    /**
     * "Switch account" is entering it (D56): its My Wave queue becomes active and the active account follows the
     * queue; its lists load on [PlaybackController.accountEntered]. Likes and playlists are kept per account, so
     * nothing is evicted or dropped.
     */
    suspend fun switchAccount(uid: String) {
        val account = authRepository.getAllAccounts().firstOrNull { it.uid == uid } ?: return
        playbackController.enterAccount(account.accountId())
    }

    /** Signs out of the account the Settings profile shows — the context account, the active queue's (D56, D62). */
    suspend fun logoutCurrent() {
        val queueAccount = playbackController.activeQueue.value?.queue?.account
        contextUser(queueAccount, authRepository.getAllAccounts(), authRepository.getActiveAccount())?.let { signOut(listOf(it)) }
    }

    suspend fun logoutAll() = signOut(authRepository.getAllAccounts())

    suspend fun removeAccount(uid: String) {
        authRepository.getAllAccounts().firstOrNull { it.uid == uid }?.let { signOut(listOf(it)) }
    }

    // Debug: test sign-out without losing credentials
    /**
     * "Hide (test sign-out)", debug builds only: the real sign-out of [uid] (D62 — its queues hidden, the active queue's
     * fallback, its lists and client dropped), except that its record and token are stashed instead of lost and its
     * downloads stay. [unhideAccount] signs it in again.
     */
    suspend fun hideAccount(uid: String) {
        if (!BuildConfig.DEBUG) return
        authRepository.getAllAccounts().firstOrNull { it.uid == uid }?.let { signOut(listOf(it), keepCredentials = true) }
    }

    /** "Unhide", debug builds only: exactly a re-sign-in with the same uid — its hidden queues come back (D62). */
    suspend fun unhideAccount(uid: String) {
        if (!BuildConfig.DEBUG) return
        val account = authRepository.takeHiddenAccount(uid) ?: return
        authRepository.saveOrUpdateAccount(account)
        refreshAccountStatus()
        launch { loadCached() }
    }

    /**
     * Sign-out (D62): the accounts' queues — their My Wave too — stay as they are, hidden until the same account
     * signs in again (the switcher derives "removed" from the account list; keyed by uid, D59). What goes: the
     * accounts' cached lists, their network clients and caches, and the downloads no remaining account likes. Each
     * name is kept for the hidden queues' marker. If the active queue was one of theirs, playback moves to the default
     * account's first queue (else the most recently used account's), or to none.
     */
    private suspend fun signOut(leaving: List<UserAccount>, keepCredentials: Boolean = false) {
        if (leaving.isEmpty()) return
        val leavingIds = leaving.map { it.accountId() }.toSet()
        // Signing in again refreshes it again (D62: its queues come back there)
        leaving.forEach { refreshGate.forget(it.uid) }
        // A download still running for a leaving account fetches nothing more for it, and its likes keep no file
        if (!keepCredentials) likedDownloadActivity.leaving(leavingIds)
        try {
            leave(leaving, leavingIds, keepCredentials)
        } finally {
            likedDownloadActivity.left(leavingIds)
        }
    }

    private suspend fun leave(leaving: List<UserAccount>, leavingIds: Set<AccountId>, keepCredentials: Boolean) {
        // The last Yandex account leaving while Jellyfin stays: its default queue takes over
        val fallback = playbackController.fallbackAccount(leavingIds)
        leavingIds.forEach { playbackController.leaveAccount(it, fallback) }
        // A sync still running for a leaving account would write its likes back after the cache is cleared
        leavingIds.forEach { libraryRepository.stopSync(it) }
        withContext(Dispatchers.IO) {
            leaving.forEach { account ->
                val id = account.accountId()
                authRepository.rememberRemovedAccount(id.value, account.displayName.ifBlank { account.login })
                if (!keepCredentials) {
                    // Its reasons go; a file that another account has a reason for or that a staying account likes stays, the
                    // rest is deleted (the keep rule). Its streams on disk and the links kept with them go too
                    downloadCleanup.removeAccount(id)
                    streamCache.removeAccount(id.value)
                }
                // Only this account's rows: the shared ones hold the hidden queues' track details
                cacheManager.clearUserCache(id.value)
                // Its provider (and the favourites sync inside it, with the old hearts) goes; signing in again builds a new one
                providers.get().forget(id)
                clients.forget(id)
            }
        }
        leaving.forEach {
            // Debug: test sign-out without losing credentials — the record and its token wait for "Unhide"
            if (keepCredentials) authRepository.stashHiddenAccount(it)
            authRepository.removeAccount(it.uid)
        }
        // The signed-out accounts' lists leave memory with them; the others' are read again from the cache
        resetUserData()
        if (authRepository.getActiveAccount() != null) launch { loadCached() }
    }

    /**
     * Drops the active user's cached lists (Settings → Developer, «Clear cached library lists») and reloads. Downloads are not
     * touched: «Remove all» in Settings → Storage → Downloads is their own removal (docs/downloads.md, 5a-6).
     */
    suspend fun clearMusicCache() {
        withContext(Dispatchers.IO) { cacheManager.clearUserCache(activeFolder) }
        reloadAfterCacheClear()
    }

    private suspend fun reloadAfterCacheClear() {
        resetUserData()
        playbackController.clearWaveKeepHistory()
        scope.launch { syncLikes() }
    }

    private fun resetUserData() {
        // Answers kept by the network cache belong to the account that asked: another one never gets them
        scope.launch(Dispatchers.IO) {
            runCatching { httpClient.get().cache?.evictAll() }.onFailure { Log.w(TAG, "Network cache not cleared", it) }
            clients.evictCaches()
        }
        libraryRepository.resetForAccountChange()
        // Also closes an opened playlist: it is no longer in the list
        playlistsRepository.resetForAccountChange()
    }

    private val activeFolder: String
        get() = authRepository.getActiveAccount()?.accountId()?.value ?: "default"

    private companion object {
        const val TAG = "AccountSession"

        /** Another account's likes read within this are not read again on entering an account. */
        const val OTHER_LIKES_TTL_MS = 5 * 60_000L

        /** Plus is asked about at most this often when the app comes to the screen. */
        const val PLUS_RECHECK_MS = 60_000L
    }
}

/**
 * [sync] for every one of [accounts] but the [context] one, one at a time. An account the Plus gate refuses
 * ([blocks]) is not asked: the service answers all of it with 451. One account's failure leaves the others their turn.
 */
// Whatever a sync throws (network, HTTP, a broken answer) is logged and the next account has its turn; a cancelled one
// is the sign-out of that account, and only the caller's own cancellation ends the loop
@Suppress("TooGenericExceptionCaught", "SwallowedException")
internal suspend fun syncLikesOfOthers(
    accounts: List<AccountId>,
    context: AccountId?,
    blocks: (AccountId) -> Boolean,
    sync: suspend (AccountId) -> Unit
) {
    accounts.filter { it != context && !blocks(it) }.forEach { account ->
        try {
            sync(account)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Its sign-out stopped it: the other accounts still go on
            kotlin.coroutines.coroutineContext.ensureActive()
        } catch (e: Exception) {
            Log.w("AccountSession", "Likes of another account not synced", e)
        }
    }
}

/**
 * Fresh sign-ins: the active account turns into one the server has not named yet (a provisional uid, set by the
 * sign-in screen). Emitted once per provisional account; the active account moving between signed-in accounts as
 * queues switch (D56), and the provisional id giving way to the real one, emit nothing.
 */
internal fun freshSignIns(active: Flow<UserAccount?>): Flow<String> =
    active.mapNotNull { account -> account?.takeIf { !it.hasRealUid }?.uid }.distinctUntilChanged()

/**
 * Which account status refreshes are worth a request: each named account once per process (until it signs out), a
 * provisional one — a fresh sign-in the server has not named yet — always.
 */
internal class StatusRefreshGate {
    private val refreshed = mutableSetOf<String>()

    fun shouldRefresh(account: UserAccount): Boolean = !account.hasRealUid || account.uid !in refreshed

    fun done(uid: String) {
        refreshed += uid
    }

    fun forget(uid: String) {
        refreshed -= uid
    }
}
