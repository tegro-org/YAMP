package org.tegro.yamp.data.account

import org.tegro.yamp.BuildConfig
import android.util.Log
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.model.UserAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.download.DownloadCleanup
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.diagnostics.PlaybackTrace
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
 * The signed-in session: syncing the user's data, and signing accounts in and out. No account is special (D114): every
 * stored account is refreshed, asked about Plus and synced the same way. Everything that is per user (likes, playlists, wave
 * queue, history, caches) is reset here, in one place, so the screens only ask for an action.
 */
@Singleton
class AccountSessionManager @Inject constructor(
    private val clients: YandexClients,
    /** The search account (the first Yandex in the user's order) that the charts are fetched through. */
    private val accountContext: AccountContext,
    private val authRepository: AuthRepository,
    private val playbackController: PlaybackController,
    private val libraryRepository: LibraryRepository,
    private val playlistsRepository: UserPlaylistsRepository,
    private val cacheManager: PlaylistCacheManager,
    private val downloadCleanup: DownloadCleanup,
    private val downloadTriggers: DownloadTriggers,
    private val likedDownloadActivity: org.tegro.yamp.data.download.DownloadActivity,
    private val accountKeys: AccountKeyMigration,
    private val streamCache: org.tegro.yamp.data.player.StreamCache,
    private val plusGate: PlusGate,
    private val journal: PlaybackJournal,
    /** A signed-out account's provider and favourites sync are dropped, a new one is read (5b); lazy: neither is needed to start. */
    private val providers: dagger.Lazy<org.tegro.yamp.data.provider.ProviderRegistry>,
    private val favouriteTriggers: dagger.Lazy<org.tegro.yamp.data.favourites.FavouriteTriggers>,
    /** Which accounts must sign in again (D126): none of them is synced; one that unlocks is. */
    private val signInGate: SignInGate,
    private val tokenRejection: TokenRejection
) {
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

    /** Accounts whose My Wave queue was ensured in this process. */
    private val wavesEnsured = mutableSetOf<AccountId>()

    /** Asks the server about the accounts that need it (a start, a fresh sign-in, a Plus re-check) and writes the answers. */
    private val refresher = AccountStatusRefresher(
        auth = authRepository,
        gate = refreshGate,
        status = ::requestStatus,
        plus = ::requestPlus,
        named = ::accountNamed
    )

    init {
        // An account's likes changed by a sync (start, pull, an account entered, its page opened): that account's likes download
        // follows (5a-6): its fresh list takes back what it lost (the keep rule decides the files), and what is new joins it when
        // its switch is on. No other account is touched, and nothing stopped is queued again
        libraryRepository.likesChanged.onEach { account -> downloadTriggers.likesChanged(account) }.launchIn(scope)
        // The user moved into another account by making a queue of it active (D56): show that account's lists, its first
        playbackController.accountEntered.onEach { account ->
            loadCached()
            syncAll(first = account)
        }.launchIn(scope)
        // An account appeared in the list: a sign-in (a provisional uid, set by the sign-in screen) or, at a start, every stored
        // account. The server names it here, its My Wave queue is created and, with no queue active yet, the user is taken into
        // it (D63). Every account is treated alike: nothing here depends on which one plays
        newAccounts(authRepository.allAccounts).onEach { refreshAccountStatus() }.launchIn(scope)
        // A retry that reads a token after all, or a new sign-in, unlocks an account without a new one appearing
        unlockedAccounts(signInGate.locked).onEach { keys -> keys.forEach(::accountUnlocked) }.launchIn(scope)
        // The accounts stored as rejected are asked once more at each start
        tokenRejection.recheck()
        // Every named account has its My Wave queue (D63): also one named elsewhere (the likes' uid lookup) and one
        // signed in by a build that missed it — a start repairs that
        authRepository.allAccounts.onEach { accounts ->
            accounts.filter { it.hasRealUid }.map { it.accountId() }.filter { wavesEnsured.add(it) }
                .forEach { playbackController.ensureWaveQueue(it) }
        }.launchIn(scope)
    }

    /** An account that was locked is usable again (D126): it is refreshed and read, and what waited for it goes on. */
    private fun accountUnlocked(key: String) {
        if (!signedInKey(key)) return
        val account = AccountId(key)
        if (account.provider == org.tegro.yamp.domain.account.Provider.YANDEX) {
            refreshGate.forget(account.id)
            scope.launch {
                refreshAccountStatus()
                syncNewAccount(account)
            }
        } else {
            favouriteTriggers.get().onAccountsChanged()
        }
        downloadTriggers.unlocked()
    }

    private fun signedInKey(key: String): Boolean = accountContext.signedInAnyProvider(key)

    /** Runs [action] in the session scope: an account change is never cut short by a closing screen. */
    fun launch(action: suspend AccountSessionManager.() -> Unit) {
        scope.launch { action() }
    }

    /** Every signed-in Yandex account's cached likes and playlists (and the charts'), held before any network. */
    suspend fun loadCached() {
        libraryRepository.loadCachedAll()
        authRepository.getAllAccounts().forEach { playlistsRepository.loadCached(it.accountId()) }
    }

    /**
     * Likes, charts, playlists and the My Wave queue of every signed-in account. [first] — the account just entered — is read
     * first and fresh; the others follow in the user's list order, unless they were read lately. Concurrent calls join the
     * requests already running.
     */
    fun syncAll(first: AccountId? = null) {
        scope.launch { refreshAccountStatus() }
        scope.launch { syncLikes(first = first, maxAgeMs = OTHER_LIKES_TTL_MS) }
        scope.launch { accountContext.firstYandex()?.let { libraryRepository.refreshCharts(it) } }
        scope.launch { syncPlaylists(first) }
        // A signed-in account whose favourites no mirror has read yet gets them read (cheap: nothing read twice)
        favouriteTriggers.get().onAccountsChanged()
        playbackController.primeWave()
    }

    /**
     * Every named account's playlists, [first] ahead of the others: its list is read from the server now, the others' at most
     * as often as a page of theirs would read them.
     */
    private suspend fun syncPlaylists(first: AccountId?) {
        for (account in namedAccounts(first)) {
            playlistsRepository.loadCached(account)
            if (signInGate.locks(account)) continue
            if (account == first) playlistsRepository.refresh(account) else playlistsRepository.playlistsForRead(account)
        }
    }

    /**
     * Likes only (pull-to-refresh); new likes are downloaded when their account's auto-download is on. Every signed-in Yandex
     * account is read one after the other, [first] at once and whatever its age, the others unless read within [maxAgeMs]; an
     * account the Plus gate refuses is not asked, and one account's failure leaves the others their turn.
     */
    suspend fun syncLikes(first: AccountId? = null, maxAgeMs: Long = 0L) {
        // The trace only tells the diagnostic log that a sync ran and how long it took
        val startedAt = journal.trace.now()
        journal.trace.begin(PlaybackTrace.Bg.LIKES)
        try {
            libraryRepository.loadCachedAll()
            plusGate.awaitReady()
            syncLikesOf(accounts = namedAccounts(first), blocks = { plusGate.blocks(it) || signInGate.locks(it) }) { account ->
                libraryRepository.refreshLikes(account, if (account == first) 0L else maxAgeMs)
            }
        } finally {
            journal.trace.end(PlaybackTrace.Bg.LIKES)
            journal.trace.slow("AccountSession.syncLikes", startedAt)
        }
    }

    /** The accounts the server has named (a provisional one has no lists yet), [first] leading, the others in the list's order. */
    private fun namedAccounts(first: AccountId?): List<AccountId> =
        authRepository.getAllAccounts().filter { it.hasRealUid }.map { it.accountId() }.let { all ->
            if (first != null && first in all) listOf(first) + (all - first) else all
        }

    /** Refreshes every account's subscription status (hasPlus) and profile from the server, those not refreshed yet in this process. */
    suspend fun refreshAccountStatus() {
        val startedAt = journal.trace.now()
        journal.trace.begin(PlaybackTrace.Bg.REFRESH)
        try {
            statusLock.withLock { refresher.refreshAll() }
        } finally {
            journal.trace.end(PlaybackTrace.Bg.REFRESH)
            journal.trace.slow("AccountSession.refreshStatus", startedAt)
        }
    }

    /** One account's status from the server (profile and Plus), journaled; null when there was no usable answer. */
    private suspend fun requestStatus(asked: UserAccount): StatusReply? = withContext(Dispatchers.IO) {
        // The account's own client, also while its uid is provisional: a fresh sign-in is not yet named
        val api = clients.api(asked.accountId())
        val tag = org.tegro.yamp.data.diagnostics.logHash(asked.uid)
        journal.record(PlaybackJournal.Kind.PLUS, detail = "asked $tag")
        try {
            val status = api.getAccountStatus().result ?: return@withContext null
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: ${plusWord(status.plusKnown, status.hasPlus)}")
            val avatar = status.avatarUrl ?: runCatching { api.getYandexLoginInfo().avatarUrl }.getOrNull()
            Log.i(TAG, "Account status refreshed: hasPlus=${status.hasPlus} (known=${status.plusKnown})")
            StatusReply(
                StatusAnswer(status.uidString, status.account?.login, status.displayUserName, if (status.plusKnown) status.hasPlus else null),
                avatar
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: unknown (${e.javaClass.simpleName})")
            Log.d(TAG, "Account status refresh: ${e.message}")
            null
        }
    }

    /** The server named [asked] [uid]: what was saved under a provisional id follows, and its My Wave queue exists (D63). */
    private suspend fun accountNamed(asked: UserAccount, uid: String, reply: StatusReply) {
        // What was saved under the provisional id follows the account (D59)
        if (uid != asked.uid) accountKeys.adoptRealUid(asked, uid)
        val account = AccountId.yandex(uid)
        // Signed in again: its hidden queues are back (D62), so is its marker
        authRepository.forgetRemovedAccount(account.value)
        // Its My Wave queue exists from sign-in on (D63); the user is taken into it only when no queue is active yet (the first
        // sign-in, or a start with none) — a sign-in never changes what plays
        playbackController.accountSignedIn(account)
        if (!asked.hasRealUid) {
            if (plusGate.blocks(account)) {
                _plusNotice.value = reply.answer.displayName.ifBlank { asked.displayName }.ifBlank { asked.login }.ifBlank { uid }
            }
            // Not entered, so nothing else reads its lists: its likes and playlists are read now
            scope.launch { syncNewAccount(account) }
        }
    }

    /** A fresh sign-in's lists (it is not made the active queue's account, so [PlaybackController.accountEntered] may not name it). */
    private suspend fun syncNewAccount(account: AccountId) {
        loadCached()
        syncLikes(first = account, maxAgeMs = OTHER_LIKES_TTL_MS)
        if (!plusGate.blocks(account) && !signInGate.locks(account)) playlistsRepository.refresh(account)
        favouriteTriggers.get().onAccountsChanged()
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
        scope.launch {
            val startedAt = journal.trace.now()
            journal.trace.begin(PlaybackTrace.Bg.REFRESH)
            try {
                statusLock.withLock { refresher.askPlusOfAll() }
            } finally {
                journal.trace.end(PlaybackTrace.Bg.REFRESH)
                journal.trace.slow("AccountSession.recheckPlus", startedAt)
            }
        }
    }

    /** One account's Plus answer: true or false only when the server gave a clear one (a failure or a partial answer keeps what was known). */
    private suspend fun requestPlus(account: UserAccount): Boolean? = withContext(Dispatchers.IO) {
        val tag = org.tegro.yamp.data.diagnostics.logHash(account.uid)
        journal.record(PlaybackJournal.Kind.PLUS, detail = "asked $tag")
        try {
            val status = clients.api(account.accountId()).getAccountStatus().result ?: return@withContext null
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: ${plusWord(status.plusKnown, status.hasPlus)}")
            status.hasPlus.takeIf { status.plusKnown }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            journal.record(PlaybackJournal.Kind.PLUS, detail = "answered $tag: unknown (${e.javaClass.simpleName})")
            Log.d(TAG, "Plus check for ${account.uid}: ${e.message}")
            null
        }
    }

    /** Fills in the name and avatar of an account saved before they were known. */
    suspend fun refreshProfileIfIncomplete() = withContext(Dispatchers.IO) {
        refreshAccountStatus()
    }

    suspend fun removeAccount(uid: String) {
        authRepository.getAllAccounts().firstOrNull { it.uid == uid }?.let { signOut(it) }
    }

    // Debug: test sign-out without losing credentials
    /**
     * "Hide (test sign-out)", debug builds only: the real sign-out of [uid] (D62 — its queues hidden, the active queue's
     * fallback, its lists and client dropped), except that its record and token are stashed instead of lost and its
     * downloads stay. [unhideAccount] signs it in again.
     */
    suspend fun hideAccount(uid: String) {
        if (!BuildConfig.DEBUG) return
        authRepository.getAllAccounts().firstOrNull { it.uid == uid }?.let { signOut(it, keepCredentials = true) }
    }

    /** "Unhide", debug builds only: exactly a re-sign-in with the same uid — its hidden queues come back (D62). */
    suspend fun unhideAccount(uid: String) {
        if (!BuildConfig.DEBUG) return
        val hidden = authRepository.hiddenAccounts.value.firstOrNull { it.uid == uid } ?: return
        authRepository.saveOrUpdateAccount(hidden)
        // Not stored: the stash keeps the token for another try
        if (authRepository.getAllAccounts().none { it.uid == uid }) return
        authRepository.takeHiddenAccount(uid)
        refreshAccountStatus()
        launch { loadCached() }
    }

    /**
     * Sign-out (D62): the account's queues — its My Wave too — stay as they are, hidden until the same account
     * signs in again (the switcher derives "removed" from the account list; keyed by uid, D59). What goes: the
     * account's cached lists, its network client and caches, and the downloads no remaining account likes. Its name
     * is kept for the hidden queues' marker. If the active queue was one of its, playback moves on (SignOutPlan).
     */
    private suspend fun signOut(leaving: UserAccount, keepCredentials: Boolean = false) {
        val id = leaving.accountId()
        // Signing in again refreshes it again (D62: its queues come back there)
        refreshGate.forget(leaving.uid)
        // A download still running for a leaving account fetches nothing more for it, and its likes keep no file
        if (!keepCredentials) likedDownloadActivity.leaving(setOf(id))
        try {
            leave(leaving, keepCredentials)
        } finally {
            likedDownloadActivity.left(setOf(id))
            playbackController.accountLeft(id)
        }
    }

    private suspend fun leave(account: UserAccount, keepCredentials: Boolean) {
        val id = account.accountId()
        playbackController.leaveAccount(id)
        // A sync still running for a leaving account would write its likes back after the cache is cleared
        libraryRepository.stopSync(id)
        playlistsRepository.stopRefresh(id)
        withContext(Dispatchers.IO) {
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
        // Debug: test sign-out without losing credentials — the record and its token wait for "Unhide"
        if (keepCredentials) authRepository.stashHiddenAccount(account)
        // A stash that could not be written keeps the account signed in rather than losing its token
        if (!keepCredentials || authRepository.hiddenAccounts.value.any { it.uid == account.uid }) {
            authRepository.removeAccount(account.uid)
        }
        // The signed-out account's lists leave memory with it; the others' are read again from the cache
        resetUserData()
        launch { loadCached() }
    }

    /**
     * Drops every signed-in account's cached lists (Settings → Developer, «Clear cached library lists») and reloads. Downloads
     * are not touched: «Remove all» in Settings → Storage → Downloads is their own removal (docs/downloads.md, 5a-6).
     * Likes and favourites not yet sent to the service stay, with the liked lists (R2-6).
     */
    suspend fun clearMusicCache() {
        withContext(Dispatchers.IO) { authRepository.getAllAccounts().forEach { cacheManager.invalidateLibraryLists(it.accountId().value) } }
        reloadAfterCacheClear()
    }

    private suspend fun reloadAfterCacheClear() {
        resetUserData()
        playbackController.clearWaveKeepHistory()
        scope.launch { syncLikes() }
    }

    private fun resetUserData() {
        // Answers kept by the network cache belong to the account that asked: another one never gets them (each account's
        // client has its own cache; no client is shared)
        scope.launch(Dispatchers.IO) { clients.evictCaches() }
        libraryRepository.resetForAccountChange()
        // Also closes an opened playlist: it is no longer in the list
        playlistsRepository.resetForAccountChange()
    }

    private companion object {
        const val TAG = "AccountSession"

        /** Another account's likes read within this are not read again on entering an account. */
        const val OTHER_LIKES_TTL_MS = 5 * 60_000L

        /** Plus is asked about at most this often when the app comes to the screen. */
        const val PLUS_RECHECK_MS = 60_000L
    }
}

/**
 * [sync] for every one of [accounts] in the order given, one at a time. An account the Plus gate refuses ([blocks]) is not
 * asked: the service answers all of it with 451. One account's failure leaves the others their turn.
 */
// Whatever a sync throws (network, HTTP, a broken answer) is logged and the next account has its turn; a cancelled one
// is the sign-out of that account, and only the caller's own cancellation ends the loop
@Suppress("TooGenericExceptionCaught", "SwallowedException")
internal suspend fun syncLikesOf(
    accounts: List<AccountId>,
    blocks: (AccountId) -> Boolean,
    sync: suspend (AccountId) -> Unit
) {
    accounts.filter { !blocks(it) }.forEach { account ->
        try {
            sync(account)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Its sign-out stopped it: the other accounts still go on
            kotlin.coroutines.coroutineContext.ensureActive()
        } catch (e: Exception) {
            Log.w("AccountSession", "Likes of an account not synced", e)
        }
    }
}

/** The accounts that leave [locked]: emitted per change, as the keys that are no longer in it. */
internal fun unlockedAccounts(locked: Flow<Set<String>>): Flow<Set<String>> =
    locked.runningFold(emptySet<String>() to emptySet<String>()) { (previous, _), now -> now to (previous - now) }
        .map { it.second }
        .filter { it.isNotEmpty() }

/**
 * Accounts that appear in the list: on the first emission every stored account (a start), later one that was not in the
 * previous list — a sign-in, which stores a provisional record. A provisional uid giving way to the real one, a record being
 * updated and an account signing out emit nothing for the others; an account that signs out and in again appears again.
 * Emitted per change, as the list of uids that are new.
 */
internal fun newAccounts(accounts: Flow<List<UserAccount>>): Flow<List<String>> =
    accounts.map { list -> list.map { it.uid } }
        .runningFold(null as List<String>? to emptyList<String>()) { (previous, _), now ->
            now to (if (previous == null) now else now.filter { it !in previous })
        }
        .map { it.second }
        .filter { it.isNotEmpty() }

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
