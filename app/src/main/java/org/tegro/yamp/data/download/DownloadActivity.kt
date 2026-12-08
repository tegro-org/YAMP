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
import org.tegro.yamp.domain.account.AccountId
import javax.inject.Inject
import javax.inject.Singleton

/** One account's share of the running download: its files, how many are through, and whether the current one is its. */
data class AccountDownload(
    val done: Int,
    val total: Int,
    val active: Boolean,
    val title: String = "",
    val artist: String = ""
)

/** The queued run that is downloading now, by its [sequence], and the share of every account in it (`AccountId.value`). */
data class RunProgress(val sequence: Long, val accounts: Map<String, AccountDownload>)

/**
 * What the downloads of all accounts share (5a-5): the turn (one file at a time, whatever work asks), the progress of
 * the running run by account, and each account's "Cancel". Runs are numbered; a cancel covers the runs asked for before
 * it, so it stops one account without cancelling the work the others are in, and a later request starts again. The
 * numbers are kept on disk: queued work outlives the process.
 */
@Singleton
class DownloadActivity internal constructor(private val open: () -> SharedPreferences) {
    @Inject
    constructor(@ApplicationContext context: Context) : this({ context.getSharedPreferences(FILE, Context.MODE_PRIVATE) })

    private val prefs by lazy { open() }

    /** Held while one file is fetched, so downloads never run side by side. */
    val turn = Mutex()

    private val _run = MutableStateFlow<RunProgress?>(null)
    val run: StateFlow<RunProgress?> = _run.asStateFlow()

    fun publish(progress: RunProgress?) {
        _run.value = progress
    }

    private val _cancelled by lazy {
        MutableStateFlow(
            prefs.all.entries.filter { it.key.startsWith(CANCELLED) }
                .mapNotNull { (key, value) -> (value as? Long)?.let { key.removePrefix(CANCELLED) to it } }
                .toMap()
        )
    }

    /** The number of each account's last "Cancel". */
    val cancelled: StateFlow<Map<String, Long>> get() = _cancelled.asStateFlow()

    @Synchronized
    fun nextSequence(): Long {
        val next = prefs.getLong(SEQUENCE, 0L) + 1
        prefs.edit { putLong(SEQUENCE, next) }
        return next
    }

    /** Stops [account]'s part of every run asked for until now. */
    fun cancel(account: AccountId) {
        val at = nextSequence()
        prefs.edit { putLong(CANCELLED + account.value, at) }
        _cancelled.update { it + (account.value to at) }
    }

    fun isCancelled(account: AccountId, sequence: Long): Boolean = sequence < (_cancelled.value[account.value] ?: 0L)

    private val leaving = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** [accounts] are being signed out: nothing more is fetched for them, and their likes keep no file. */
    fun leaving(accounts: Collection<AccountId>) {
        accounts.forEach { leaving.add(it.value) }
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
    }
}
