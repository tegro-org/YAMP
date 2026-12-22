package org.tegro.yamp.presentation.main

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.media.Track
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.provider.onlySignedIn
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.repository.SearchHistoryRepository
import org.tegro.yamp.data.provider.ComposedSearch
import org.tegro.yamp.data.provider.ProviderComposition
import org.tegro.yamp.domain.provider.Outcome
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The search tab: search as you type, recent searches, and the charts shown before a query.
 *
 * What [found] shows is what the query found, minus the rows of an account that is no longer signed in (Phase 11 B6): removing an
 * account in Settings takes its rows off the open list at once, and a result that arrives for an account removed during the request
 * never shows.
 */
@HiltViewModel
class SearchViewModel internal constructor(
    /** Searches every composed provider ([ProviderComposition.search]). */
    private val search: suspend (String) -> Outcome<ComposedSearch>,
    private val historyRepository: SearchHistoryRepository,
    private val libraryRepository: LibraryRepository,
    /** The search account of the charts: the first Yandex in the user's order (§3.3). */
    private val accountContext: org.tegro.yamp.data.account.AccountContext,
    private val signedIn: SignedInAccounts
) : ViewModel() {

    // A narrow seam instead of the composition itself, so a test can drive the search (as JellyfinLibraryViewModel does)
    @Inject
    constructor(
        composition: ProviderComposition,
        historyRepository: SearchHistoryRepository,
        libraryRepository: LibraryRepository,
        accountContext: org.tegro.yamp.data.account.AccountContext,
        signedIn: SignedInAccounts
    ) : this(composition::search, historyRepository, libraryRepository, accountContext, signedIn)

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _found = MutableStateFlow(ComposedSearch())
    /** What matches the query, each item with the account that found it (D115), the rows of removed accounts left out. */
    val found: StateFlow<ComposedSearch> = combine(_found, signedIn.accounts) { result, accounts ->
        result.onlySignedIn(accounts.map { it.id }.toSet())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, _found.value.onlySignedIn(signedIn.accounts.value.map { it.id }.toSet()))

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    val history: StateFlow<List<String>> = historyRepository.history
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val weeklyHits: StateFlow<List<Track>> = libraryRepository.weeklyHits.map { list -> list.map { it.toTrack() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, libraryRepository.weeklyHits.value.map { it.toTrack() })
    val trendTracks: StateFlow<List<Track>> = libraryRepository.trendTracks.map { list -> list.map { it.toTrack() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, libraryRepository.trendTracks.value.map { it.toTrack() })

    fun loadMoreHits() {
        accountContext.firstYandex()?.let(libraryRepository::loadMoreHits)
    }

    fun loadMoreTrends() {
        accountContext.firstYandex()?.let(libraryRepository::loadMoreTrends)
    }

    private var searchJob: Job? = null

    fun onQueryChange(query: String) {
        _query.value = query
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length > 2) {
            searchJob = viewModelScope.launch {
                try {
                    delay(300L) // typing pause
                    _isSearching.value = true
                    when (val found = search(trimmed)) {
                        is Outcome.Ok -> _found.value = found.value
                        is Outcome.Err -> Log.e("SearchViewModel", "Search error: ${found.error}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("SearchViewModel", "Search error", e)
                } finally {
                    _isSearching.value = false
                }
            }
        } else {
            _found.value = ComposedSearch()
            _isSearching.value = false
        }
    }

    /**
     * Keeps the query in the recent searches. Called when the user commits to it (the keyboard's search
     * key, or opening a result), not on every keystroke — "ра", "рад" are not searches.
     */
    fun rememberQuery() {
        val text = _query.value
        viewModelScope.launch { historyRepository.add(text) }
    }

    fun removeFromHistory(query: String) {
        viewModelScope.launch { historyRepository.remove(query) }
    }

    fun clearHistory() {
        viewModelScope.launch { historyRepository.clear() }
    }
}
