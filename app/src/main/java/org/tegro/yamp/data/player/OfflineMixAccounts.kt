package org.tegro.yamp.data.player

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.download.OfflineDownloads
import org.tegro.yamp.data.network.NetworkMonitor
import org.tegro.yamp.data.network.TrackUrlResolver
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import javax.inject.Inject
import javax.inject.Singleton

/** An account that has something offline: the queue list's offline mix row says how many tracks its mix would play. */
data class OfflineMixOffer(val account: AccountId, val tracks: Int)

/**
 * Which accounts get an offline mix row in the queue list (docs/downloads.md, "How the user gets there"): those that **cannot be
 * reached** and have **something offline** — a playable cached track or download of their own. This device never has one, and a
 * Yandex account the Plus gate refuses is not "unreachable" (its music is refused, not lost).
 *
 * The app tracks the link of the playing queue's provider only, so the others are asked here, briefly, when the list opens (and
 * while it stays open): the Yandex service once for all its accounts, each Jellyfin server once, all in parallel, off the main
 * thread. The playing account's own link state counts too. Nothing runs in the background.
 */
@Singleton
class OfflineMixAccounts internal constructor(
    /** The signed-in accounts that could have a mix: every provider but "This device". */
    private val accounts: () -> List<AccountId>,
    private val cache: PlaybackCacheView,
    private val downloads: OfflineDownloads,
    /** Whether a downloaded copy plays in the account's sound. */
    private val playable: (String, AccountId) -> Boolean,
    private val soundCompatible: (AccountId) -> Boolean,
    private val plusBlocked: (AccountId) -> Boolean,
    /** Of the given accounts, those whose server answers now. */
    private val answering: suspend (List<AccountId>) -> Set<AccountId>
) {
    @Inject
    internal constructor(
        signedIn: SignedInAccounts,
        cache: PlaybackCacheView,
        downloads: OfflineDownloads,
        preload: TrackUrlResolver,
        plusGate: PlusGate,
        network: NetworkMonitor,
        jellyfin: JellyfinAccountStore,
        signInGate: org.tegro.yamp.data.account.SignInGate
    ) : this(
        // An account that must sign in again has no offline mix (D126)
        { signedIn.accounts.value.map { it.id }.filter { it.provider != Provider.LOCAL && !signInGate.locks(it) } },
        cache, downloads, preload::hasPlayableCopy, preload::isCompatibleSound, plusGate::blocks,
        { asked -> AccountReachability(network, jellyfin).answering(asked) }
    )

    /** The accounts with something offline, each with the size of its mix. Reads the saved likes (IO); never the network. */
    suspend fun offers(): List<OfflineMixOffer> = accounts().filterNot(plusBlocked).mapNotNull { account ->
        downloads.refresh(account)
        val count = OfflineMix.countOf(cache.completeTracks(account.value, soundCompatible(account)), downloads.idsOf(account)) { playable(it, account) }
        if (count > 0) OfflineMixOffer(account, count) else null
    }

    /**
     * The offers of the accounts that cannot be reached: the server does not answer, or [playing] is the account the link state of
     * the playing queue says is out of reach ([playingLinkDown]).
     */
    suspend fun rows(playing: AccountId?, playingLinkDown: Boolean): List<OfflineMixOffer> {
        val offers = offers()
        if (offers.isEmpty()) return offers
        val up = answering(offers.map { it.account })
        return offers.filter { it.account !in up || (playingLinkDown && it.account == playing) }
    }
}

/** Whether an account's server answers: a short connection to the Yandex service or to the Jellyfin server of the account. */
internal class AccountReachability(private val network: NetworkMonitor, private val jellyfin: JellyfinAccountStore) {
    suspend fun answering(accounts: List<AccountId>): Set<AccountId> {
        if (!network.isCurrentlyConnected()) return emptySet()
        return coroutineScope {
            val yandex = accounts.filter { it.provider == Provider.YANDEX }
            val yandexUp = if (yandex.isEmpty()) null else async { network.isYandexReachable(TIMEOUT_MS) }
            val servers = HashMap<Endpoint, kotlinx.coroutines.Deferred<Boolean>>()
            val ofAccount = accounts.filter { it.provider == Provider.JELLYFIN }.associateWith { account ->
                endpointOf(account)?.let { endpoint -> servers.getOrPut(endpoint) { async { network.isReachable(endpoint.host, endpoint.port, TIMEOUT_MS) } } }
            }
            val answering = HashSet<AccountId>()
            if (yandexUp?.await() == true) answering += yandex
            // A server whose address cannot be read is not known to be down: no row
            ofAccount.forEach { (account, probe) -> if (probe == null || probe.await()) answering += account }
            answering += accounts.filter { it.provider != Provider.YANDEX && it.provider != Provider.JELLYFIN }
            answering
        }
    }

    private data class Endpoint(val host: String, val port: Int)

    private fun endpointOf(account: AccountId): Endpoint? {
        val url = jellyfin.accounts.value.firstOrNull { it.id == account }?.serverUrl ?: return null
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: if (uri.scheme.equals("http", ignoreCase = true)) HTTP_PORT else HTTPS_PORT
        return Endpoint(host, port)
    }

    private companion object {
        const val TIMEOUT_MS = 2_000
        const val HTTP_PORT = 80
        const val HTTPS_PORT = 443
    }
}
