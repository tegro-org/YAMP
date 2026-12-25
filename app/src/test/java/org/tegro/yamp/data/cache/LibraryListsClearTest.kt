package org.tegro.yamp.data.cache

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.UserPlaylistDto
import org.tegro.yamp.data.favourites.Wanted
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.queue.MediaRef

/** «Clear cached library lists» (R2-6): the lists go, what was liked and not yet sent does not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LibraryListsClearTest {
    private val cache = PlaylistCacheManager(ApplicationProvider.getApplicationContext(), Json { ignoreUnknownKeys = true })

    private fun track(id: String) = TrackDetailsDto(id = JsonPrimitive(id), title = id)

    @Test
    fun pendingLikesAndLikedListsOfBothAccountsStay() = runBlocking {
        val accounts = listOf("yandex-clear-1", "yandex-clear-2")
        accounts.forEachIndexed { i, account ->
            cache.clearUserCache(account)
            cache.saveLikedTracks(account, listOf(track("liked$i")))
            cache.saveLikesRevision(account, 7)
            cache.markLikesMetaCurrent(account)
            cache.saveUserPlaylists(account, listOf(UserPlaylistDto(kind = JsonPrimitive(11), title = "Mine", revision = 1)))
            cache.savePlaylistTracks(account, "11", 1, listOf(track("inside$i")))
            cache.withFavourites {
                queue(cache.accountKey(account), FavKind.TRACK, MediaRef("yandex", "track", "9$i"), Wanted.LIKE)
                replaceMirror(cache.accountKey(account), FavKind.ALBUM, listOf(MediaRef("yandex", "album", "5$i")))
            }
        }
        val pending = accounts.map { cache.withFavourites { pending(cache.accountKey(it)) }.orEmpty() }

        accounts.forEach { cache.invalidateLibraryLists(it) }

        accounts.forEachIndexed { i, account ->
            assertEquals(listOf("liked$i"), cache.loadLikedTracks(account).map { it.idString })
            assertEquals(7, cache.loadLikesRevision(account))
            assertFalse("the details are fetched again", cache.likesMetaIsCurrent(account))
            assertEquals(emptyList<UserPlaylistDto>(), cache.loadUserPlaylists(account))
            assertEquals(emptyList<TrackDetailsDto>(), cache.loadLastPlaylistTracks(account, "11"))
            assertEquals(emptyList<TrackDetailsDto>(), cache.loadPlaylistTracks(account, "11", 1))
            assertEquals(1, pending[i].size)
            assertEquals(pending[i], cache.withFavourites { pending(cache.accountKey(account)) })
            assertEquals(
                listOf(MediaRef("yandex", "album", "5$i")),
                cache.withFavourites { mirrored(cache.accountKey(account), FavKind.ALBUM) }
            )
        }
    }
}
