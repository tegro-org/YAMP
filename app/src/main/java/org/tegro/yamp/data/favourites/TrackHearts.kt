package org.tegro.yamp.data.favourites

import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.queue.fitsQueueOf
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether a track row, a menu or a page shows a heart (docs/favourites.md §7). One answer for every screen: the
 * track's own account's provider says so by its [Favorites] capability — never a hard-coded service. Hidden, not
 * disabled, when the provider has no favourites or not for tracks (an old Jellyfin server).
 *
 * In memory only (a map lookup per call), so a row may ask while it scrolls.
 */
interface TrackHearts {
    fun canHeart(track: Track, account: AccountId?): Boolean

    /** A missing account (e.g. an old History row) never borrows another account's heart. */
    fun canHeartIn(account: AccountId?): Boolean
}

/** The one rule: the account can favourite tracks. */
fun Favorites?.heartsTracks(): Boolean = this?.can(FavKind.TRACK) == true

/** [TrackHearts] over the signed-in accounts' providers. */
@Singleton
class ProviderTrackHearts internal constructor(
    private val favoritesOf: (AccountId) -> Favorites?
) : TrackHearts {
    @Inject
    constructor(registry: ProviderRegistry) : this({ registry.provider(it)?.favorites })

    override fun canHeart(track: Track, account: AccountId?): Boolean =
        track.ref.fitsQueueOf(account) && canHeartIn(account)

    override fun canHeartIn(account: AccountId?): Boolean = account?.let(favoritesOf).heartsTracks()
}
