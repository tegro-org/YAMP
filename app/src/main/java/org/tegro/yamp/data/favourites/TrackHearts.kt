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
    /**
     * [track]'s heart. [account]: whose the row or page is; null: the account in context for a Yandex track (a Yandex
     * search result acts on it, 5a-5), the signed-in account the ref names for any other.
     */
    fun canHeart(track: Track, account: AccountId? = null): Boolean

    /** The hearts of a page whose tracks all belong to [account] (null: the context's). */
    fun canHeartIn(account: AccountId?): Boolean
}

/**
 * The heart of the track that is playing (full-screen and wide player, Home, notification, lock screen, Android Auto,
 * widgets; 5b step 7): the track's own account decides, by [TrackHearts.canHeart]. A Yandex track keeps its heart whatever the
 * registry says (the pre-5b rule: it plays from a Yandex account, whose provider always has TRACK likes), so the surfaces of the
 * working path cannot lose it. A station is not a track: its heart (the favourite) is the radio's own, not decided here.
 */
fun TrackHearts.canHeartPlaying(track: Track): Boolean = track.ref.service == Provider.YANDEX || canHeart(track)

/** The one rule: the account can favourite tracks. */
fun Favorites?.heartsTracks(): Boolean = this?.can(FavKind.TRACK) == true

/**
 * The account a heart on [ref] writes to: [given] (the row's or page's); else the account in context for a Yandex
 * track (it plays and likes there, D56) and the account its ref names for another provider's (D84); null when none is
 * signed in. Pure; unit-tested.
 */
internal fun heartAccountOf(ref: MediaRef?, given: AccountId?, context: () -> AccountId?, accountOf: (MediaRef) -> AccountId?): AccountId? =
    given ?: when {
        ref == null -> null
        ref.service == Provider.YANDEX -> context()
        else -> accountOf(ref)
    }

/** [TrackHearts] over the signed-in accounts' providers. */
@Singleton
class ProviderTrackHearts internal constructor(
    private val favoritesOf: (AccountId) -> Favorites?,
    private val contextAccount: () -> AccountId?,
    private val accountOfRef: (MediaRef) -> AccountId?
) : TrackHearts {
    @Inject
    constructor(registry: ProviderRegistry, accounts: AccountContext) : this(
        { registry.provider(it)?.favorites },
        { accounts.current() },
        { ref -> accounts.accountOf(ref) }
    )

    override fun canHeart(track: Track, account: AccountId?): Boolean {
        // No account to write to (another provider's track whose account is not signed in, a radio station): no heart
        val owner = heartAccountOf(MediaRef.parse(track.ref.value), account, contextAccount, accountOfRef) ?: return false
        return favoritesOf(owner).heartsTracks()
    }

    /**
     * The signed-in account a track of another provider belongs to (its server's, This device); null for a Yandex track
     * (the context's) and for none signed in. A menu opened from the player names no account: this is whose hearts it shows.
     */
    fun otherAccountOf(track: Track): AccountId? =
        MediaRef.parse(track.ref.value)?.takeIf { it.service != Provider.YANDEX }?.let(accountOfRef)

    override fun canHeartIn(account: AccountId?): Boolean {
        val id = account ?: contextAccount() ?: return false
        return favoritesOf(id).heartsTracks()
    }
}
