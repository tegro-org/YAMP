package org.tegro.yamp.data.repository

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The shared search history (Phase 11, D116): one list for the app, and the one-time merge of the per-account lists of 0.11.0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SearchHistoryRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repository = SearchHistoryRepository(context)

    private val separator = "\u001F"

    /** The store as 0.11.0 left it: nothing but each account's list under its own key, and no sign of the merge. */
    private suspend fun seedOldLists(vararg lists: Pair<String, List<String>>) {
        context.searchHistoryStore.edit { prefs ->
            prefs.clear()
            lists.forEach { (account, texts) -> prefs[stringPreferencesKey("history_$account")] = texts.joinToString(separator) }
        }
    }

    @Test
    fun newestFirstWithoutRepeatsAndAtMostTen() = runBlocking {
        seedOldLists()
        repository.clear()
        for (q in listOf("кино", "ария", "  Кино ", "a")) repository.add(q) // "a" is too short to be a search
        assertEquals(listOf("Кино", "ария"), repository.history.first())

        repeat(12) { repository.add("запрос $it") }
        val list = repository.history.first()
        assertEquals(10, list.size)
        assertEquals("запрос 11", list.first())

        repository.remove("запрос 11")
        assertEquals("запрос 10", repository.history.first().first())
    }

    @Test
    fun theListsOfTheAccountsAreMergedOnceByPositionWithoutRepeats() = runBlocking {
        seedOldLists(
            "yandex:1" to listOf("кино", "ария", "рок"),
            "yandex:2" to listOf("Кино", "джаз"),
            "jellyfin:srv:alex" to listOf("блюз")
        )

        // Every list's newest first (the lists in the order of their keys), then every list's second…; "Кино" is "кино" again
        assertEquals(listOf("блюз", "кино", "ария", "джаз", "рок"), repository.history.first())

        // It is the one list now: a new search goes on top of it, whatever account was used
        repository.add("поп")
        assertEquals(listOf("поп", "блюз", "кино", "ария", "джаз", "рок"), repository.history.first())
    }

    @Test
    fun theMergeRunsOnceAndTheOldKeysAreNotReadAgain() = runBlocking {
        seedOldLists("yandex:1" to listOf("кино"))
        assertEquals(listOf("кино"), repository.history.first())

        // A list written under an old key afterwards (a downgrade, then an upgrade) is not merged a second time
        context.searchHistoryStore.edit { it[stringPreferencesKey("history_yandex:2")] = "ария" }
        assertEquals(listOf("кино"), SearchHistoryRepository(context).history.first())
    }

    @Test
    fun theMergeKeepsTenAndDropsTheRest() = runBlocking {
        seedOldLists(
            "yandex:1" to List(8) { "a$it" },
            "yandex:2" to List(8) { "b$it" }
        )
        assertEquals(listOf("a0", "b0", "a1", "b1", "a2", "b2", "a3", "b3", "a4", "b4"), repository.history.first())
    }

    @Test
    fun mergingByPositionPutsEveryListsNewestFirst() {
        assertEquals(listOf("x", "p", "y", "z", "q"), mergeHistories(listOf(listOf("x", "y", "z"), listOf("p", "X", "q"))))
        assertEquals(emptyList<String>(), mergeHistories(emptyList()))
        assertEquals(listOf("a"), mergeHistories(listOf(listOf("a"), emptyList())))
    }
}
