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
import org.tegro.yamp.data.favourites.heartAccountOf
import org.tegro.yamp.data.favourites.heartsTracks
import org.tegro.yamp.data.favourites.likedIdsOfAccounts
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.service
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.yandex.editErrorOf
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.queue.fitsQueueOf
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
 * Every call names its account (Phase 11, D115): a page's or row's own, and for what plays the playing entry's
 * (`PlaybackController.playingAccount`). A press with no account acts on nothing but a station's heart, which is the app's.
 * The account in context only picks the path inside: its likes are the library's published set, another account's its own.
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
    /** The Yandex account in context, whose likes are the library's published set. */
    private val contextAccount: () -> AccountId?,
    /** The favourites of the accounts that keep them in the shared queue (5b); null in a test that has none. */
    private val favouriteSyncs: FavouriteSyncs? = null,
    /** The signed-in account a non-Yandex ref belongs to (its server's / This device); none in a test that has none. */
    private val accountOfRef: (MediaRef) -> AccountId? = { null },
    /** Every signed-in account's liked ids by account key, of all providers; none in a test that has none. */
    accountLiked: Flow<Map<String, Set<String>>> = flowOf(emptyMap())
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
            override suspend fun remove(trackId: String, by: AccountId) = likedDownloads.removeUnlessLiked(trackId, by)
            override suspend fun download(trackId: String, account: AccountId) {
                // A new like joins the end of the queue when the account's switch is on (docs/downloads.md, "What runs when")
                downloadTriggers.liked(account)
            }
        },
        { registry.provider(it)?.favorites },
        { authRepository.getActiveAccount()?.accountId() },
        favouriteSyncs,
        { ref -> accountContext.accountOf(ref) },
        likedIdsOfAccounts(signedInAccounts.accounts) { registry.provider(it)?.favorites }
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
     * Every account's liked ids by account key: what the heart of a playing track shows in the notification, the car and the
     * widgets when its account is not the one in context (an offline-mix entry, Jellyfin, This device). An in-memory set, so
     * reading it between tracks costs nothing; empty until the providers have read theirs.
     */
    val likedByAccount: StateFlow<Map<String, Set<String>>> = accountLiked.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    val favoriteStationIds: StateFlow<Set<String>> = radioRepository.favoriteStationIds
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    private val _refusals = MutableSharedFlow<ProviderError>(extraBufferCapacity = 4)

    /** A like or unlike the service refused (the heart went back): the screens say why. */
    val refusals: SharedFlow<ProviderError> = _refusals.asSharedFlow()

    /** The cached likes of the account in context, for a process that starts without a screen (a widget); no network. */
    suspend fun loadCachedLikes() = libraryRepository.loadCached()

    /**
     * Whether the heart of [track] is filled for [account]: a favourite station, else a track in that account's likes — the
     * set [toggleLike] flips for it. In memory only.
     */
    fun isLiked(track: Track, account: AccountId): Boolean = when {
        track.isRadio -> isFavouriteStation(track)
        account == contextAccount() -> track.idString in likedTrackIds.value
        else -> track.ref.id in likedByAccount.value[account.value].orEmpty()
    }

    /**
     * Whether [track] playing under [account] has a heart in the notification, the lock screen, the car and the widgets: the
     * account's capability (5b, docs/favourites.md §7; a Yandex track keeps it, see [canHeartPlaying]). A station's heart is its
     * favourite, not decided here. In memory only (map lookups).
     */
    fun canHeart(track: Track, account: AccountId): Boolean =
        track.ref.service == Provider.YANDEX || hearts.canHeart(track, account)

    /** [isLiked] for a surface that may have no account (nothing plays under one): only a station's heart is filled then. */
    fun heartFilled(track: Track, account: AccountId?): Boolean =
        if (track.isRadio) isFavouriteStation(track) else account != null && isLiked(track, account)

    /** [canHeart] for a surface that may have no account: no heart for a track then. */
    fun heartOffered(track: Track, account: AccountId?): Boolean = account != null && canHeart(track, account)

    /**
     * A press of a heart on [track] under [account] (the playing entry's for what plays). A station's favourite is the
     * app's, so it needs none; a track with no account has nothing to write to.
     */
    fun pressHeart(track: Track, account: AccountId?) {
        if (track.isRadio) toggleStation(track) else account?.let { toggleLike(track, it) }
    }

    /** A press of «Не нравится», as [pressHeart]. */
    fun pressDislike(track: Track, account: AccountId?) {
        if (track.isRadio) removeStation(track) else account?.let { dislike(track, it) }
    }

    /**
     * What a heart of a page, a row or a menu that has no account of its own acts on, as before Phase 11: the context's for
     * a Yandex track, the signed-in account its ref names for any other. Goes when those surfaces name theirs (step 2, B).
     */
    fun accountOfUnnamedSurface(track: Track): AccountId? =
        heartAccountOf(MediaRef.parse(track.ref.value), null, contextAccount, accountOfRef)

    /**
     * A press of the notification's, the lock screen's or the car's custom [action] on the playing [track] under [account],
     * the playing entry's (5b, docs/favourites.md §7): the buttons the track offers decide what it does — the heart goes to
     * that account (Yandex, Jellyfin, This device), «Не нравится» only to a Yandex track. False when the track offers no such
     * button (a stale one from the previous track's shade, a guess of an app) or there is no account: nothing reaches any
     * account then. Runs [toggleLike] / [dislike], which are off the audio path.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun onSessionAction(track: Track, account: AccountId?, action: String): Boolean {
        if (account == null && !track.isRadio) return false
        val offered = SessionButtons.kindsFor(track, liked = false, canHeart = heartOffered(track, account))
        when (SessionButtons.tapOf(action, offered)) {
            SessionButtons.Tap.TOGGLE_LIKE -> pressHeart(track, account)
            SessionButtons.Tap.DISLIKE -> pressDislike(track, account)
            null -> return false
        }
        return true
    }

    /**
     * The heart: like / unlike a track in [account], favourite a station. A new like is downloaded when that account's
     * auto-download is on; an unlike removes the file unless another account likes the track (5a-5).
     */
    fun toggleLike(track: Track, account: AccountId) {
        if (track.isRadio) {
            toggleStation(track)
            return
        }
        // An account only takes its own service's tracks (D84)
        if (!track.ref.fitsQueueOf(account)) return
        if (account != contextAccount()) {
            toggleIn(track, account)
            return
        }
        val trackId = track.idString
        val like = trackId !in likedTrackIds.value
        libraryRepository.changeLike(track.toYandexTrack(), like, account) { failure ->
            if (failure != null) {
                _refusals.tryEmit(editErrorOf(failure))
                return@changeLike
            }
            followLike(trackId, like, account)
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
    private fun followLike(trackId: String, like: Boolean, account: AccountId) {
        scope.launch {
            if (like) downloads.download(trackId, account) else downloads.remove(trackId, account)
        }
    }

    private val _dislikes = MutableSharedFlow<Dislike>(extraBufferCapacity = 4)

    /** Every track dislike, from any place (screen, gesture, notification, car): the app offers Undo for it. */
    val dislikes: SharedFlow<Dislike> = _dislikes.asSharedFlow()

    /** "Не нравится" in [account]: the track leaves the wave and the next one plays; a station leaves the favourites. */
    fun dislike(track: Track, account: AccountId) {
        if (track.isRadio) {
            removeStation(track)
            return
        }
        // Yandex's alone: never written into another service's account. Its Undo goes to the same one, after any switch of queues
        if (account.provider != Provider.YANDEX || !track.ref.fitsQueueOf(account)) return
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

    private fun toggleStation(track: Track) {
        scope.launch { radioRepository.toggleFavorite(stationId(track)) }
    }

    private fun removeStation(track: Track) {
        scope.launch { radioRepository.removeFavorite(stationId(track)) }
    }

    private fun isFavouriteStation(track: Track): Boolean = stationId(track) in favoriteStationIds.value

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
    suspend fun remove(trackId: String, by: AccountId)

    /** [account] likes it: downloaded when that account's auto-download is on. */
    suspend fun download(trackId: String, account: AccountId)
}

/** A track dislike that can still be undone with [TrackReactions.undoDislike]. */
class Dislike internal constructor(
    val track: Track,
    internal val wasLiked: Boolean,
    internal val queue: DislikeUndo,
    /** Whose dislike it is: the account it was made in. */
    internal val account: AccountId
)
