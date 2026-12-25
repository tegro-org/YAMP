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

    /** The same server + user is already signed in: nothing stored, nothing created twice (D78). */
    data class Duplicate(val existing: JellyfinAccount) : JellyfinAdded

    /** The token could not be stored: nothing changed. */
    data object NotSaved : JellyfinAdded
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

    fun add(signedIn: SignedIn): JellyfinAdded {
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
        when (store.add(account)) {
            JellyfinStored.DUPLICATE -> return JellyfinAdded.Duplicate(store.account(account.id) ?: account)
            JellyfinStored.NOT_SAVED -> return JellyfinAdded.NotSaved
            // Its client and provider were built on the old record (the address may have changed)
            JellyfinStored.SIGNED_IN_AGAIN -> {
                registry.forget(account.id)
                clients.forget(account.id)
            }
            JellyfinStored.ADDED -> Unit
        }
        // Its queues come back if it was signed out before (D62); else its empty default queue is made (D83)
        authRepository.forgetRemovedAccount(account.id.value)
        playbackController.ensureDefaultQueue(account.id, account.serverName.ifBlank { "Jellyfin" })
        return JellyfinAdded.Added(account)
    }

    /**
     * Sign-out (D62): the account's queues stay, hidden under "Removed accounts" with its name; when one of them is
     * active, playback leaves it for a staying account's queue (SignOutPlan). The token, the HTTP
     * cache and its database go, and its downloads no other signed-in account of the same server saved (gap b).
     */
    fun signOut(id: AccountId) {
        val account = store.account(id) ?: return
        playbackController.leaveAccount(id)
        authRepository.rememberRemovedAccount(id.value, account.label)
        store.remove(id)
        playbackController.accountLeft(id)
        registry.forget(id)
        clients.forget(id)
        databases.delete(id)
        io.launch {
            runCatching { favourites.forget(id.value) }
            downloads.removeAccount(id)
            streamCache.removeAccount(id.value)
        }
    }
}
