package org.tegro.yamp.data.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.PlayQueue
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.jellyfin.JellyfinRefs

class QueueRoutingTest {
    private val alex = AccountId.jellyfin("srv1", "u1")
    private val sam = AccountId.jellyfin("srv1", "u2")
    private val anna = AccountId.yandex("1001")
    private val rock = AccountId.yandex("2002")
    private val device = AccountId.local()

    private fun queue(account: AccountId?, kind: QueueKind = QueueKind.STATIC, origin: String? = null) =
        PlayQueue(1L, "Q", kind, origin = origin, account = account?.value)

    private val jellyfinTrack: TrackRef = JellyfinRefs("srv1").track("j1")
    private val otherServer: TrackRef = JellyfinRefs("srv2").track("x1")
    private val yandexTrack: TrackRef = TrackRef.yandex("7")

    @Test
    fun aJellyfinRowGoesToItsRecordedUsersQueueOnly() {
        assertTrue(queueTakesRow(jellyfinTrack, alex, queue(alex)))
        assertFalse("another user of the same server", queueTakesRow(jellyfinTrack, sam, queue(alex)))
        assertFalse(queueTakesRow(jellyfinTrack, alex, queue(sam)))
    }

    @Test
    fun aRowWithNoRecordedUserLeavesAJellyfinTrackToTheServer() {
        assertTrue(queueTakesRow(jellyfinTrack, null, queue(alex)))
        assertTrue(queueTakesRow(jellyfinTrack, null, queue(sam)))
        assertFalse("another server", queueTakesRow(otherServer, null, queue(alex)))
        assertFalse(queueTakesRow(otherServer, alex, queue(alex)))
    }

    @Test
    fun aYandexRowFitsAnyOrdinaryYandexQueue() {
        assertTrue(queueTakesRow(yandexTrack, anna, queue(anna)))
        assertTrue("D57: any Yandex account's queue takes a Yandex track", queueTakesRow(yandexTrack, rock, queue(anna)))
        assertTrue("a queue of none is a Yandex one", queueTakesRow(yandexTrack, anna, queue(null)))
        assertFalse(queueTakesRow(yandexTrack, anna, queue(alex)))
        assertFalse(queueTakesRow(jellyfinTrack, alex, queue(anna)))
    }

    @Test
    fun theWaveARadioAndTheOfflineMixTakeNoRow() {
        assertFalse(queueTakesRow(yandexTrack, anna, queue(anna, QueueKind.WAVE)))
        assertFalse(queueTakesRow(yandexTrack, anna, queue(anna, QueueKind.RADIO)))
        assertFalse(queueTakesRow(yandexTrack, anna, queue(anna, origin = PlaybackController.OFFLINE_MIX_ORIGIN)))
        assertFalse(queueTakesRow(jellyfinTrack, alex, queue(alex, origin = PlaybackController.OFFLINE_MIX_ORIGIN)))
        assertTrue(queueTakesRow(yandexTrack, anna, queue(anna, origin = "LIBRARY")))
    }

    @Test
    fun aLocalFileFitsOnlyThisDevicesOrdinaryQueue() {
        val file: TrackRef = TrackRef.of("local", "SD/01.mp3")
        assertTrue(queueTakesRow(file, device, queue(device)))
        assertFalse(queueTakesRow(file, device, queue(anna)))
        assertEquals(false, queueTakesRow(yandexTrack, anna, queue(device)))
    }

    private fun song(ref: TrackRef) = Track(ref, "Song", emptyList(), album = null, durationMs = null, cover = null, explicit = false)

    @Test
    fun aQueueRowsHeartGoesToTheQueuesAccountWhenTheTrackFitsIt() {
        assertEquals(anna, queueRowAccount(song(yandexTrack), anna))
        assertEquals("D57: a Yandex track fits any Yandex account", rock, queueRowAccount(song(yandexTrack), rock))
        assertEquals(alex, queueRowAccount(song(jellyfinTrack), alex))
        assertEquals(device, queueRowAccount(song(TrackRef.of("local", "SD/01.mp3")), device))
    }

    @Test
    fun aTrackThatDoesNotFitTheAccountHasNoHeart() {
        assertNull("a Jellyfin track in a Yandex queue", queueRowAccount(song(jellyfinTrack), anna))
        assertNull("a Yandex track in a Jellyfin queue", queueRowAccount(song(yandexTrack), alex))
        assertNull("another server", queueRowAccount(song(otherServer), alex))
        assertNull("a local file in a Yandex queue", queueRowAccount(song(TrackRef.of("local", "SD/01.mp3")), anna))
        assertNull("a Jellyfin track in This device's queue", queueRowAccount(song(jellyfinTrack), device))
    }

    @Test
    fun aRadioEntryAndANullAccountHaveNoHeart() {
        val station = song(TrackRef.of(MediaRef.PROVIDER_RADIO, "radio_7"))
        for (account in listOf(anna, alex, device, null)) assertNull(queueRowAccount(station, account))
        assertNull("null never means current", queueRowAccount(song(yandexTrack), null))
        assertNull(queueRowAccount(song(jellyfinTrack), null))
    }
}
