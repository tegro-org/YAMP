package org.tegro.yamp.data.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.tegro.yamp.data.player.fakes.FakeOfflineDownloads
import org.tegro.yamp.data.player.fakes.FakePlaybackCache
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track

/**
 * Which accounts get an offline mix row in the queue list (docs/downloads.md, "How the user gets there"): per account, only while the
 * account cannot be reached and has something offline of its own; never This device, never a Plus-blocked account.
 */
class OfflineMixAccountsTest {
    private val anna = AccountId.yandex("301")
    private val boris = AccountId.yandex("302")
    private val home = AccountId.jellyfin("srv1", "u1")
    private val sam = AccountId.jellyfin("srv2", "u9")
    private val local = AccountId.local()

    private val cache = FakePlaybackCache()
    private val downloads = FakeOfflineDownloads()
    private var signedIn = listOf(local, home, sam, anna, boris)
    private var blocked = emptySet<AccountId>()
    private var answering = setOf(anna, boris, home, sam, local)

    private fun snapshot(id: String) = TrackSnapshot("yandex:track:$id", "Track $id", "")

    private fun track(id: String): Track = OfflineMix.trackOf(snapshot(id))

    private val accounts get() = OfflineMixAccounts(
        { signedIn.filter { it != local } }, cache, downloads, { id, _ -> id.startsWith("d") }, { false }, { it in blocked }, { asked -> asked.filter { it in answering }.toSet() }
    )

    private fun rows(playing: AccountId? = null, linkDown: Boolean = false) = runBlocking { accounts.rows(playing, linkDown) }.map { it.account to it.tracks }

    @Test
    fun aRowAppearsOnlyForAnAccountThatCannotBeReachedAndHasSomethingOfflineOfItsOwn() {
        cache.put(anna.value, "1", "mp3-192", snapshot("1"))
        downloads.tracks[anna.value] = listOf(track("d1"), track("d2"))
        cache.put(home.value, "j1", "direct", snapshot("j1"))
        // boris and sam have nothing offline
        answering = setOf(home, sam, local) // the Yandex service does not answer; home's server does

        assertEquals("anna: 1 cached + 2 downloaded; boris has nothing; home is reachable", listOf(anna to 3), rows())

        answering = setOf(anna, boris, sam, local) // now the Yandex service answers and home's server is down
        assertEquals("only the Jellyfin account whose server is down", listOf(home to 1), rows())
    }

    @Test
    fun nothingIsShownWhileTheAccountsAreReachableAndThisDeviceNeverHasARow() {
        cache.put(anna.value, "1", "mp3-192", snapshot("1"))
        assertEquals(emptyList<Pair<AccountId, Int>>(), rows())

        answering = emptySet() // no connection at all: every account but This device is unreachable
        cache.put(local.value, "x", "mp3-192", snapshot("x"))
        assertEquals(listOf(anna to 1), rows())
    }

    @Test
    fun aPlusBlockedAccountIsNotUnreachableAndGetsNoRow() {
        cache.put(anna.value, "1", "mp3-192", snapshot("1"))
        cache.put(boris.value, "2", "mp3-192", snapshot("2"))
        answering = emptySet()
        blocked = setOf(anna)

        assertEquals(listOf(boris to 1), rows())
    }

    @Test
    fun thePlayingAccountsOwnLinkStateCountsToo() {
        cache.put(anna.value, "1", "mp3-192", snapshot("1"))
        cache.put(boris.value, "2", "mp3-192", snapshot("2"))

        assertEquals("the playing account's link is down although a probe got through", listOf(boris to 1), rows(playing = boris, linkDown = true))
        assertEquals(emptyList<Pair<AccountId, Int>>(), rows(playing = boris, linkDown = false))
    }

    @Test
    fun twoUsersOfOneServerHaveTheirOwnCountsAndASongHeldInTheCacheAndAsADownloadCountsOnce() {
        cache.put(home.value, "j1", "direct", snapshot("j1"))
        cache.put(anna.value, "d1", "mp3-192", snapshot("d1"))
        downloads.tracks[anna.value] = listOf(track("d1"))
        answering = emptySet()

        assertEquals(listOf(home to 1, anna to 1), rows())
    }
}
