package org.tegro.yamp.data.provider

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import javax.inject.Inject
import javax.inject.Singleton

/** An item and the account whose provider gave it: what a provider badge names (D21). */
data class Sourced<out T>(val item: T, val account: AccountId)

/**
 * What a query finds across the composed providers, one list per type in the stable provider order (D75).
 * [showBadges] is false with one provider: then the screen looks exactly as before composition.
 */
data class ComposedSearch(
    val tracks: List<Sourced<Track>> = emptyList(),
    val artists: List<Sourced<Artist>> = emptyList(),
    val albums: List<Sourced<Album>> = emptyList(),
    val showBadges: Boolean = false
)

/**
 * What of this result still belongs to a signed-in account ([signedIn], by [AccountId]): every track, artist and album row of an
 * account that was removed meanwhile is dropped, so no row can start a queue under a removed account's key (Phase 11 B6). The
 * provider badges are recomputed from the rows that stay (badges only while they really mix accounts, as [ProviderComposition.search]
 * sets them). A result with nothing to drop is returned as it is. Pure.
 */
fun ComposedSearch.onlySignedIn(signedIn: Set<AccountId>): ComposedSearch {
    val keptTracks = tracks.filter { it.account in signedIn }
    val keptArtists = artists.filter { it.account in signedIn }
    val keptAlbums = albums.filter { it.account in signedIn }
    if (keptTracks.size == tracks.size && keptArtists.size == artists.size && keptAlbums.size == albums.size) return this
    val accounts = (keptTracks.map { it.account } + keptArtists.map { it.account } + keptAlbums.map { it.account }).toSet()
    return copy(tracks = keptTracks, artists = keptArtists, albums = keptAlbums, showBadges = accounts.size >= 2)
}

/**
 * Builds Search, Library and Home from provider sections (C7, D19, D21, D75; docs/phase-3-providers.md step 16).
 *
 * The composed providers are, in this order: the search account's Yandex provider (the first signed-in Yandex account in the
 * user's order, D90, Phase 11 §3.3 — stable, it does not follow the queue; several Yandex accounts never merge), then each
 * account of another service in sign-in order (Jellyfin, Phase 4), then "This device" (Phase 4d). A section shows only when a
 * provider has the capability.
 */
@Singleton
class ProviderComposition @Inject constructor(
    private val registry: ProviderRegistry,
    private val accountContext: AccountContext,
    /** An account that must sign in again is not searched (D126). */
    private val signInGate: org.tegro.yamp.data.account.SignInGate = org.tegro.yamp.data.account.SignInGate.None
) {
    /** The providers a screen composes, in the stable order. Empty while nobody is signed in. */
    fun providers(): List<MusicProvider> {
        val yandex = accountContext.firstYandex()?.let(registry::provider)
        // Then each account of another service in sign-in order (step 24): Jellyfin, then "This device" (D92)
        return listOfNotNull(yandex) + registry.others()
    }

    /** The providers that have a library, for the Library screen's sections. */
    fun libraries(): List<Pair<AccountId, Library>> = providers().mapNotNull { p -> p.library?.let { p.account to it } }

    /**
     * Searches every composed provider at once and keeps their order per type. A provider that fails is left out;
     * when every one fails the error is the first one (the screen keeps what it showed, as before composition).
     */
    suspend fun search(text: String): Outcome<ComposedSearch> = coroutineScope {
        val searching = providers().filterNot { signInGate.locks(it.account) }.mapNotNull { p -> p.search?.let { search -> p.account to async { search.search(text) } } }
        if (searching.isEmpty()) return@coroutineScope Outcome.Err(ProviderError.NotFound)
        val results = searching.map { (account, found) -> account to found.await() }
        val ok = results.mapNotNull { (account, outcome) -> (outcome as? Outcome.Ok)?.let { account to it.value } }
        if (ok.isEmpty()) return@coroutineScope results.first().second as Outcome.Err
        Outcome.Ok(
            ComposedSearch(
                tracks = ok.flatMap { (account, r) -> r.tracks.map { Sourced(it, account) } },
                artists = ok.flatMap { (account, r) -> r.artists.map { Sourced(it, account) } },
                albums = ok.flatMap { (account, r) -> r.albums.map { Sourced(it, account) } },
                // Badges only while the list really mixes providers (canvas `sr-results` / `sr-single`)
                showBadges = ok.count { (_, r) -> r.tracks.isNotEmpty() || r.artists.isNotEmpty() || r.albums.isNotEmpty() } >= 2
            )
        )
    }
}
