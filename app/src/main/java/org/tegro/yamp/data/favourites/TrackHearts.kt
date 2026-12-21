package org.tegro.yamp.data.favourites

import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.service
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
    /** [track]'s heart on a row or a menu of [account]: the surface names whose it is (Phase 11, D115). */
    fun canHeart(track: Track, account: AccountId): Boolean

    /** The hearts of a page whose tracks all belong to [account]. */
    fun canHeartIn(account: AccountId): Boolean

    /**
     * Whether the provider a non-Yandex [track]'s ref names (its server's, This device) can favourite tracks: a
     * capability of the service, not of one user. What plays asks it ([canHeartPlaying]).
     */
    fun canHeartByRef(track: Track): Boolean
}

/**
 * The heart of the track that is playing (full-screen and wide player, Home, notification, lock screen, Android Auto,
 * widgets; 5b step 7): the track's own provider decides, by [TrackHearts.canHeartByRef]. A Yandex track keeps its heart whatever the
 * registry says (the pre-5b rule: it plays from a Yandex account, whose provider always has TRACK likes), so the surfaces of the
 * working path cannot lose it. A station is not a track: its heart (the favourite) is the radio's own, not decided here.
 */
fun TrackHearts.canHeartPlaying(track: Track): Boolean = track.ref.service == Provider.YANDEX || canHeartByRef(track)

/** The one rule: the account can favourite tracks. */
fun Favorites?.heartsTracks(): Boolean = this?.can(FavKind.TRACK) == true

/** [TrackHearts] over the signed-in accounts' providers. */
@Singleton
class ProviderTrackHearts internal constructor(
    private val favoritesOf: (AccountId) -> Favorites?,
    private val accountOfRef: (MediaRef) -> AccountId?
) : TrackHearts {
    @Inject
    constructor(registry: ProviderRegistry, accounts: AccountContext) : this(
        { registry.provider(it)?.favorites },
        { ref -> accounts.accountOf(ref) }
    )

    override fun canHeart(track: Track, account: AccountId): Boolean = favoritesOf(account).heartsTracks()

    override fun canHeartIn(account: AccountId): Boolean = favoritesOf(account).heartsTracks()

    override fun canHeartByRef(track: Track): Boolean =
        MediaRef.parse(track.ref.value)?.takeIf { it.service != Provider.YANDEX }?.let(accountOfRef)
            ?.let { favoritesOf(it).heartsTracks() } == true
}
