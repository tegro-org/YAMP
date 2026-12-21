package org.tegro.yamp.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.data.account.AccountOrderStore
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.likes.TwoAccountsFixture
import org.tegro.yamp.data.provider.ProviderComposition
import org.tegro.yamp.presentation.main.SearchViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SearchHistoryRepositoryTest {

    private val anna = AccountId.yandex("1")
    private val boris = AccountId.yandex("2")
    private val repository = SearchHistoryRepository(ApplicationProvider.getApplicationContext())

    @Test
    fun newestFirstWithoutRepeatsAndAtMostTen() = runBlocking {
        repository.clear(anna)
        for (q in listOf("кино", "ария", "  Кино ", "a")) repository.add(anna, q) // "a" is too short to be a search
        assertEquals(listOf("Кино", "ария"), repository.history(anna).first())

        repeat(12) { repository.add(anna, "запрос $it") }
        val list = repository.history(anna).first()
        assertEquals(10, list.size)
        assertEquals("запрос 11", list.first())

        repository.remove(anna, "запрос 11")
        assertEquals("запрос 10", repository.history(anna).first().first())
    }

    @Test
    fun submittingAfterReorderSavesToTheCapturedCatalogueButTheNextQueryUsesTheNewOrder() {
        val sample = TwoAccountsFixture("search_scope")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val order = AccountOrderStore { context.getSharedPreferences("search_scope_order", Context.MODE_PRIVATE) }
        val directory = SignedInAccounts(sample.auth, sample.jellyfin, order)
        directory.move(sample.idA.value, 0)
        runBlocking {
            repository.clear(sample.idA)
            repository.clear(sample.idB)
        }
        val vm = SearchViewModel(ProviderComposition(sample.registry, directory), repository, sample.library)
        try {
            vm.onQueryChange("Night")
            directory.move(sample.idB.value, 0)
            vm.rememberQuery()
            vm.onQueryChange("Day")
            vm.rememberQuery()
            vm.onQueryChange("")
            sample.await("second account's recent queries") {
                vm.history.value.account == sample.idB && vm.history.value.queries == listOf("Day")
            }
            directory.move(sample.idA.value, 0)
            sample.await("first account's recent queries") {
                vm.history.value.account == sample.idA && vm.history.value.queries == listOf("Night")
            }
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun removingAndClearingDoNotCrossAccountsOrTheDeviceBucket() = runBlocking {
        for (owner in listOf(anna, boris, null)) {
            repository.clear(owner)
            repository.add(owner, "кино")
        }
        repository.add(anna, "ария")
        repository.remove(anna, "кино")
        repository.clear(boris)
        assertEquals(listOf("ария"), repository.history(anna).first())
        assertEquals(emptyList<String>(), repository.history(boris).first())
        assertEquals(listOf("кино"), repository.history(null).first())
    }
}
