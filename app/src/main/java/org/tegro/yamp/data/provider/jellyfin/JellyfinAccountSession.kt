package org.tegro.yamp.data.provider.jellyfin

import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.cache.JellyfinDatabases
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.provider.jellyfin.SignedIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** What a completed Jellyfin sign-in led to. */
sealed interface JellyfinAdded {
    data class Added(val account: JellyfinAccount) : JellyfinAdded
    data object StorageUnavailable : JellyfinAdded
    data object WriteFailed : JellyfinAdded

    /** The same server + user is already signed in: nothing stored, nothing created twice (D78). */
    data class Duplicate(val existing: JellyfinAccount) : JellyfinAdded
}

/**
 * The Jellyfin account lifecycle (docs/phase-3-providers.md §5): a completed sign-in is stored and gets its default
 * queue (D83); a sign-out hides its queues until the same server + user signs in again (D62).
 */
@Singleton
class JellyfinAccountSession @Inject constructor(
    private val store: JellyfinAccountStore,
    private val clients: JellyfinClients,
    private val authRepository: AuthRepository,
    private val playbackController: PlaybackController,
    private val registry: ProviderRegistry,
    private val databases: JellyfinDatabases,
    private val downloads: org.tegro.yamp.data.download.DownloadCleanup,
    private val streamCache: org.tegro.yamp.data.player.StreamCache,
    /** What the account's favourites left in the cache database (5b): its mirror and its offline queue. */
    private val favourites: org.tegro.yamp.data.favourites.FavouriteStore
) {
    /** Removing a signed-out account's downloads touches the disk: off the caller's thread. */
    private val io = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    suspend fun add(signedIn: SignedIn, confirmedRecovery: Boolean = false): JellyfinAdded =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { save(signedIn, confirmedRecovery) }
            if (result is JellyfinAdded.Added) {
                val account = result.account
                authRepository.forgetRemovedAccount(account.id.value)
                playbackController.ensureDefaultQueue(account.id, account.serverName.ifBlank { "Jellyfin" })
            }
            result
        }

    private fun save(signedIn: SignedIn, confirmedRecovery: Boolean): JellyfinAdded {
        val readable = store.retryDirectory()
        val account = JellyfinAccount(
            serverUrl = signedIn.serverUrl,
            serverId = signedIn.serverId,
            serverName = signedIn.serverName,
            serverVersion = signedIn.serverVersion,
            serverVersionAt = System.currentTimeMillis(),
            userId = signedIn.userId,
            userName = signedIn.userName,
            token = signedIn.token
        )
        store.account(account.id)?.let { return JellyfinAdded.Duplicate(it) }
        val saved = if (readable) store.add(account) else confirmedRecovery && store.recover(account)
        if (!saved) {
            store.account(account.id)?.let { return JellyfinAdded.Duplicate(it) }
            return if (readable) JellyfinAdded.WriteFailed else JellyfinAdded.StorageUnavailable
        }
        return JellyfinAdded.Added(account)
    }

    /**
     * Sign-out (D62): the account's queues stay, hidden under "Removed accounts" with its name; when one of them is
     * active, playback leaves it for a remaining queue, paused. The token, the HTTP
     * cache and its database go, and its downloads no other signed-in account of the same server saved (gap b).
     */
    suspend fun signOut(id: AccountId): Boolean {
        val fallback = playbackController.fallbackAccount(setOf(id))
        val account = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.remove(id) } ?: return false
        playbackController.leaveAccount(id, fallback)
        authRepository.rememberRemovedAccount(id.value, account.label)
        registry.forget(id)
        clients.forget(id)
        databases.delete(id)
        io.launch {
            runCatching { favourites.forget(id.value) }
            downloads.removeAccount(id)
            streamCache.removeAccount(id.value)
        }
        return true
    }
}
