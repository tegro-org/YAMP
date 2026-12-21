package org.tegro.yamp.data.provider

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import javax.inject.Inject
import javax.inject.Singleton

/** An item and the account whose provider gave it: what a provider badge names (D21). */
data class Sourced<out T>(val item: T, val account: AccountId)

/** What a query finds, in the user's account order at submission. */
data class ComposedSearch(
    val tracks: List<Sourced<Track>> = emptyList(),
    val artists: List<Sourced<Artist>> = emptyList(),
    val albums: List<Sourced<Album>> = emptyList()
) {
    fun retaining(accounts: Set<AccountId>) = ComposedSearch(
        tracks.filter { it.account in accounts },
        artists.filter { it.account in accounts },
        albums.filter { it.account in accounts }
    )
}

/** App Search alone queries the shared Yandex catalogue once, as the first Yandex account in directory order. */
@Singleton
class ProviderComposition @Inject constructor(
    private val registry: ProviderRegistry,
    private val signedIn: SignedInAccounts
) {
    val accounts get() = signedIn.accounts

    data class Plan(val yandex: AccountId?, val providers: List<MusicProvider>)

    fun plan(): Plan {
        val ordered = signedIn.current()
        val yandex = ordered.firstOrNull { it.provider == Provider.YANDEX }?.id
        return Plan(yandex, ordered.filter { it.provider != Provider.YANDEX || it.id == yandex }
            .mapNotNull { registry.provider(it.id) }.filter { it.search != null })
    }

    /** A re-login under the same id creates a new provider. Do not offer the old session's hits. */
    fun validAccounts(plan: Plan): Set<AccountId> =
        plan.providers.filter { registry.provider(it.account) === it }.mapTo(mutableSetOf()) { it.account }

    /**
     * Searches every composed provider at once and keeps their order per type. A provider that fails is left out;
     * when every one fails the error is the first one (the screen keeps what it showed, as before composition).
     */
    suspend fun search(text: String, plan: Plan): Outcome<ComposedSearch> = coroutineScope {
        val valid = validAccounts(plan)
        val searching = plan.providers.filter { it.account in valid }
            .mapNotNull { p -> p.search?.let { search -> p.account to async { search.search(text) } } }
        if (searching.isEmpty()) return@coroutineScope Outcome.Err(ProviderError.NotFound)
        val results = searching.map { (account, found) -> account to found.await() }
        val stillValid = validAccounts(plan)
        val ok = results.filter { it.first in stillValid }
            .mapNotNull { (account, outcome) -> (outcome as? Outcome.Ok)?.let { account to it.value } }
        if (ok.isEmpty()) return@coroutineScope results.first().second as? Outcome.Err ?: Outcome.Err(ProviderError.NotFound)
        Outcome.Ok(
            ComposedSearch(
                tracks = ok.flatMap { (account, r) -> r.tracks.map { Sourced(it, account) } },
                artists = ok.flatMap { (account, r) -> r.artists.map { Sourced(it, account) } },
                albums = ok.flatMap { (account, r) -> r.albums.map { Sourced(it, account) } }
            )
        )
    }

}
