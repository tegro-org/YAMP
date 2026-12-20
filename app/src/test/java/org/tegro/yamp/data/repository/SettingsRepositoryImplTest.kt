package org.tegro.yamp.data.repository

import android.app.Application
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.player.PlaybackCacheMigration
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.domain.repository.SettingsRepository

/** The Playback cache's sizes (docs/playback-cache.md): Off · 1 · 5 · 10 · 20 GB · Unlimited, old values mapped on read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsRepositoryImplTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val key = intPreferencesKey("stream_cache_mb")
    private val repository = SettingsRepositoryImpl(context)

    @Before
    fun clear() = runBlocking {
        context.dataStore.edit { it.clear() }
        Unit
    }

    private fun stored(value: Int) = runBlocking {
        context.dataStore.edit { it[key] = value }
        repository.streamCacheMb.first()
    }

    @Test
    fun theOptionsAreOffOneFiveTenTwentyGigabytesAndUnlimited() {
        assertEquals(listOf(0, 1024, 5120, 10240, 20480, -1), SettingsRepository.STREAM_CACHE_SIZES_MB)
        assertEquals(5120, SettingsRepository.DEFAULT_STREAM_CACHE_MB)
    }

    @Test
    fun aSizeNeverSetIsTheFiveGigabyteDefault() = runBlocking {
        assertEquals(5120, repository.streamCacheMb.first())
        assertEquals("5120", repository.allSettings.first()["stream_cache_mb"])
    }

    @Test
    fun theSizesOfOlderBuildsRoundUpOnRead() {
        assertEquals(1024, stored(250))
        assertEquals(1024, stored(500))
        assertEquals(1024, stored(1024))
        assertEquals(5120, stored(2048))
    }

    @Test
    fun theNewSizesAreReadAsTheyWereStored() {
        for (mb in listOf(0, 1024, 5120, 10240, 20480, -1)) assertEquals(mb, stored(mb))
    }

    @Test
    fun anyOtherValueIsOff() {
        for (mb in listOf(1, 100, 4096, 30000, -2, Int.MIN_VALUE)) assertEquals("$mb", 0, stored(mb))
    }

    @Test
    fun readingDoesNotRewriteTheStoredValue() = runBlocking {
        stored(2048)
        assertEquals(2048, context.dataStore.data.first()[key])
    }

    @Test
    fun unlimitedCanBeSetAndReadBack() = runBlocking {
        repository.setStreamCacheMb(-1)
        assertEquals(-1, repository.streamCacheMb.first())
        assertEquals(-1, context.dataStore.data.first()[key])
    }

    @Test
    fun aSizeThatIsNotAnOptionIsStoredAsTheOptionItMapsTo() = runBlocking {
        repository.setStreamCacheMb(500)
        assertEquals(1024, repository.streamCacheMb.first())
        repository.setStreamCacheMb(7)
        assertEquals(0, repository.streamCacheMb.first())
    }

    @Test
    fun unlimitedHasNoByteLimit() {
        assertEquals(Long.MAX_VALUE, StreamCache.bytesOf(-1))
        assertEquals(0L, StreamCache.bytesOf(0))
        assertEquals(1024L * 1024 * 1024, StreamCache.bytesOf(1024))
        assertEquals(20L * 1024 * 1024 * 1024, StreamCache.bytesOf(20480))
    }

    @Test
    fun theRoadReserveSizeIsNotASettingAnyMoreAndTheCleanupLeavesNoTraceOfIt() = runBlocking {
        val reserveSize = intPreferencesKey("road_reserve_mb")
        assertFalse("not in the defaults", "road_reserve_mb" in repository.allSettings.first())
        context.dataStore.edit { it[reserveSize] = 1024 }

        PlaybackCacheMigration.removeRoadReserve(context)

        assertNull(context.dataStore.data.first()[reserveSize])
        assertFalse("road_reserve_mb" in repository.allSettings.first())
        assertTrue(context.dataStore.data.first()[booleanPreferencesKey("playback_cache_migrated")] == true)
    }

    @Test
    fun aFoldedFavouritesGroupIsKeptPerAccountPageKindAndGroupAcrossARestart() = runBlocking {
        assertEquals(emptySet<String>(), repository.foldedGroups.first())

        repository.setGroupFolded("jellyfin:srv1:u1", "ALBUMS", "all", true)
        repository.setGroupFolded("jellyfin:srv1:u1", "ARTISTS", "favourites", true)
        repository.setGroupFolded("yandex:301", "PLAYLISTS", "all", true)

        // A restart: a new repository over the same store
        val restarted = SettingsRepositoryImpl(context)
        assertEquals(
            setOf("jellyfin:srv1:u1|ALBUMS|all", "jellyfin:srv1:u1|ARTISTS|favourites", "yandex:301|PLAYLISTS|all"),
            restarted.foldedGroups.first()
        )
        assertEquals(
            "jellyfin:srv1:u1|ALBUMS|all", SettingsRepository.groupFoldKey("jellyfin:srv1:u1", "ALBUMS", "all")
        )
    }

    @Test
    fun aGroupOpenedAgainLeavesNoTraceAndTheOthersStayFolded() = runBlocking {
        repository.setGroupFolded("jellyfin:srv1:u1", "ALBUMS", "all", true)
        repository.setGroupFolded("jellyfin:srv1:u1", "ALBUMS", "favourites", true)
        repository.setGroupFolded("jellyfin:srv1:u1", "ALBUMS", "all", false)

        assertEquals(setOf("jellyfin:srv1:u1|ALBUMS|favourites"), repository.foldedGroups.first())
        assertFalse(context.dataStore.data.first().asMap().keys.any { it.name == "fold|jellyfin:srv1:u1|ALBUMS|all" })
    }
}
