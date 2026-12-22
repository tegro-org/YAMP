package org.tegro.yamp.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.download.DownloadAccounts
import org.tegro.yamp.data.download.favouriteTrackLikes
import org.tegro.yamp.data.favourites.FavouriteStore
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.data.download.LikesRead
import org.tegro.yamp.data.download.LikesReader
import org.tegro.yamp.data.download.DownloadIndex
import org.tegro.yamp.data.download.IndexOfflineDownloads
import org.tegro.yamp.data.download.OfflineDownloads
import org.tegro.yamp.data.download.PlaybackGate
import org.tegro.yamp.data.download.PlaybackLine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.tegro.yamp.data.download.PlayingTracks
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.repository.AuthRepository
import javax.inject.Singleton

/** What the downloads' keep rule asks of the rest of the app: the saved likes and the signed-in accounts. */
@Module
@InstallIn(SingletonComponent::class)
object DownloadModule {
    @Provides
    @Singleton
    fun provideLikesReader(library: LibraryRepository, favourites: FavouriteStore): LikesReader = LikesReader { account ->
        if (account.provider == Provider.JELLYFIN) favourites.favouriteTrackLikes(account)
        else library.likedIdsOrNull(account)?.let { LikesRead.Ok(it) } ?: LikesRead.Unreadable
    }

    /**
     * The downloader never starts a file while playback needs the line: playing, and the playing track not whole on disk yet or
     * just opened or buffering, or the next track's file still on its way to disk (docs/downloads.md, "Not starving playback";
     * [PlaybackLine]). Read from what the controller already exposes; the controller is not touched.
     */
    @Provides
    @Singleton
    fun providePlaybackGate(controller: dagger.Lazy<PlaybackController>): PlaybackGate {
        // One for the process: the wait for a next track that never reaches the disk is counted once, across the files
        val line = PlaybackLine(android.os.SystemClock::elapsedRealtime)
        return PlaybackGate {
            val player = controller.get()
            fun busy() = line.busy(
                playing = player.isPlaying.value,
                buffering = player.isBuffering.value,
                progressMs = player.progress.value,
                playingWhole = player.bufferedProgress.value == Long.MAX_VALUE,
                next = player.nextTrack.value
            )
            while (busy()) kotlinx.coroutines.delay(GATE_POLL_MS)
        }
    }

    private const val GATE_POLL_MS = 2_000L

    /** The playing and the next track, read from what the controller exposes; the controller is not touched. */
    @Provides
    @Singleton
    fun providePlayingTracks(controller: dagger.Lazy<PlaybackController>): PlayingTracks = object : PlayingTracks {
        private fun ids(current: org.tegro.yamp.domain.media.Track?, next: org.tegro.yamp.domain.player.NextTrack): Set<String> =
            setOfNotNull(current?.ref?.id, next.trackId)

        override fun now(): Set<String> = controller.get().let { ids(it.currentTrack.value, it.nextTrack.value) }

        override val changes: kotlinx.coroutines.flow.Flow<Set<String>>
            get() = controller.get().let { c ->
                kotlinx.coroutines.flow.combine(c.currentTrack, c.nextTrack, ::ids).distinctUntilChanged()
            }
    }

    /** The account's own downloads, for its offline mix (5a-6): read from the downloads' index and the saved likes. */
    @Provides
    @Singleton
    fun provideOfflineDownloads(index: DownloadIndex, likes: LikesReader, accounts: DownloadAccounts): OfflineDownloads =
        IndexOfflineDownloads(index, likes, accounts)

    @Provides
    @Singleton
    fun provideDownloadAccounts(
        auth: AuthRepository,
        jellyfin: JellyfinAccountStore,
        context: AccountContext,
        queues: org.tegro.yamp.data.queue.QueueManager
    ): DownloadAccounts =
        object : DownloadAccounts {
            override fun yandex(): List<AccountId> = auth.getAllAccounts().map { it.accountId() }

            override fun jellyfin(): List<AccountId> = jellyfin.accounts.value.map { it.id }

            // The stored queues, read now: the manager's list may not have arrived yet when the startup backfill asks
            override suspend fun context(): AccountId? = context.currentIn(queues.stored())
        }
}
