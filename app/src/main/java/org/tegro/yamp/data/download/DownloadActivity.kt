package org.tegro.yamp.data.download

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the downloads of all accounts share (5a-5, 5a-6): the turn (one file at a time, whatever work asks), the marks of the
 * items whose first run has ended, the accounts being signed out, and the "Cancel" numbers of older builds, which work already
 * queued by one still reads. Cancel is now per item ([ItemDownloads.stop]). The numbers are kept on disk: queued work
 * outlives the process.
 */
@Singleton
class DownloadActivity internal constructor(
    private val session: (AccountId) -> Any? = { null },
    private val open: () -> SharedPreferences
) {
    @Inject
    constructor(@ApplicationContext context: Context, auth: AuthRepository, jellyfin: JellyfinAccountStore) : this(
        { account -> if (account.provider == Provider.JELLYFIN) jellyfin.account(account)?.addedAt else auth.session(account) },
        { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    )

    private val prefs by lazy { open() }

    /** Held while one file is fetched, so downloads never run side by side. */
    val turn = Mutex()

    private val _cancelled by lazy {
        MutableStateFlow(
            prefs.all.entries.filter { it.key.startsWith(CANCELLED) }
                .mapNotNull { (key, value) -> (value as? Long)?.let { key.removePrefix(CANCELLED) to it } }
                .toMap()
        )
    }

    /** The number of each account's last "Cancel" of an older build. */
    val cancelled: StateFlow<Map<String, Long>> get() = _cancelled.asStateFlow()

    @Synchronized
    fun nextSequence(): Long {
        val next = prefs.getLong(SEQUENCE, 0L) + 1
        prefs.edit { putLong(SEQUENCE, next) }
        return next
    }

    fun isCancelled(account: AccountId, sequence: Long): Boolean = sequence < (_cancelled.value[account.value] ?: 0L)

    private val _firstRunEnded by lazy {
        MutableStateFlow(prefs.getStringSet(FIRST_RUN_ENDED, emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet())
    }

    /**
     * The origins whose first run has ended (user, 2026-12-07): every song tried, or stopped with «Stop and keep». It ends
     * once and stays ended, so it is kept here (no column: "Retry" or a sync makes members pending again, which says nothing).
     * It decides only whether a Cancel asks.
     */
    val firstRunEnded: StateFlow<Set<Long>> get() = _firstRunEnded.asStateFlow()

    @Synchronized
    fun markFirstRunEnded(origins: Collection<Long>) {
        val next = _firstRunEnded.value + origins
        if (next == _firstRunEnded.value) return
        _firstRunEnded.value = next
        prefs.edit { putStringSet(FIRST_RUN_ENDED, next.mapTo(HashSet()) { it.toString() }) }
    }

    /** The origin is gone: its mark goes with it (an origin id is never reused, but the set must not grow for ever). */
    @Synchronized
    fun forgetFirstRuns(origins: Collection<Long>) {
        val next = _firstRunEnded.value - origins.toSet()
        if (next == _firstRunEnded.value) return
        _firstRunEnded.value = next
        prefs.edit { putStringSet(FIRST_RUN_ENDED, next.mapTo(HashSet()) { it.toString() }) }
    }

    private val leaving = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val generations = mutableMapOf<AccountId, Long>()
    private val observed = mutableMapOf<AccountId, Any?>()

    /** Invalidates in-flight reads even if the same ID signs straight back in. */
    @Synchronized
    fun generation(account: AccountId): Long {
        val login = session(account)
        if (observed.put(account, login) != login) generations[account] = (generations[account] ?: 0L) + 1L
        return generations[account] ?: 0L
    }

    /** [accounts] are being signed out: nothing more is fetched for them, and their likes keep no file. */
    @Synchronized
    fun leaving(accounts: Collection<AccountId>) {
        accounts.forEach {
            leaving.add(it.value)
            generations[it] = (generations[it] ?: 0L) + 1L
            observed.remove(it)
        }
    }

    /** The sign-out is over (the accounts are gone from the list, or stayed after all). */
    fun left(accounts: Collection<AccountId>) {
        accounts.forEach { leaving.remove(it.value) }
    }

    fun isLeaving(account: AccountId): Boolean = account.value in leaving

    private companion object {
        const val FILE = "download_runs"
        const val SEQUENCE = "sequence"
        const val CANCELLED = "cancelled|"
        const val FIRST_RUN_ENDED = "first_run_ended"
    }
}
