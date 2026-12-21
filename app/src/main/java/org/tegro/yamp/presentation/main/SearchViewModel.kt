package org.tegro.yamp.presentation.main

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import kotlinx.coroutines.flow.map
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.repository.SearchHistoryRepository
import org.tegro.yamp.data.provider.ComposedSearch
import org.tegro.yamp.data.provider.ProviderComposition
import org.tegro.yamp.domain.provider.Outcome
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SearchCharts(val account: AccountId, val weeklyHits: List<Track>, val trendTracks: List<Track>)

data class RecentSearches(val account: AccountId?, val queries: List<String>)

/** The search tab: search as you type, recent searches, and the charts shown before a query. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val composition: ProviderComposition,
    private val historyRepository: SearchHistoryRepository,
    private val libraryRepository: LibraryRepository
) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _found = MutableStateFlow(ComposedSearch())
    val found: StateFlow<ComposedSearch> = _found.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val discoveryOwner = composition.accounts.map { accounts ->
        accounts.firstOrNull { it.provider == Provider.YANDEX }?.id
    }.distinctUntilChanged()

    val history = discoveryOwner.flatMapLatest { account ->
        historyRepository.history(account).map { RecentSearches(account, it) }
            .onStart { emit(RecentSearches(account, emptyList())) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RecentSearches(null, emptyList()))

    val charts: StateFlow<SearchCharts?> = discoveryOwner.flatMapLatest { account ->
        if (account == null) return@flatMapLatest flowOf(null)
        combine(libraryRepository.weeklyHits(account), libraryRepository.trendTracks(account)) { hits, trends ->
            SearchCharts(account, hits.map { it.toTrack() }, trends.map { it.toTrack() })
        }.onStart { emit(SearchCharts(account, emptyList(), emptyList())) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun loadMoreHits(account: AccountId) = libraryRepository.loadMoreHits(account)
    fun loadMoreTrends(account: AccountId) = libraryRepository.loadMoreTrends(account)

    private var searchJob: Job? = null
    private var submittedPlan: ProviderComposition.Plan? = null

    init {
        viewModelScope.launch {
            composition.accounts.collect {
                submittedPlan?.let { plan -> _found.value = _found.value.retaining(composition.validAccounts(plan)) }
            }
        }
        viewModelScope.launch {
            discoveryOwner.collectLatest { account -> if (account != null) libraryRepository.refreshCharts(account) }
        }
    }

    fun onQueryChange(query: String) {
        _query.value = query
        searchJob?.cancel()
        _found.value = ComposedSearch()
        val trimmed = query.trim()
        val plan = if (trimmed.length > 1) composition.plan() else null
        submittedPlan = plan
        if (trimmed.length > 2 && plan != null) {
            _isSearching.value = true
            searchJob = viewModelScope.launch {
                try {
                    delay(300L) // typing pause
                    val found = composition.search(trimmed, plan)
                    ensureActive()
                    when (found) {
                        is Outcome.Ok -> {
                            _found.value = found.value
                        }
                        is Outcome.Err -> Log.e("SearchViewModel", "Search error: ${found.error}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("SearchViewModel", "Search error", e)
                } finally {
                    if (submittedPlan === plan) _isSearching.value = false
                }
            }
        } else {
            _isSearching.value = false
        }
    }

    /**
     * Keeps the query in the recent searches. Called when the user commits to it (the keyboard's search
     * key, or opening a result), not on every keystroke — "ра", "рад" are not searches.
     */
    fun rememberQuery() {
        val text = _query.value
        val plan = submittedPlan ?: return
        viewModelScope.launch { historyRepository.add(plan.yandex, text) }
    }

    fun removeFromHistory(account: AccountId?, query: String) {
        viewModelScope.launch { historyRepository.remove(account, query) }
    }

    fun clearHistory(account: AccountId?) {
        viewModelScope.launch { historyRepository.clear(account) }
    }
}
