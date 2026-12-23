package org.tegro.yamp.data.likes

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.favourites.likedIdsOfAccounts
import org.tegro.yamp.data.player.AccountBrowseTree
import org.tegro.yamp.data.player.BrowseArtwork
import org.tegro.yamp.data.player.BrowseLabels
import org.tegro.yamp.data.player.BrowsePlayer
import org.tegro.yamp.data.player.DislikeQueue
import org.tegro.yamp.data.player.DislikeUndo
import org.tegro.yamp.data.player.LinkState
import org.tegro.yamp.data.player.ReactionDownloads
import org.tegro.yamp.data.player.TrackReactions
import org.tegro.yamp.data.provider.yandex.YandexPlaylists
import org.tegro.yamp.data.repository.RadioRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.provider.getOrNull

/**
 * Phase 11 step 3: an account's data is read by the account, not by "the active one". Two Yandex accounts with different
 * likes and playlists: every surface that names an account (a page, a heart, a widget's or the notification's heart, an Android
 * Auto list, the playlists' count) shows that account's own data whichever account is the active one, and a switch of the active
 * account (what a queue switch does until step 4) changes nothing of either.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AccountDataByAccountTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val f = TwoAccountsFixture("bydata")
    private val files = java.util.concurrent.CopyOnWriteArrayList<String>()

    private val accounts = listOf(
        ProviderAccount(Provider.YANDEX, f.idA, "Anna", null, false),
        ProviderAccount(Provider.YANDEX, f.idB, "Boris", null, false)
    )

    private val reactions get() = TrackReactions(
        f.library, RadioRepository(context), MutableStateFlow(LinkState.NONE),
        object : DislikeQueue {
            override fun onTrackDisliked(trackId: String, playingOnly: Boolean) = DislikeUndo(trackId)
            override fun undoDislike(undo: DislikeUndo) = Unit
        },
        object : ReactionDownloads {
            override suspend fun remove(trackId: String, by: AccountId) {
                files += "remove $trackId by ${by.value}"
            }
            override suspend fun download(trackId: String, account: AccountId) {
                files += "download $trackId for ${account.value}"
            }
        },
        { f.registry.provider(it)?.favorites },
        { f.registry.provider(it) != null },
        null,
        likedIdsOfAccounts(flowOf(accounts)) { f.registry.provider(it)?.favorites }
    )

    @Before
    fun setUp() = runBlocking {
        f.clean()
        f.synced()
        f.playlists.refresh(f.idA)
        f.playlists.refresh(f.idB)
        f.requests.clear()
        Unit
    }

    @After
    fun tearDown() = runBlocking { f.clean() }

    private fun idsOf(account: AccountId): List<String> = runBlocking {
        f.registry.provider(account)!!.library!!.likedTracks().getOrNull()!!.map { it.ref.id }
    }

    @Test
    fun aLikedPageShowsItsOwnAccountsLikes() {
        run {
            assertEquals(listOf("1"), idsOf(f.idA))
            assertEquals(listOf("2"), idsOf(f.idB))
            runBlocking {
                assertEquals(setOf("1"), f.registry.provider(f.idA)!!.favorites!!.likedIds.first().map { it.id }.toSet())
                assertEquals(setOf("2"), f.registry.provider(f.idB)!!.favorites!!.likedIds.first().map { it.id }.toSet())
            }
        }
    }

    @Test
    fun aPlaylistsPageShowsItsOwnAccountsPlaylists() {
        fun titles(account: AccountId) = runBlocking { f.registry.provider(account)!!.library!!.playlists().getOrNull()!!.map { it.title } }
        run {
            assertEquals(listOf("Anna's list"), titles(f.idA))
            assertEquals(listOf("Boris's list"), titles(f.idB))
            runBlocking {
                val playlists = YandexPlaylists(f.playlists)
                assertEquals(listOf("Anna's list"), playlists.entries(f.idA).first().map { it.playlist.title })
                assertEquals(listOf("Boris's list"), playlists.entries(f.idB).first().map { it.playlist.title })
            }
        }
    }

    @Test
    fun aHeartAndAWidgetsHeartAreTheirAccountsOwn() {
        val reactions = reactions
        run {
            // The widgets and the notification ask `heartFilled(track, the playing entry's account)`
            assertTrue(reactions.heartFilled(f.track("1"), f.idA))
            assertFalse(reactions.heartFilled(f.track("1"), f.idB))
            assertTrue(reactions.heartFilled(f.track("2"), f.idB))
            assertFalse(reactions.heartFilled(f.track("2"), f.idA))
            assertTrue(reactions.isLiked(f.track("1"), f.idA))
            assertFalse(reactions.isLiked(f.track("1"), f.idB))
        }
    }

    @Test
    fun aHeartPressedInOneAccountChangesOnlyThatAccount() {
        val reactions = reactions

        reactions.toggleLike(f.track("9"), f.idA)
        f.await("like") { f.writes().isNotEmpty() }

        assertEquals(listOf("POST /users/301/likes/tracks/add-multiple · token-a"), f.writes())
        assertEquals(setOf("9", "1"), f.library.heldLikedIds(f.idA))
        assertEquals("the other account's likes are untouched", setOf("2"), f.library.heldLikedIds(f.idB))
        assertTrue(reactions.isLiked(f.track("9"), f.idA))
        assertFalse(reactions.isLiked(f.track("9"), f.idB))
        f.await("files") { files.isNotEmpty() }
        assertEquals(listOf("download 9 for ${f.idA.value}"), files.toList())
    }

    @Test
    fun anAndroidAutoListIsItsOwnAccounts() {
        val tree = AccountBrowseTree(
            accounts = { accounts },
            providers = { f.registry.provider(it) },
            pins = { emptyList() },
            isDownloaded = { false },
            artwork = BrowseArtwork::uriFor,
            labels = BrowseLabels("Wave", "", null, "Liked", "Favourites", "Playlists", "Albums", "Folders", "Downloaded", "Play all"),
            player = object : BrowsePlayer {
                override fun play(account: AccountId, tracks: List<Track>, startId: String?) = Unit
                override fun hasWave(account: AccountId) = false
                override fun playWave(account: AccountId) = Unit
            }
        )
        fun tracksOf(kind: String, account: AccountId) = runBlocking {
            tree.children(AccountBrowseTree.node(kind, account))!!.map { it.mediaMetadata.title.toString() }
        }
        run {
            assertEquals(listOf("Liked 1"), tracksOf(AccountBrowseTree.LIKED, f.idA))
            assertEquals(listOf("Liked 2"), tracksOf(AccountBrowseTree.LIKED, f.idB))
            assertEquals(listOf("Anna's list"), tracksOf(AccountBrowseTree.PLAYLISTS, f.idA))
            assertEquals(listOf("Boris's list"), tracksOf(AccountBrowseTree.PLAYLISTS, f.idB))
        }
    }

    @Test
    fun readingEachAccountsDataAgainChangesNothingAndAsksNothing() {
        val before = listOf(idsOf(f.idA), idsOf(f.idB))
        f.requests.clear()
        assertEquals(before, listOf(idsOf(f.idA), idsOf(f.idB)))
        assertEquals(before, listOf(idsOf(f.idA), idsOf(f.idB)))
        assertTrue("nothing was asked of the service: ${f.requests}", f.requests.none { "/likes/" in it })
    }

    @Test
    fun theCatalogueIsKeptPerAccountAndOneAccountsAnswerIsNeverHandedToAnother() = runBlocking {
        assertEquals("Album of token-a", f.catalog.album("77", f.idA).title)
        assertEquals("Album of token-b", f.catalog.album("77", f.idB).title)
        assertEquals("Artist of token-a", f.catalog.artist("9", f.idA).artist?.name)
        assertEquals("Artist of token-b", f.catalog.artist("9", f.idB).artist?.name)

        // Each account's own answer is still kept: asking again costs no request
        val asked = f.requests.size
        assertEquals("Album of token-a", f.catalog.album("77", f.idA).title)
        assertEquals("Artist of token-b", f.catalog.artist("9", f.idB).artist?.name)
        assertEquals(asked, f.requests.size)
    }

    @Test
    fun resolvingAnAccountsUidTouchesNoOtherAccount() = runBlocking {
        val provisional = UserAccount(uid = "temp_1", login = "", displayName = "Yandex", token = "token-tmp")
        f.auth.allAccounts.value = f.auth.allAccounts.value + provisional
        val others = f.auth.getAllAccounts().filter { it.uid != "temp_1" }

        val uid = f.library.resolveUid(AccountId.yandex("temp_1"))

        assertEquals("303", uid)
        assertEquals("the other accounts are untouched", others, f.auth.getAllAccounts().filter { it.uid != "303" })
        assertTrue("the record carries the real uid now", f.auth.getAllAccounts().any { it.uid == "303" && it.token == "token-tmp" })
        assertTrue(f.auth.getAllAccounts().none { it.uid == "temp_1" })
        // and nothing was asked for with the first account's token
        assertTrue(f.requests.none { it.endsWith("· token-a") })
    }
}
