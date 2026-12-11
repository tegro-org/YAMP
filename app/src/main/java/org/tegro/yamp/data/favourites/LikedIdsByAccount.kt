package org.tegro.yamp.data.favourites

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.provider.Favorites

/**
 * Every account's liked track ids (the ids of its own provider) by account key, for the accounts [favoritesOf] returns a
 * [Favorites] for; an account without one is left out. Live: a library page, a History row and the player's heart read their
 * own account's set (5a-5, 5b). Pure over its two inputs; unit-tested.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun likedIdsOfAccounts(
    accounts: Flow<List<ProviderAccount>>,
    favoritesOf: (AccountId) -> Favorites?
): Flow<Map<String, Set<String>>> = accounts
    .map { list -> list.map { it.id } }
    .distinctUntilChanged()
    .flatMapLatest { ids ->
        val liked = ids.mapNotNull { id ->
            favoritesOf(id)?.likedIds?.map { refs -> id.value to refs.mapTo(HashSet()) { it.id } as Set<String> }
        }
        if (liked.isEmpty()) flowOf(emptyMap()) else combine(liked) { it.toMap() }
    }
    .flowOn(Dispatchers.Default)
