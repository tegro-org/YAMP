package org.tegro.yamp.presentation.likes

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.tegro.yamp.data.favourites.ItemHearts
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef

/**
 * What the providers say about the hearts of albums, artists and playlists, for screens: [kinds] are the kinds every account can
 * favourite ([only]: just these accounts), [favourites] the set a heart shows, every flip noted in [toggled] and every removal in [removed] (both applied to the set).
 */
class FakeItemHearts(
    private val kinds: Set<FavKind>,
    favourites: Set<MediaRef> = emptySet(),
    private val only: Set<AccountId>? = null
) : ItemHearts {
    val favourites = MutableStateFlow(favourites)
    val toggled = mutableListOf<Triple<AccountId?, MediaRef, FavKind>>()
    val removed = mutableListOf<Triple<AccountId?, MediaRef, FavKind>>()

    override fun canHeart(account: AccountId?, kind: FavKind) = kind in kinds && (only == null || account in only)

    override fun favouriteIds(account: AccountId?, kind: FavKind): Flow<Set<MediaRef>> =
        if (canHeart(account, kind)) favourites else emptyFlow()

    override fun toggle(account: AccountId?, item: MediaRef, kind: FavKind) {
        toggled += Triple(account, item, kind)
        favourites.value = if (item in favourites.value) favourites.value - item else favourites.value + item
    }

    override fun remove(account: AccountId?, item: MediaRef, kind: FavKind) {
        removed += Triple(account, item, kind)
        favourites.value = favourites.value - item
    }
}
