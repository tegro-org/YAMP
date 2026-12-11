package org.tegro.yamp.data.favourites

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.tegro.yamp.data.provider.ProviderRegistry
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What reads the accounts' favourites from their services into the mirrors (docs/favourites.md §2, §4, §5), and sends what was changed
 * without a connection: app start and pull-to-refresh, for every signed-in Jellyfin and Yandex account (its provider is built here,
 * which registers its [FavouriteSync]). The first good link flushes the queues and reads what an offline start missed ([TrackReactions]).
 * Never on the main thread; one sweep at a time.
 */
@Singleton
class FavouriteTriggers internal constructor(
    private val buildProviders: () -> Unit,
    private val syncs: FavouriteSyncs,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    @Inject
    constructor(registry: ProviderRegistry, syncs: FavouriteSyncs) : this({
        // Every signed-in Jellyfin and Yandex account: building a provider registers its sync
        registry.jellyfin()
        registry.all()
    }, syncs)

    private val sweeping = Mutex()

    /** App start: the queues go out, then every mirror is read again. The job ends with the sweep. */
    fun onStart(): Job = sweep()

    /** Pull-to-refresh: the same. */
    fun onPull(): Job = sweep()

    /**
     * An account was entered or signed in: a provider that has no sync yet gets one (a sign-in builds it here) and what no mirror
     * has read yet is read; a mirror that was read is left as it is.
     */
    fun onAccountsChanged(): Job = sweep(onlyUnloaded = true)

    private fun sweep(onlyUnloaded: Boolean = false): Job =
        scope.launch {
            if (!sweeping.tryLock()) return@launch
            try {
                buildProviders()
                syncs.flushAll()
                syncs.refreshAll(onlyUnloaded)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.w(TAG, "The favourites were not read", e)
            } finally {
                sweeping.unlock()
            }
        }

    private companion object {
        const val TAG = "FavouriteTriggers"
    }
}
