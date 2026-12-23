package org.tegro.yamp.data.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tegro.yamp.data.player.SessionButtons.Kind
import org.tegro.yamp.data.player.SessionButtons.Tap
import org.tegro.yamp.domain.media.ArtistBrief
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.provider.jellyfin.JellyfinRefs

/**
 * 5b step 7 (docs/favourites.md §7, decision 2): the notification's, the lock screen's and the car's custom action offers the
 * heart for a Jellyfin or This device track when its provider can favourite tracks, never the dislike; a Yandex track keeps both.
 */
@OptIn(UnstableApi::class)
class SessionHeartTest {
    private fun track(ref: TrackRef) = Track(ref, "Song", listOf(ArtistBrief(null, "Band")), null, 200_000L, null, explicit = false)

    private val yandex = track(TrackRef.yandex("1"))
    private val jellyfin = track(JellyfinRefs("srv1").track("j1"))
    private val local = track(TrackRef.of("local", "primary/Music/a.mp3"))
    private val station = track(TrackRef.of(MediaRef.PROVIDER_RADIO, "radio_7"))
    private val unknown = track(TrackRef.of("somewhere", "x"))

    @Test
    fun aYandexTrackKeepsBothButtonsWhateverTheDefault() {
        assertEquals(listOf(Kind.DISLIKE, Kind.LIKE), SessionButtons.kindsFor(yandex, liked = false, canDislike = true))
        assertEquals(listOf(Kind.DISLIKE, Kind.UNLIKE), SessionButtons.kindsFor(yandex, liked = true, canDislike = true))
        assertEquals(listOf(Kind.DISLIKE, Kind.UNLIKE), SessionButtons.kindsFor(yandex, liked = true, canHeart = true, canDislike = true))
    }

    @Test
    fun aJellyfinOrThisDeviceTrackGetsTheDislikeAndTheHeartWhenItsProviderCanFavouriteTracks() {
        // Phase 11-a (D119): the same slots as Yandex, the thumb first (it removes the playing entry from the queue)
        for (other in listOf(jellyfin, local)) {
            assertEquals(listOf(Kind.DISLIKE, Kind.LIKE), SessionButtons.kindsFor(other, liked = false, canHeart = true, canDislike = true))
            assertEquals(listOf(Kind.DISLIKE, Kind.UNLIKE), SessionButtons.kindsFor(other, liked = true, canHeart = true, canDislike = true))
        }
    }

    @Test
    fun aTrackWhoseProviderCannotFavouriteTracksStillGetsTheDislikeAlone() {
        // A Jellyfin server older than the favourites API: no heart, but the removal from the queue is not a favourite
        for (other in listOf(jellyfin, local)) {
            assertEquals(listOf(Kind.DISLIKE), SessionButtons.kindsFor(other, liked = false, canHeart = false, canDislike = true))
            assertEquals(listOf(Kind.DISLIKE), SessionButtons.kindsFor(other, liked = true, canHeart = false, canDislike = true))
        }
    }

    @Test
    fun aTrackThatOffersNeitherGetsNothing() {
        // An account that is not signed in (a stranded queue), a ref nobody owns
        for (other in listOf(jellyfin, local, unknown)) {
            assertTrue(SessionButtons.kindsFor(other, liked = false, canHeart = false, canDislike = false).isEmpty())
            assertTrue(SessionButtons.kindsFor(other, liked = true, canHeart = false, canDislike = false).isEmpty())
        }
        // The pre-5b default for the heart, too: no capability said, no button
        assertTrue(SessionButtons.kindsFor(jellyfin, liked = false, canDislike = false).isEmpty())
        assertTrue(SessionButtons.kindsFor(local, liked = false, canDislike = false).isEmpty())
        assertTrue(SessionButtons.kindsFor(null, liked = false, canHeart = true, canDislike = true).isEmpty())
    }

    @Test
    fun aStationAlwaysHasItsFavouriteAndNothingElse() {
        assertEquals(listOf(Kind.LIKE), SessionButtons.kindsFor(station, liked = false, canHeart = false, canDislike = false))
        assertEquals(listOf(Kind.UNLIKE), SessionButtons.kindsFor(station, liked = true, canHeart = false, canDislike = false))
        assertEquals("a dislike said true is still not for a station", listOf(Kind.LIKE), SessionButtons.kindsFor(station, liked = false, canHeart = false, canDislike = true))
    }

    @Test
    fun theButtonsChangeWithTheTrackWhenTheQueueCrossesProviders() {
        // Yandex (liked) -> Jellyfin (not liked) -> This device (liked): each track brings its own set, nothing is kept
        val steps = listOf(
            Triple(yandex, true, true) to listOf(Kind.DISLIKE, Kind.UNLIKE),
            Triple(jellyfin, false, true) to listOf(Kind.DISLIKE, Kind.LIKE),
            Triple(local, true, true) to listOf(Kind.DISLIKE, Kind.UNLIKE),
            Triple(jellyfin, false, false) to listOf(Kind.DISLIKE),
            Triple(yandex, false, true) to listOf(Kind.DISLIKE, Kind.LIKE)
        )
        for ((input, expected) in steps) {
            assertEquals(expected, SessionButtons.kindsFor(input.first, input.second, input.third, canDislike = true))
        }
    }

    @Test
    fun theHeartIsOneActionAndTheOtherStateIsAnotherCommand() {
        // The liked and not-liked heart stay two commands for every provider (upstream 1.14.8), and both toggle
        assertTrue(SessionButtons.isHeart(SessionButtons.heartActionOf(Kind.LIKE)))
        assertTrue(SessionButtons.isHeart(SessionButtons.heartActionOf(Kind.UNLIKE)))
    }

    @Test
    fun aPressReachesAnAccountOnlyAsFarAsTheTrackOffersTheButton() {
        val yandexKinds = listOf(Kind.DISLIKE, Kind.LIKE)
        val heartOnly = listOf(Kind.LIKE)
        assertEquals(Tap.TOGGLE_LIKE, SessionButtons.tapOf(SessionButtons.LIKE_ACTION, yandexKinds))
        assertEquals(Tap.TOGGLE_LIKE, SessionButtons.tapOf(SessionButtons.LIKED_ACTION, listOf(Kind.UNLIKE)))
        assertEquals(Tap.DISLIKE, SessionButtons.tapOf(SessionButtons.DISLIKE_ACTION, yandexKinds))
        // A track that offers only the heart (its account is not signed in any more): the heart yes, a stale dislike no
        assertEquals(Tap.TOGGLE_LIKE, SessionButtons.tapOf(SessionButtons.LIKE_ACTION, heartOnly))
        assertNull(SessionButtons.tapOf(SessionButtons.DISLIKE_ACTION, heartOnly))
        // A track with no buttons (old server): nothing, and a guess of an app is nothing too
        assertNull(SessionButtons.tapOf(SessionButtons.LIKE_ACTION, emptyList()))
        assertNull(SessionButtons.tapOf("org.tegro.yamp.SOMETHING", yandexKinds))
    }
}
