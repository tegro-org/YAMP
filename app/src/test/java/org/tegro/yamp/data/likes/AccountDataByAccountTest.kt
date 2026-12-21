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
            override fun onTrackDisliked(trackId: String) = DislikeUndo(trackId)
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

    /** Both accounts, each time with the other one active. */
    private fun whicheverIsActive(check: () -> Unit) {
        for (active in listOf(f.a, f.b)) {
            f.auth.switchAccount(active.uid)
            check()
        }
    }

    private fun idsOf(account: AccountId): List<String> = runBlocking {
        f.registry.provider(account)!!.library!!.likedTracks().getOrNull()!!.map { it.ref.id }
    }

    @Test
    fun aLikedPageShowsItsOwnAccountsLikesWhicheverIsActive() {
        whicheverIsActive {
            assertEquals(listOf("1"), idsOf(f.idA))
            assertEquals(listOf("2"), idsOf(f.idB))
            runBlocking {
                assertEquals(setOf("1"), f.registry.provider(f.idA)!!.favorites!!.likedIds.first().map { it.id }.toSet())
                assertEquals(setOf("2"), f.registry.provider(f.idB)!!.favorites!!.likedIds.first().map { it.id }.toSet())
            }
        }
    }

    @Test
    fun aPlaylistsPageShowsItsOwnAccountsPlaylistsWhicheverIsActive() {
        fun titles(account: AccountId) = runBlocking { f.registry.provider(account)!!.library!!.playlists().getOrNull()!!.map { it.title } }
        whicheverIsActive {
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
    fun aHeartAndAWidgetsHeartAreTheirAccountsOwnWhicheverIsActive() {
        val reactions = reactions
        whicheverIsActive {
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
    fun aHeartPressedInOneAccountChangesOnlyThatAccountWhateverIsActive() {
        val reactions = reactions
        f.auth.switchAccount(f.b.uid)

        reactions.toggleLike(f.track("9"), f.idA)
        f.await("like") { f.writes().isNotEmpty() }

        assertEquals(listOf("POST /users/301/likes/tracks/add-multiple · token-a"), f.writes())
        assertEquals(setOf("9", "1"), f.library.heldLikedIds(f.idA))
        assertEquals("the active account's likes are untouched", setOf("2"), f.library.heldLikedIds(f.idB))
        assertTrue(reactions.isLiked(f.track("9"), f.idA))
        assertFalse(reactions.isLiked(f.track("9"), f.idB))
        f.await("files") { files.isNotEmpty() }
        assertEquals(listOf("download 9 for ${f.idA.value}"), files.toList())
    }

    @Test
    fun anAndroidAutoListIsItsOwnAccountsWhicheverIsActive() {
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
        whicheverIsActive {
            assertEquals(listOf("Liked 1"), tracksOf(AccountBrowseTree.LIKED, f.idA))
            assertEquals(listOf("Liked 2"), tracksOf(AccountBrowseTree.LIKED, f.idB))
            assertEquals(listOf("Anna's list"), tracksOf(AccountBrowseTree.PLAYLISTS, f.idA))
            assertEquals(listOf("Boris's list"), tracksOf(AccountBrowseTree.PLAYLISTS, f.idB))
        }
    }

    @Test
    fun aSwitchOfTheActiveAccountChangesNoAccountsDataAndAsksNothing() {
        val before = listOf(idsOf(f.idA), idsOf(f.idB))
        f.requests.clear()
        f.auth.switchAccount(f.b.uid)
        f.auth.switchAccount(f.a.uid)
        f.auth.switchAccount(f.b.uid)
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
    fun resolvingAnAccountsUidNeverMakesItTheActiveOne() = runBlocking {
        val provisional = UserAccount(uid = "temp_1", login = "", displayName = "Yandex", token = "token-tmp")
        f.auth.allAccounts.value = f.auth.allAccounts.value + provisional
        assertEquals("the first account is the active one", f.idA, f.auth.getActiveAccount()?.let { AccountId.yandex(it.uid) })

        val uid = f.library.resolveUid(AccountId.yandex("temp_1"))

        assertEquals("303", uid)
        assertEquals("still the first account", f.a.uid, f.auth.getActiveAccount()?.uid)
        assertTrue("the record carries the real uid now", f.auth.getAllAccounts().any { it.uid == "303" && it.token == "token-tmp" })
        assertTrue(f.auth.getAllAccounts().none { it.uid == "temp_1" })
        // and nothing was asked for with the first account's token
        assertTrue(f.requests.none { it.endsWith("· token-a") })
    }
}
