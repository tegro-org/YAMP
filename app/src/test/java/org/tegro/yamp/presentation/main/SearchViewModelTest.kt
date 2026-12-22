package org.tegro.yamp.presentation.main

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.account.AccountOrderStore
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.network.AccountTokenInterceptor
import org.tegro.yamp.data.network.YandexClientsImpl
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.provider.ComposedSearch
import org.tegro.yamp.data.provider.Sourced
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.local.LocalAccountStore
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.repository.SearchHistoryRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.TrackRef
import java.time.Duration

/**
 * The search tab's list follows the signed-in accounts (Phase 11 B6): an account removed after a search (Settings → Accounts) takes its
 * rows off the open list, and a result that arrives for an account removed during the request never shows. Built the way the app builds
 * it, over the real [SignedInAccounts] (Yandex, Jellyfin and "This device").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SearchViewModelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    private val anna = UserAccount(uid = "301", login = "anna", displayName = "Anna", token = "token-a", hasPlus = true, plusCheckedAt = 1L)
    private val auth = FakeAuthRepository(anna)
    private val jellyfinStore = JellyfinAccountStore { context.getSharedPreferences("svm_jellyfin", Context.MODE_PRIVATE) }
    private val localStore = LocalAccountStore({ context.getSharedPreferences("svm_local", Context.MODE_PRIVATE) }, { "This device" }).apply { set(true) }
    private val signedIn = SignedInAccounts(
        auth, jellyfinStore, AccountOrderStore { context.getSharedPreferences("svm_order", Context.MODE_PRIVATE) }, localStore
    )
    private val clients = YandexClientsImpl(OkHttpClient.Builder().addInterceptor(AccountTokenInterceptor { null }).build(), json, auth, context)
    private val library = LibraryRepository(clients, auth, PlaylistCacheManager(context, json))

    private val home = JellyfinAccount(
        serverUrl = "http://10.0.2.2:8096", serverId = "srv1", serverName = "Home Media",
        userId = "u1", userName = "alex", token = "tok", serverVersion = "12.4.0", serverVersionAt = System.currentTimeMillis()
    )
    private val yandexId = anna.accountId()
    private val localId = AccountId.local()

    @After
    fun tearDown() {
        jellyfinStore.accounts.value.forEach { jellyfinStore.remove(it.id) }
        localStore.set(false)
        listOf("svm_order").forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    private fun track(id: String) = Track(TrackRef.of("test", id), "Track $id", emptyList(), null, null, null, false)

    /** One track from each of Yandex, Jellyfin and This device. */
    private fun everyAccount() = ComposedSearch(
        tracks = listOf(Sourced(track("y"), yandexId), Sourced(track("j"), home.id), Sourced(track("l"), localId)),
        showBadges = true
    )

    private fun viewModel(search: suspend (String) -> Outcome<ComposedSearch>) =
        SearchViewModel(search, SearchHistoryRepository(context), library, AccountContext(auth), signedIn)

    private fun settle(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + SETTLE_MS
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MS)
        }
        assertTrue("did not settle", done())
    }

    /** Types [text] and lets the typing pause pass: the search is now asked. */
    private fun SearchViewModel.type(text: String) {
        onQueryChange(text)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
    }

    private fun SearchViewModel.trackIds() = found.value.tracks.map { it.item.ref.id }

    @Test
    fun removingAnAccountAfterASearchDropsItsRowsAndKeepsTheOthers() {
        jellyfinStore.add(home)
        settle { signedIn.accounts.value.size == 3 }
        val vm = viewModel { Outcome.Ok(everyAccount()) }

        vm.type("query")
        settle { vm.trackIds() == listOf("y", "j", "l") }
        assertTrue(vm.found.value.showBadges)

        jellyfinStore.remove(home.id)
        settle { vm.trackIds() == listOf("y", "l") }
        assertTrue("two accounts still mix", vm.found.value.showBadges)

        localStore.set(false)
        settle { vm.trackIds() == listOf("y") }
        assertFalse("one account left", vm.found.value.showBadges)
    }

    @Test
    fun aResultForAnAccountRemovedDuringTheRequestIsDropped() {
        jellyfinStore.add(home)
        settle { signedIn.accounts.value.size == 3 }
        val answer = CompletableDeferred<Outcome<ComposedSearch>>()
        val vm = viewModel { answer.await() }

        vm.type("query")
        assertTrue("the request is in flight", vm.isSearching.value)
        jellyfinStore.remove(home.id)
        settle { signedIn.accounts.value.none { it.id == home.id } }
        // The removal reaches the view model on the main looper: let it, as it does in the app before the answer comes
        repeat(IDLES) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(POLL_MS) }

        answer.complete(Outcome.Ok(everyAccount()))
        settle { !vm.isSearching.value }
        settle { vm.trackIds().isNotEmpty() }

        assertEquals("the removed account's row never shows", listOf("y", "l"), vm.trackIds())
    }

    private companion object {
        const val SETTLE_MS = 5_000L
        const val POLL_MS = 20L
        const val IDLES = 5
    }
}
