package org.tegro.yamp.data.repository

import android.content.Context
import org.tegro.yamp.domain.account.AccountId
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.searchHistoryStore: DataStore<Preferences> by preferencesDataStore(name = "search_history")

/** The last searches of each account, newest first; kept on the device only. */
@Singleton
class SearchHistoryRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private fun key(folder: String?) = stringPreferencesKey("history_" + (folder ?: "default"))

    /** Null is the device's existing history bucket when Search has no Yandex catalogue. */
    fun history(account: AccountId?): Flow<List<String>> =
        context.searchHistoryStore.data.map { prefs -> decode(prefs[key(account?.value)]) }

    suspend fun add(account: AccountId?, query: String) {
        val text = query.trim().takeIf { it.length > 1 } ?: return
        update(account) { list -> (listOf(text) + list.filterNot { it.equals(text, ignoreCase = true) }).take(MAX) }
    }

    suspend fun remove(account: AccountId?, query: String) = update(account) { list -> list - query }

    suspend fun clear(account: AccountId?) = update(account) { emptyList() }

    private suspend fun update(account: AccountId?, change: (List<String>) -> List<String>) {
        val k = key(account?.value)
        context.searchHistoryStore.edit { prefs -> prefs[k] = encode(change(decode(prefs[k]))) }
    }

    /** Phase 2a: moves each old key's history to its new account key; a history the new key already has wins. */
    suspend fun renameKeys(oldToNew: Map<String, String>) {
        if (oldToNew.isEmpty()) return
        context.searchHistoryStore.edit { prefs ->
            oldToNew.forEach { (old, new) ->
                if (old == new) return@forEach
                val from = key(old)
                val moved = prefs[from] ?: return@forEach
                val to = key(new)
                if (prefs[to] == null) prefs[to] = moved
                prefs.remove(from)
            }
        }
    }

    private fun decode(raw: String?) = raw?.split(SEPARATOR)?.filter { it.isNotBlank() }.orEmpty()
    private fun encode(list: List<String>) = list.joinToString(SEPARATOR)

    private companion object {
        const val MAX = 10
        const val SEPARATOR = "\u001F" // unit separator: never typed into a search box
    }
}
