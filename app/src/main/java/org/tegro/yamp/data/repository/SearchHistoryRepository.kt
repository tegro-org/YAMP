package org.tegro.yamp.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

internal val Context.searchHistoryStore: DataStore<Preferences> by preferencesDataStore(name = "search_history")

/**
 * The last searches, newest first, one list for the whole app (Phase 11, D116): what was typed, with no account and no ids,
 * so an account that is removed leaves nothing to clean up. Kept on the device only.
 *
 * Before Phase 11 each account had a list of its own (`history_<account key>`). The first time the list is read or changed
 * those lists are merged into the shared one, once ([mergeHistories]); the old keys are read only there, and left as they are.
 */
@Singleton
class SearchHistoryRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    val history: Flow<List<String>> = flow {
        mergeOldLists()
        emitAll(context.searchHistoryStore.data.map { prefs -> decode(prefs[SHARED]) })
    }

    suspend fun add(query: String) {
        val text = query.trim().takeIf { it.length > 1 } ?: return
        update { list -> (listOf(text) + list.filterNot { it.equals(text, ignoreCase = true) }).take(MAX) }
    }

    suspend fun remove(query: String) = update { list -> list - query }

    suspend fun clear() = update { emptyList() }

    private suspend fun update(change: (List<String>) -> List<String>) {
        mergeOldLists()
        context.searchHistoryStore.edit { prefs -> prefs[SHARED] = encode(change(decode(prefs[SHARED]))) }
    }

    /** The one-time merge of the per-account lists of an older version into the shared one (a flag in the same store says it ran). */
    private suspend fun mergeOldLists() {
        context.searchHistoryStore.edit { prefs ->
            if (prefs[MERGED] == true) return@edit
            val old = prefs.asMap().keys.map { it.name }.filter { it.startsWith(OLD_PREFIX) }.sorted()
                .map { name -> decode(prefs[stringPreferencesKey(name)]) }
            prefs[SHARED] = encode(mergeHistories(listOf(decode(prefs[SHARED])) + old))
            prefs[MERGED] = true
        }
    }

    private fun decode(raw: String?) = raw?.split(SEPARATOR)?.filter { it.isNotBlank() }.orEmpty()
    private fun encode(list: List<String>) = list.joinToString(SEPARATOR)

    private companion object {
        const val MAX = 10
        const val SEPARATOR = "\u001F" // unit separator: never typed into a search box
        const val OLD_PREFIX = "history_"
        val SHARED = stringPreferencesKey("shared_history")
        val MERGED = booleanPreferencesKey("shared_history_merged")
    }
}

/**
 * One list out of several, each newest first: the lists are read side by side, position by position (every list's newest, then
 * every list's second…), a text already taken (ignoring case) is skipped, and the first [limit] are kept. Pure.
 */
internal fun mergeHistories(lists: List<List<String>>, limit: Int = 10): List<String> {
    val merged = LinkedHashMap<String, String>()
    for (position in 0 until (lists.maxOfOrNull { it.size } ?: 0)) {
        for (list in lists) {
            val text = list.getOrNull(position) ?: continue
            merged.putIfAbsent(text.lowercase(), text)
        }
    }
    return merged.values.take(limit)
}
