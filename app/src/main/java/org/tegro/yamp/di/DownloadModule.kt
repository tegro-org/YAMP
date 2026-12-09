package org.tegro.yamp.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.download.DownloadAccounts
import org.tegro.yamp.data.download.LikesRead
import org.tegro.yamp.data.download.LikesReader
import org.tegro.yamp.data.download.PlaybackGate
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
    fun provideLikesReader(library: LibraryRepository): LikesReader = LikesReader { account ->
        library.likedIdsOrNull(account)?.let { LikesRead.Ok(it) } ?: LikesRead.Unreadable
    }

    /**
     * The downloader never starts a file while playback needs the line: playing, and the playing track not whole on disk yet or
     * just opened or buffering (docs/downloads.md, "Not starving playback"). Read from what the controller already exposes; the
     * controller is not touched.
     */
    @Provides
    @Singleton
    fun providePlaybackGate(controller: dagger.Lazy<PlaybackController>): PlaybackGate = PlaybackGate {
        val player = controller.get()
        fun busy() = player.isPlaying.value &&
            (player.isBuffering.value || player.progress.value < TRACK_SETTLE_MS || player.bufferedProgress.value != Long.MAX_VALUE)
        while (busy()) kotlinx.coroutines.delay(GATE_POLL_MS)
    }

    private const val TRACK_SETTLE_MS = 3_000L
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

    @Provides
    @Singleton
    fun provideDownloadAccounts(auth: AuthRepository, jellyfin: JellyfinAccountStore, context: AccountContext): DownloadAccounts =
        object : DownloadAccounts {
            override fun yandex(): List<AccountId> = auth.getAllAccounts().map { it.accountId() }

            override fun jellyfin(): List<AccountId> = jellyfin.accounts.value.map { it.id }

            override fun context(): AccountId? = context.current()
        }
}
