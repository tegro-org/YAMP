package org.tegro.yamp.data.favourites

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.player.TrackReactions
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.queue.MediaRef
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether an album, an artist or a playlist has a heart (a header button, a ⋮ menu row) and what it shows (docs/favourites.md §7):
 * the item's own account's provider says so by its [Favorites] capability for that [FavKind], never a hard-coded service. Hidden,
 * not disabled, when the account has no favourites or not for that kind (an old Jellyfin server, Yandex until it gets albums). The
 * track version is [TrackHearts].
 *
 * [account] is the page's or list's own; null only for a Yandex page, which is the context account's (D56).
 */
interface ItemHearts {
    /** [account]'s provider can favourite [kind]. In memory only. */
    fun canHeart(account: AccountId?, kind: FavKind): Boolean

    /**
     * [canHeart] for this very [item]: a service may refuse some items of a kind it supports (Yandex: a playlist you own, the
     * «Liked» collection), and then no heart or menu row is drawn for it. In memory only.
     */
    fun canHeart(account: AccountId?, kind: FavKind, item: MediaRef): Boolean = canHeart(account, kind)

    /** The favourites of [kind] in [account], live: what a heart shows. Empty (and never subscribed) where [canHeart] is false. */
    fun favouriteIds(account: AccountId?, kind: FavKind): Flow<Set<MediaRef>>

    /** Flips [item]'s favourite in [account] (see `TrackReactions.toggleFavourite`). Albums, artists and playlists; tracks have their own heart. */
    fun toggle(account: AccountId?, item: MediaRef, kind: FavKind)

    /**
     * Removes [item] from [account]'s favourites whatever the account's set says now (`TrackReactions.setFavourite` with `on = false`):
     * the heart of a row in a «Favourites» group, which must not add it back when the set is not read yet.
     */
    fun remove(account: AccountId?, item: MediaRef, kind: FavKind)
}

/** [ItemHearts] over the signed-in accounts' providers. */
@Singleton
class ProviderItemHearts internal constructor(
    private val favoritesOf: (AccountId) -> Favorites?,
    private val contextAccount: () -> AccountId?,
    private val flip: (AccountId, MediaRef, FavKind) -> Unit,
    private val unfavourite: (AccountId, MediaRef, FavKind) -> Unit
) : ItemHearts {
    @Inject
    constructor(registry: ProviderRegistry, accounts: AccountContext, reactions: TrackReactions) : this(
        { registry.provider(it)?.favorites },
        { accounts.current() },
        { account, item, kind -> reactions.toggleFavourite(item, kind, account) },
        { account, item, kind -> reactions.setFavourite(item, kind, account, on = false) }
    )

    private fun favoritesIn(account: AccountId?, kind: FavKind): Favorites? =
        (account ?: contextAccount())?.let(favoritesOf)?.takeIf { it.can(kind) }

    override fun canHeart(account: AccountId?, kind: FavKind): Boolean = favoritesIn(account, kind) != null

    override fun canHeart(account: AccountId?, kind: FavKind, item: MediaRef): Boolean =
        favoritesIn(account, kind)?.canFavourite(item, kind) == true

    override fun favouriteIds(account: AccountId?, kind: FavKind): Flow<Set<MediaRef>> =
        favoritesIn(account, kind)?.favouriteIds(kind) ?: emptyFlow()

    override fun toggle(account: AccountId?, item: MediaRef, kind: FavKind) {
        val owner = account ?: contextAccount() ?: return
        flip(owner, item, kind)
    }

    override fun remove(account: AccountId?, item: MediaRef, kind: FavKind) {
        val owner = account ?: contextAccount() ?: return
        unfavourite(owner, item, kind)
    }
}

/** What a screen shown without the app's providers (a preview, a screenshot test) answers: no heart anywhere. The running app never uses it. */
internal object NoItemHearts : ItemHearts {
    override fun canHeart(account: AccountId?, kind: FavKind) = false
    override fun favouriteIds(account: AccountId?, kind: FavKind): Flow<Set<MediaRef>> = emptyFlow()
    override fun toggle(account: AccountId?, item: MediaRef, kind: FavKind) = Unit
    override fun remove(account: AccountId?, item: MediaRef, kind: FavKind) = Unit
}
