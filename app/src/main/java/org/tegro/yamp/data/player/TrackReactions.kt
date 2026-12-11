package org.tegro.yamp.data.player

import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import android.util.Log
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn
import org.tegro.yamp.data.download.DownloadTriggers
import org.tegro.yamp.data.download.LikedDownloads
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.favourites.FavouriteSyncs
import org.tegro.yamp.data.favourites.ProviderTrackHearts
import org.tegro.yamp.data.favourites.canHeartPlaying
import org.tegro.yamp.data.favourites.heartsTracks
import org.tegro.yamp.data.favourites.likedIdsOfAccounts
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.yandex.editErrorOf
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Favorites
import org.tegro.yamp.domain.provider.can
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
    private val contextAccount: () -> AccountId?,
    /** The favourites of the accounts that keep them in the shared queue (5b); null in a test that has none. */
    private val favouriteSyncs: FavouriteSyncs? = null,
    /** The signed-in account a non-Yandex ref belongs to (its server's / This device); none in a test that has none. */
    private val accountOfRef: (MediaRef) -> AccountId? = { null },
    /** The liked ids of the accounts of other providers than Yandex (Jellyfin, This device) by account key; none in a test that has none. */
    otherLiked: Flow<Map<String, Set<String>>> = flowOf(emptyMap())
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
        authRepository: AuthRepository,
        favouriteSyncs: FavouriteSyncs,
        accountContext: AccountContext,
        signedInAccounts: SignedInAccounts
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
        { authRepository.getActiveAccount()?.accountId() },
        favouriteSyncs,
        { ref -> accountContext.accountOf(ref) },
        // Yandex tracks' likes are the library repository's (above); every other account's come from its own provider
        likedIdsOfAccounts(signedInAccounts.accounts) { id -> if (id.provider == Provider.YANDEX) null else registry.provider(id)?.favorites }
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What decides, by the track's own account's capability, whether a track has a heart (the same rule as the screens'). */
    private val hearts = ProviderTrackHearts(favoritesOf, contextAccount, accountOfRef)

    init {
        // What was liked and disliked without a connection goes out as soon as there is one, for every account
        linkState
            .onEach { if (it == LinkState.GOOD) flushPendingReactions() }
            .launchIn(scope)
        // A change another provider's account could not make says so on the same channel as a refused Yandex like
        favouriteSyncs?.refusals?.onEach { _refusals.tryEmit(it) }?.launchIn(scope)
    }

    val likedTrackIds: StateFlow<Set<String>> = libraryRepository.likedIds

    /**
     * The liked ids of the accounts of the other providers by account key (5b, step 7): what the heart of a playing Jellyfin or
     * This device track shows in the notification, the car and the widgets. An in-memory set, so reading it between tracks costs
     * nothing; empty until the providers have read theirs.
     */
    val likedByOthers: StateFlow<Map<String, Set<String>>> = otherLiked.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    val favoriteStationIds: StateFlow<Set<String>> = radioRepository.favoriteStationIds
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    private val _refusals = MutableSharedFlow<ProviderError>(extraBufferCapacity = 4)

    /** A like or unlike the service refused (the heart went back): the screens say why. */
    val refusals: SharedFlow<ProviderError> = _refusals.asSharedFlow()

    /** The cached likes of the account in context, for a process that starts without a screen (a widget); no network. */
    suspend fun loadCachedLikes() = libraryRepository.loadCached()

    /**
     * Whether the heart of [track] is filled: a favourite station, a Yandex track in the context account's likes, a track of
     * another provider in its own account's favourites. In memory only.
     */
    fun isLiked(track: Track): Boolean {
        if (track.isRadio) return stationId(track) in favoriteStationIds.value
        val other = hearts.otherAccountOf(track) ?: return track.idString in likedTrackIds.value
        return track.ref.id in likedByOthers.value[other.value].orEmpty()
    }

    /**
     * Whether the playing [track] has a heart in the notification, the lock screen, the car and the widgets: its own account's
     * capability (5b, docs/favourites.md §7; a Yandex track keeps it, see [canHeartPlaying]). A station's heart is its favourite, not
     * decided here. In memory only (map lookups).
     */
    fun canHeart(track: Track): Boolean = hearts.canHeartPlaying(track)

    /**
     * A press of the notification's, the lock screen's or the car's custom [action] on the playing [track] (5b, docs/favourites.md
     * §7): the buttons the track offers decide what it does — the heart goes to the track's own account (Yandex, Jellyfin, This
     * device), "Не нравится" only to a Yandex track. False when the track offers no such button (a stale one from the previous
     * track's shade, a guess of an app): nothing reaches any account then. Runs [toggleLike] / [dislike], which are off the audio path.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun onSessionAction(track: Track, action: String): Boolean {
        val offered = SessionButtons.kindsFor(track, liked = false, canHeart = canHeart(track))
        when (SessionButtons.tapOf(action, offered)) {
            SessionButtons.Tap.TOGGLE_LIKE -> toggleLike(track)
            SessionButtons.Tap.DISLIKE -> dislike(track)
            null -> return false
        }
        return true
    }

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
        // 5b: the heart writes to the track's own account — the one named, else the one its ref names for another provider's
        // track. A Yandex track without an account is the context's, as before; another provider's track whose account is
        // not signed in has no heart to write to.
        val ref = MediaRef.parse(track.ref.value)
        val foreign = ref != null && ref.service != Provider.YANDEX
        val own = account ?: ref?.takeIf { foreign }?.let(accountOfRef)
        if (own == null && foreign) return
        val other = own?.takeIf { it != contextAccount() }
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
        // A provider without favourites, or not for tracks (an old Jellyfin server), has nothing to write
        val favorites = favoritesOf(account)?.takeIf { it.heartsTracks() } ?: return
        scope.launch {
            val like = track.ref !in favorites.likedIds.first()
            when (val result = favorites.set(track, like)) {
                // An account whose tracks go through a sync (Jellyfin) has already said why through the syncs' refusals, once, for
                // taps and flushes alike; a Yandex account has a sync too, for its albums, artists and playlists, not for its tracks
                is Outcome.Err -> if (!syncSays(account, FavKind.TRACK)) _refusals.tryEmit(result.error)
                // This device has no downloads: a heart there is only the row in its database
                is Outcome.Ok -> if (account.provider != Provider.LOCAL) followLike(track.idString, like, account)
            }
        }
    }

    /**
     * The heart of an album, artist or playlist (5b, docs/favourites.md §7): flips [item]'s favourite in [account] (the page's or
     * the menu's own, never guessed from the context). Which way it flips is read from the account's own set at the tap, so a
     * heart that was still loading cannot flip the wrong way. The account's [Favorites] does the rest (instant state, the shared
     * offline queue, the revert of a refusal); a refusal reaches [refusals] once, from the account's sync or, for an account
     * without one, from here. A kind the account cannot favourite (the heart is hidden then, so only a stale tap gets here) says
     * so; a track goes through [toggleLike].
     */
    fun toggleFavourite(item: MediaRef, kind: FavKind, account: AccountId) = changeFavourite(item, kind, account, on = null)

    /**
     * [toggleFavourite] with the direction given by the caller, not read from the account's set: the heart of a row in a «Favourites»
     * group means "remove" (`on = false`) even when the account's mirror is not read yet (an offline start) and the set is empty. The
     * same checks, refusal rule and offline queue (the sync's last change wins).
     */
    fun setFavourite(item: MediaRef, kind: FavKind, account: AccountId, on: Boolean) = changeFavourite(item, kind, account, on)

    private fun changeFavourite(item: MediaRef, kind: FavKind, account: AccountId, on: Boolean?) {
        if (kind == FavKind.TRACK) return
        val favorites = favoritesOf(account) ?: return
        if (!favorites.can(kind)) {
            _refusals.tryEmit(ProviderError.Unsupported(kind))
            return
        }
        scope.launch {
            val result = favorites.set(item, kind, on ?: (item !in favorites.favouriteIds(kind).first()))
            // An account whose sync holds this kind (Jellyfin, Yandex) has already said why through the syncs' refusals, once
            if (result is Outcome.Err && !syncSays(account, kind)) _refusals.tryEmit(result.error)
        }
    }

    /** Whether [account]'s sync holds [kind], so that a refusal of it reaches [refusals] from the sync itself and must not be said twice. */
    private fun syncSays(account: AccountId, kind: FavKind): Boolean = favouriteSyncs?.of(account)?.let { kind in it.kinds } == true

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
            favouriteSyncs?.let {
                it.flushAll()
                // A start without a link left some mirrors unread: they are read now that there is one
                it.refreshAll(onlyUnloaded = true)
            }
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
