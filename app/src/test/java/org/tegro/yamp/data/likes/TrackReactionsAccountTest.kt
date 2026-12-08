package org.tegro.yamp.data.likes

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.player.DislikeQueue
import org.tegro.yamp.data.player.DislikeUndo
import org.tegro.yamp.data.player.LinkState
import org.tegro.yamp.data.player.ReactionDownloads
import org.tegro.yamp.data.player.TrackReactions
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.provider.ProviderError

/**
 * docs/one-page-per-section.md rows 10–14 at [TrackReactions]: a heart names its account, the context's path is as
 * before (files included), the offline queue of every account goes out when the link is good, and the Undo of a
 * dislike goes to the account it was made in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TrackReactionsAccountTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("reactions")
    private val link = MutableStateFlow(LinkState.NONE)
    private val files = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val queueCalls = mutableListOf<String>()

    private lateinit var reactions: TrackReactions

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        f.clean()
        f.synced()
        reactions = TrackReactions(
            f.library, RadioRepository(context), link,
            object : DislikeQueue {
                override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId).also { queueCalls += "disliked $trackId" }
                override fun undoDislike(undo: DislikeUndo) {
                    queueCalls += "back ${undo.trackId}"
                }
            },
            object : ReactionDownloads {
                override suspend fun remove(trackId: String, by: AccountId?) {
                    files += "remove $trackId by ${by?.value}"
                }
                override suspend fun download(trackId: String, account: AccountId?) {
                    files += "download $trackId for ${account?.value}"
                }
            },
            { f.registry.provider(it)?.favorites },
            { f.auth.getActiveAccount()?.accountId() }
        )
    }

    @After
    fun tearDown() = runBlocking {
        Dispatchers.resetMain()
        f.clean()
    }

    private fun likedOf(account: org.tegro.yamp.domain.account.AccountId) =
        runBlocking { f.library.likedTracksOf(account).map { it.idString } }

    @Test
    fun aHeartOfTheOtherAccountChangesItsLikesOnly() {
        reactions.toggleLike(f.track("9"), f.idB)
        f.await("like") { f.writes().isNotEmpty() }
        assertEquals(listOf("9", "2"), likedOf(f.idB))
        assertEquals(listOf("POST /users/302/likes/tracks/add-multiple · token-b"), f.writes())
        assertEquals("the context's likes are untouched", setOf("1"), f.library.likedIds.value)

        reactions.toggleLike(f.track("9"), f.idB)
        f.await("unlike") { f.writes().size == 2 }
        assertEquals(listOf("2"), likedOf(f.idB))
        assertEquals("POST /users/302/likes/tracks/remove · token-b", f.writes().last())
        f.await("files") { files.size == 2 }
        assertEquals("rows 18, 19: the files follow B", listOf("download 9 for ${f.idB.value}", "remove 9 by ${f.idB.value}"), files.toList())
    }

    @Test
    fun unlikingInTheOtherAccountATrackBothLikeLeavesTheContextsLike() {
        f.liked[f.b.uid] = listOf("1", "2")
        runBlocking { f.library.syncLikes(f.idB) }
        f.requests.clear()
        reactions.toggleLike(f.track("1"), f.idB)
        f.await("unlike") { f.writes().isNotEmpty() }
        assertEquals(listOf("POST /users/302/likes/tracks/remove · token-b"), f.writes())
        assertEquals(setOf("1"), f.library.likedIds.value)
        // Whether the file stays is the downloads' decision, which knows who else likes it (LikedDownloadsTest)
        f.await("files") { files.isNotEmpty() }
        assertEquals(listOf("remove 1 by ${f.idB.value}"), files.toList())
    }

    @Test
    fun theContextsHeartWorksAsBeforeWithOrWithoutItsAccountNamed() {
        reactions.toggleLike(f.track("9"))
        f.await("like") { files.contains("download 9 for ${f.idA.value}") }
        assertEquals(setOf("9", "1"), f.library.likedIds.value)

        reactions.toggleLike(f.track("9"), f.idA)
        f.await("unlike") { files.contains("remove 9 by ${f.idA.value}") }
        assertEquals(setOf("1"), f.library.likedIds.value)
        assertEquals(
            listOf("POST /users/301/likes/tracks/add-multiple · token-a", "POST /users/301/likes/tracks/remove · token-a"),
            f.writes()
        )
        assertEquals(listOf("2"), likedOf(f.idB))
    }

    @Test
    fun aRefusalIsReportedForBothPaths() {
        val said = java.util.concurrent.CopyOnWriteArrayList<ProviderError>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.refusals.collect { said += it } }
        f.refused += f.b.token
        f.refused += f.a.token

        reactions.toggleLike(f.track("9"), f.idB)
        f.await("refusal of B") { said.size == 1 }
        reactions.toggleLike(f.track("9"))
        f.await("refusal of A") { said.size == 2 }

        assertEquals(List(2) { ProviderError.Unavailable("refused by the service") }, said.toList())
        assertEquals(listOf("2"), likedOf(f.idB))
        assertEquals(setOf("1"), f.library.likedIds.value)
        assertTrue(files.isEmpty())
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun aGoodLinkSendsEveryAccountsQueue() {
        f.offline = true
        reactions.toggleLike(f.track("9"), f.idB)
        reactions.toggleLike(f.track("8"))
        f.await("queued") {
            runBlocking { f.cache.loadPendingReactions(f.idA.value).size == 1 && f.cache.loadPendingReactions(f.idB.value).size == 1 }
        }
        f.offline = false
        f.requests.clear()

        link.value = LinkState.GOOD
        f.await("flushed") { f.writes().size == 2 }
        assertEquals(
            listOf("POST /users/301/likes/tracks/add-multiple · token-a", "POST /users/302/likes/tracks/add-multiple · token-b"),
            f.writes().sorted()
        )
    }

    @Test
    fun theUndoOfADislikeGoesToItsAccountAfterAQueueSwitch() {
        val dislikes = java.util.concurrent.CopyOnWriteArrayList<org.tegro.yamp.data.player.Dislike>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        scope.launch { reactions.dislikes.collect { dislikes += it } }

        reactions.dislike(f.track("1"))
        f.await("disliked") { f.writes().any { "/dislikes/tracks/add-multiple" in it } }

        // The user switches to a queue of B: B is the context now
        f.auth.switchAccount(f.b.uid)
        runBlocking { f.library.loadCached() }
        f.requests.clear()
        files.clear()

        reactions.undoDislike(dislikes.single())
        f.await("undone") { f.writes().size == 2 }

        assertEquals(
            listOf("POST /users/301/dislikes/tracks/remove · token-a", "POST /users/301/likes/tracks/add-multiple · token-a"),
            f.writes()
        )
        assertEquals(listOf("1"), likedOf(f.idA))
        assertEquals("B's likes are B's", setOf("2"), f.library.likedIds.value)
        f.await("files") { files.isNotEmpty() }
        assertEquals("row 18: A's liked track comes back for A", listOf("download 1 for ${f.idA.value}"), files.toList())
        assertEquals(listOf("disliked 1", "back 1"), queueCalls)
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}
