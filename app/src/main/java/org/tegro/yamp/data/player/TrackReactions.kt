package org.tegro.yamp.data.player

import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import android.util.Log
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.download.LikedDownloads
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.yandex.editErrorOf
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.tegro.yamp.data.provider.yandex.toYandexTrack
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.repository.RadioRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Like and dislike, the same from every place that offers them: the app's screens and the player in
 * the notification shade, on the lock screen and in the car. For a station the heart is "favourite".
 * Process-wide, so the notification's buttons work while no screen of the app is open.
 *
 * A call may name its account (5a-5): the page's or the History row's. Without one, or with the account in context,
 * it is the context's path as before — the player-like surfaces, whose track is the active queue's.
 */
@Singleton
class TrackReactions internal constructor(
    private val libraryRepository: LibraryRepository,
    private val radioRepository: RadioRepository,
    linkState: Flow<LinkState>,
    private val queue: DislikeQueue,
    private val downloads: ReactionDownloads,
    /** The account's favourites; null for an account that is not signed in or has none. */
    private val favoritesOf: (AccountId) -> Favorites?,
    /** The Yandex account in context: what a call without an account is for. */
    private val contextAccount: () -> AccountId?
) {
    // Narrow seams instead of the player and the download manager, so a test can build it
    @Inject
    constructor(
        libraryRepository: LibraryRepository,
        radioRepository: RadioRepository,
        playbackController: PlaybackController,
        likedDownloads: LikedDownloads,
        downloadTriggers: DownloadTriggers,
        registry: ProviderRegistry,
        authRepository: AuthRepository
    ) : this(
        libraryRepository, radioRepository, playbackController.linkState,
        object : DislikeQueue {
            override fun onTrackDisliked(trackId: String) = playbackController.onTrackDisliked(trackId)
            override fun undoDislike(undo: DislikeUndo) {
                playbackController.undoDislike(undo)
            }
        },
        object : ReactionDownloads {
            override suspend fun remove(trackId: String, by: AccountId?) = likedDownloads.removeUnlessLiked(trackId, by)
            override suspend fun download(trackId: String, account: AccountId?) {
                // A new like joins the end of the queue when the account's switch is on (docs/downloads.md, "What runs when")
                (account ?: authRepository.getActiveAccount()?.accountId())?.let(downloadTriggers::liked)
            }
        },
        { registry.provider(it)?.favorites },
        { authRepository.getActiveAccount()?.accountId() }
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        // What was liked and disliked without a connection goes out as soon as there is one, for every account
        linkState
            .onEach { if (it == LinkState.GOOD) flushPendingReactions() }
            .launchIn(scope)
    }

    val likedTrackIds: StateFlow<Set<String>> = libraryRepository.likedIds
    val favoriteStationIds: StateFlow<Set<String>> = radioRepository.favoriteStationIds
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    private val _refusals = MutableSharedFlow<ProviderError>(extraBufferCapacity = 4)

    /** A like or unlike the service refused (the heart went back): the screens say why. */
    val refusals: SharedFlow<ProviderError> = _refusals.asSharedFlow()

    /** The cached likes of the account in context, for a process that starts without a screen (a widget); no network. */
    suspend fun loadCachedLikes() = libraryRepository.loadCached()

    /** Whether the heart of [track] is filled: a liked track, or a favourite station. */
    fun isLiked(track: Track): Boolean =
        if (track.isRadio) stationId(track) in favoriteStationIds.value else track.idString in likedTrackIds.value

    /**
     * The heart: like / unlike a track in [account] (null: the context's), favourite a station. A new like is
     * downloaded when that account's auto-download is on; an unlike removes the file unless another account likes
     * the track (5a-5).
     */
    fun toggleLike(track: Track, account: AccountId? = null) {
        if (track.isRadio) {
            scope.launch { radioRepository.toggleFavorite(stationId(track)) }
            return
        }
        val other = account?.takeIf { it != contextAccount() }
        if (other != null) {
            toggleIn(track, other)
            return
        }
        val trackId = track.idString
        val like = trackId !in likedTrackIds.value
        val by = contextAccount()
        libraryRepository.changeLike(track.toYandexTrack(), like) { failure ->
            if (failure != null) {
                _refusals.tryEmit(editErrorOf(failure))
                return@changeLike
            }
            followLike(trackId, like, by)
        }
    }

    private fun toggleIn(track: Track, account: AccountId) {
        val favorites = favoritesOf(account) ?: return
        scope.launch {
            val like = track.ref !in favorites.likedIds.first()
            when (val result = favorites.set(track, like)) {
                is Outcome.Err -> _refusals.tryEmit(result.error)
                is Outcome.Ok -> followLike(track.idString, like, account)
            }
        }
    }

    /** The files after a like or unlike that stands. */
    private fun followLike(trackId: String, like: Boolean, account: AccountId?) {
        scope.launch {
            if (like) downloads.download(trackId, account) else downloads.remove(trackId, account)
        }
    }

    private val _dislikes = MutableSharedFlow<Dislike>(extraBufferCapacity = 4)

    /** Every track dislike, from any place (screen, gesture, notification, car): the app offers Undo for it. */
    val dislikes: SharedFlow<Dislike> = _dislikes.asSharedFlow()

    /** "Не нравится": the track leaves the wave and the next one plays; a station leaves the favourites. */
    fun dislike(track: Track) {
        if (track.isRadio) {
            scope.launch { radioRepository.removeFavorite(stationId(track)) }
            return
        }
        // The account it is made in: its Undo goes there even after a switch of queues
        val account = contextAccount()
        val wasLiked = libraryRepository.dislike(track.toYandexTrack(), account)
        val undo = queue.onTrackDisliked(track.idString)
        scope.launch { downloads.remove(track.idString, account) }
        _dislikes.tryEmit(Dislike(track, wasLiked, undo, account))
    }

    /**
     * Undo of [dislike]: the track leaves the dislikes (liked again if it was), comes back to its place in the
     * queue and, if it was playing, plays on from where it was. A liked track is downloaded again when
     * its account's auto-download is on.
     */
    fun undoDislike(dislike: Dislike) {
        libraryRepository.undoDislike(dislike.track.toYandexTrack(), dislike.wasLiked, dislike.account)
        queue.undoDislike(dislike.queue)
        if (dislike.wasLiked) {
            scope.launch { downloads.download(dislike.track.idString, dislike.account) }
        }
    }

    private suspend fun flushPendingReactions() {
        try {
            withContext(Dispatchers.IO) { libraryRepository.flushAllPendingReactions() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Saved reactions stay for the next time", e)
        }
    }

    private fun stationId(track: Track) = track.idString.removePrefix("radio_")

    private companion object {
        const val TAG = "TrackReactions"
    }
}

/** What a dislike does to the queue (the player's part of it). */
internal interface DislikeQueue {
    fun onTrackDisliked(trackId: String): DislikeUndo
    fun undoDislike(undo: DislikeUndo)
}

/** What a like does to the files on the device. */
internal interface ReactionDownloads {
    /** [by] no longer likes it: the file goes unless another account likes the track. */
    suspend fun remove(trackId: String, by: AccountId?)

    /** [account] likes it: downloaded when that account's auto-download is on. */
    suspend fun download(trackId: String, account: AccountId?)
}

/** A track dislike that can still be undone with [TrackReactions.undoDislike]. */
class Dislike internal constructor(
    val track: Track,
    internal val wasLiked: Boolean,
    internal val queue: DislikeUndo,
    /** Whose dislike it is (the account in context when it was made). */
    internal val account: AccountId?
)
