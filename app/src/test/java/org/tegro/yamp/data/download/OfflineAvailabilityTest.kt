package org.tegro.yamp.data.download

import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.TrackRef

/** What the «no network» banner counts as available offline: a download that plays, or a complete Playback cache copy; never another server's file. */
class OfflineAvailabilityTest {
    private val home = AccountId.jellyfin("srv1", "u1")
    private val homeToo = AccountId.jellyfin("srv1", "u2")
    private val elsewhere = AccountId.jellyfin("srv2", "u1")
    private val yandexAccount = AccountId("yandex:42")

    private fun track(ref: TrackRef) = Track(ref, "T", emptyList(), album = null, durationMs = null, cover = null, explicit = false)
    private val yandex = track(TrackRef.yandex("y1"))
    private val jellyfin = track(TrackRef.of("jellyfin@srv1", "j1"))
    private val local = track(TrackRef.of("local", "f1"))

    private var downloaded = emptySet<String>()
    private var owners = emptyMap<String, Set<String>>()
    private var silent = emptySet<String>()
    private var cached = emptySet<String>()

    /** Playback-cache copies per account (`id` to the accounts holding it); when set, [cached] is ignored. */
    private var cachedFor: Map<String, Set<AccountId>>? = null

    private fun availability(jellyfinAccount: AccountId? = home) = OfflineAvailability(
        downloaded = { it in downloaded },
        ownersOf = { owners[it].orEmpty() },
        silentCopy = { id, _ -> id in silent },
        cached = { ref, account -> cachedFor?.let { account in it[ref.id].orEmpty() } ?: (ref.id in cached) },
        accountOf = { ref -> jellyfinAccount.takeIf { ref.value.startsWith("jellyfin@") } },
        changes = emptyFlow<Unit>()
    )

    @Test
    fun neitherDownloadedNorCachedIsNotAvailable() {
        val a = availability()
        assertFalse(a.isAvailable(yandex, yandexAccount))
        assertFalse(a.isAvailable(jellyfin, yandexAccount))
    }

    @Test
    fun aDownloadedYandexTrackIsAvailable() {
        downloaded = setOf("y1")
        assertTrue(availability().isAvailable(yandex, yandexAccount))
    }

    @Test
    fun aCachedTrackIsAvailable() {
        cached = setOf("y1", "j1")
        val a = availability()
        assertTrue(a.isAvailable(yandex, yandexAccount))
        assertTrue(a.isAvailable(jellyfin, yandexAccount))
    }

    @Test
    fun aJellyfinDownloadCountsForTheServersAccountsOnly() {
        downloaded = setOf("j1")
        owners = mapOf("j1" to setOf(home.value))
        assertTrue(availability(home).isAvailable(jellyfin, yandexAccount))
        // Another user of the same server: the item is the same file
        assertTrue(availability(homeToo).isAvailable(jellyfin, yandexAccount))
        // A file saved for another server's account is another file
        owners = mapOf("j1" to setOf(elsewhere.value))
        assertFalse(availability(home).isAvailable(jellyfin, yandexAccount))
        // No account of that server is signed in
        owners = mapOf("j1" to setOf(home.value))
        assertFalse(availability(null).isAvailable(jellyfin, yandexAccount))
    }

    @Test
    fun aLosslessCopyInCompatibleSoundIsSilentAndDoesNotCount() {
        downloaded = setOf("y1")
        silent = setOf("y1")
        assertFalse(availability().isAvailable(yandex, yandexAccount))
        // ...unless a playable copy is in the cache
        cached = setOf("y1")
        assertTrue(availability().isAvailable(yandex, yandexAccount))
    }

    @Test
    fun thisDeviceIsAlwaysAvailable() {
        assertTrue(availability().isAvailable(local, yandexAccount))
    }

    @Test
    fun aJellyfinCacheCopyIsJudgedUnderThePlayingUserOfThatServer() {
        // Only Sam played it: the copy sits under Sam, while Alex is the first user on the server
        cachedFor = mapOf("j1" to setOf(homeToo))
        val a = availability(home)
        assertTrue(a.isAvailable(jellyfin, homeToo))
        assertFalse(a.isAvailable(jellyfin, home))
        // Nothing playing on that server: the first user, as before
        assertFalse(a.isAvailable(jellyfin, yandexAccount))
        assertFalse(a.isAvailable(jellyfin, null))
        assertFalse(a.isAvailable(jellyfin, elsewhere))
        cachedFor = mapOf("j1" to setOf(home))
        assertTrue(a.isAvailable(jellyfin, yandexAccount))
        assertTrue(a.isAvailable(jellyfin, elsewhere))
    }

    @Test
    fun aDownloadIsStillMatchedByServerWhoeverPlays() {
        downloaded = setOf("j1")
        owners = mapOf("j1" to setOf(home.value))
        val a = availability(home)
        assertTrue(a.isAvailable(jellyfin, home))
        assertTrue(a.isAvailable(jellyfin, homeToo))
        assertTrue(a.isAvailable(jellyfin, elsewhere))
        // Saved for another server: the playing user of this one does not change that
        owners = mapOf("j1" to setOf(elsewhere.value))
        assertFalse(a.isAvailable(jellyfin, homeToo))
    }
}
