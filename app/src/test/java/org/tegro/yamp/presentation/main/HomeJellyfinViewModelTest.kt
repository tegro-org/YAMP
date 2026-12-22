package org.tegro.yamp.presentation.main

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tegro.yamp.R
import org.tegro.yamp.data.account.AccountOrderStore
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.folders.FolderPins
import org.tegro.yamp.data.player.PlayRequests
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.presentation.FavouritesProvider
import org.tegro.yamp.presentation.favTrack

/**
 * Home's Jellyfin groups: the favourites card's Play / Shuffle (Phase 11 B7). The last tap wins, a failed read plays nothing and says so,
 * a successfully empty list does nothing. Built the way the app builds it, over fake providers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HomeJellyfinViewModelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val jellyfinStore = JellyfinAccountStore { context.getSharedPreferences("hjvm_jellyfin", Context.MODE_PRIVATE) }
    private val signedIn = SignedInAccounts(
        FakeAuthRepository(null), jellyfinStore, AccountOrderStore { context.getSharedPreferences("hjvm_order", Context.MODE_PRIVATE) }
    )
    private val playRequests = PlayRequests()
    private val jfA = AccountId.jellyfin("srv1", "a")
    private val jfB = AccountId.jellyfin("srv1", "b")

    private class Played(val account: AccountId, val ids: List<String>, val from: String?)

    private val played = mutableListOf<Played>()
    private val messages = mutableListOf<Int>()
    private var collecting: kotlinx.coroutines.Job? = null

    @After
    fun tearDown() {
        collecting?.cancel()
    }

    private fun home(vararg providers: MusicProvider): HomeJellyfinViewModel {
        val byAccount = providers.associateBy { it.account }
        val vm = HomeJellyfinViewModel(
            jellyfinStore, FolderPins { context.getSharedPreferences("hjvm_pins", Context.MODE_PRIVATE) }, { byAccount[it] }, playRequests,
            { account, tracks, from -> played += Played(account, tracks.map { it.ref.id }, from) },
            signedIn
        )
        collecting = CoroutineScope(Dispatchers.Unconfined).launch { vm.messages.collect { messages += it } }
        return vm
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun aSlowReadOfAnEarlierTapDoesNotReplaceANewerTap() {
        val slow = CompletableDeferred<Outcome<List<Track>>>()
        val vm = home(
            FavouritesProvider(jfA, { slow.await() }),
            FavouritesProvider(jfB, { Outcome.Ok(listOf(favTrack("b1"))) })
        )

        vm.playFavourites(jfA, shuffle = false)
        vm.playFavourites(jfB, shuffle = false)
        slow.complete(Outcome.Ok(listOf(favTrack("a1"))))
        idle()

        assertEquals(listOf(jfB), played.map { it.account })
    }

    @Test
    fun anOlderReadThatIgnoresItsCancellationDoesNotPlayEither() {
        val slow = CompletableDeferred<Outcome<List<Track>>>()
        val vm = home(
            FavouritesProvider(jfA, { withContext(NonCancellable) { slow.await() } }),
            FavouritesProvider(jfB, { Outcome.Ok(listOf(favTrack("b1"))) })
        )

        vm.playFavourites(jfA, shuffle = false)
        vm.playFavourites(jfB, shuffle = true)
        slow.complete(Outcome.Ok(listOf(favTrack("a1"))))
        idle()

        assertEquals(listOf(jfB), played.map { it.account })
    }

    @Test
    fun aFailedReadPlaysNothingAndSaysSoOnce() {
        val vm = home(FavouritesProvider(jfA, { Outcome.Err(ProviderError.Network) }))

        vm.playFavourites(jfA, shuffle = false)
        idle()
        vm.playFavourites(jfA, shuffle = true)
        idle()

        assertTrue(played.isEmpty())
        assertEquals("one message per tap", listOf(R.string.library_play_failed, R.string.library_play_failed), messages)
        assertNull("a failed read is not a start", playRequests.starts.value)
    }

    @Test
    fun aSuccessfullyEmptyListDoesNothingQuietly() {
        val vm = home(FavouritesProvider(jfA, { Outcome.Ok(emptyList()) }))

        vm.playFavourites(jfA, shuffle = false)
        idle()

        assertTrue(played.isEmpty())
        assertTrue(messages.isEmpty())
        assertNull(playRequests.starts.value)
    }

    @Test
    fun aListPlaysFromTheTappedRowAndShuffleKeepsEveryTrack() {
        val vm = home(FavouritesProvider(jfA, { Outcome.Ok(listOf(favTrack("a1"), favTrack("a2"), favTrack("a3"))) }))

        vm.playFavourites(jfA, shuffle = false, from = favTrack("a2"))
        idle()
        vm.playFavourites(jfA, shuffle = true)
        idle()

        assertEquals(listOf("a1", "a2", "a3"), played[0].ids)
        assertEquals("a2", played[0].from)
        assertEquals(listOf("a1", "a2", "a3"), played[1].ids.sorted())
        assertNull(played[1].from)
        assertTrue(playRequests.starts.value != null)
    }
}
