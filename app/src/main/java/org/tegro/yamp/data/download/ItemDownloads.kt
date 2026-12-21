package org.tegro.yamp.data.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.domain.queue.fitsQueueOf
import org.tegro.yamp.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** What the download of one item is doing now. */
enum class ItemPhase { RUNNING, WAITING, IDLE }

/**
 * An item the user chose (or an account's likes) with how far it is and what it is doing: what its menu, its page's header
 * button and Settings read (docs/downloads.md, "Progress").
 */
data class ItemState(
    val origin: DownloadOriginEntity,
    val total: Int,
    val done: Int,
    val pending: Int,
    val failed: Int,
    val bytes: Long,
    val phase: ItemPhase,
    /** The first run has ended (user, 2026-12-07): from then on a Cancel just stops, without asking. */
    val firstRunEnded: Boolean,
    /** Waiting behind another item that is being fetched (not for the network, not for Plus). */
    val behindOthers: Boolean = false,
    val currentTitle: String = "",
    val currentArtist: String = "",
    /** A single song the account's likes download holds too: no row of its own in Settings. */
    val likeHeld: Boolean = false
) {
    val id: Long get() = origin.id

    /** Cancel asks first: the first run has not ended and there is something to stop. */
    val cancelAsks: Boolean get() = !firstRunEnded && pending > 0

    /** Songs are being fetched or wait: the item shows «Downloading 12 of 40» and Cancel. */
    val active: Boolean get() = pending > 0

    val isLikes: Boolean get() = origin.type == Downloads.LIKES || origin.type == Downloads.FAVOURITES

    val progress: DownloadProgressInfo get() = DownloadProgressInfo(done, total, currentTitle, currentArtist)
}

/** What one item is: the origin it becomes. */
data class ItemSpec(
    val account: AccountId,
    val type: String,
    val itemRef: String,
    val title: String,
    val subtitle: String? = null,
    val coverUrl: String? = null,
    val expand: String? = null
) {
    fun hold() = DownloadHold(account.value, type, itemRef, title, expand)

    companion object {
        fun likes(account: AccountId, title: String = "") = ItemSpec(account, Downloads.likesType(account.value), "", title)
    }
}

/** Waits while playback needs the line: the downloader never starts a file then (docs/downloads.md, "Not starving playback"). */
fun interface PlaybackGate {
    suspend fun awaitClear()

    companion object {
        val Open = PlaybackGate { }
    }
}

/** How one queued file ended. */
internal enum class FileResult { DONE, FAILED, SKIPPED, PASSED, OFFLINE }

/**
 * The download queue and the items behind it (5a-6, docs/downloads.md, "Queue and Plus", "Holding and removing"). The queue is
 * the index's queued rows, first come, first served over every account and kind of item; [drain] takes them one at a time
 * (the one file at a time of [DownloadActivity.turn]), waits while playback needs the line, and passes over a row that no
 * account that wants it can fetch now (Plus) without failing it. Items are made, stopped and removed here; an item's first
 * run, its progress and its phase are read from here.
 *
 * **Stop** lets the file in progress finish and keeps it; **Remove** discards it unless another reason or another account's like
 * wants it ([TrackDownloadManager.downloadTrack]'s `stillWanted`).
 */
@Singleton
class ItemDownloads internal constructor(
    private val index: DownloadIndex,
    private val downloads: TrackDownloadManager,
    private val cleanup: DownloadCleanup,
    private val activity: DownloadActivity,
    private val accounts: DownloadAccounts,
    private val plusGate: PlusGate,
    private val resolver: DownloadResolver,
    private val registry: ProviderRegistry,
    private val jellyfinClients: JellyfinClients,
    private val expansion: ItemExpansion,
    private val settings: SettingsRepository,
    private val gate: PlaybackGate,
    private val online: () -> Boolean,
    /** Starts the worker (the scheduler's unique `download_items`): after every change that queues a row. */
    private val enqueue: suspend (userAsked: Boolean) -> Unit,
    /** Asks for a cover run (5c-2) after an item or a track is recorded: an enqueue only. */
    private val coverSync: () -> Unit = {}
) {
    @Inject
    constructor(
        index: DownloadIndex,
        downloads: TrackDownloadManager,
        cleanup: DownloadCleanup,
        activity: DownloadActivity,
        accounts: DownloadAccounts,
        plusGate: PlusGate,
        preload: TrackPreloadManager,
        registry: ProviderRegistry,
        jellyfinClients: JellyfinClients,
        expansion: ItemExpansion,
        settings: SettingsRepository,
        gate: PlaybackGate,
        scheduler: DownloadScheduler,
        covers: CoverSyncScheduler,
        @ApplicationContext context: Context
    ) : this(
        index, downloads, cleanup, activity, accounts, plusGate, preloadResolver(preload), registry, jellyfinClients, expansion,
        settings, gate, { isOnline(context) }, { userAsked -> scheduler.enqueueItems(userAsked) }, { covers.request(CoverSyncWhy.AFTER_DOWNLOAD) }
    )

    private class Current(val trackId: String, val origins: Set<Long>, val title: String, val artist: String)

    private val _current = MutableStateFlow<Current?>(null)

    /** The track being fetched now, for the progress line; null between files. */
    val currentTrackId: String? get() = _current.value?.trackId

    // --- what the items are doing ---

    /** Every item with its counts and phase, for the menus, headers and Settings. Refreshed with the rows. */
    val items: Flow<List<ItemState>> = combine(index.origins, activity.firstRunEnded, _current) { origins, ended, current ->
        val running = current != null
        origins.map { state ->
            val here = current?.origins?.contains(state.id) == true
            val phase = when {
                here -> ItemPhase.RUNNING
                state.pending > 0 -> ItemPhase.WAITING
                else -> ItemPhase.IDLE
            }
            ItemState(
                origin = state.origin, total = state.total, done = state.done, pending = state.pending, failed = state.failed,
                bytes = state.bytes, phase = phase, firstRunEnded = state.id in ended,
                behindOthers = phase == ItemPhase.WAITING && running,
                currentTitle = if (here) current?.title.orEmpty() else "", currentArtist = if (here) current?.artist.orEmpty() else "",
                likeHeld = state.likeHeld
            )
        }
    }.distinctUntilChanged()

    /** The current items, now. */
    fun itemsNow(): List<ItemState> = index.origins.value.map { state ->
        val current = _current.value
        val here = current?.origins?.contains(state.id) == true
        ItemState(
            state.origin, state.total, state.done, state.pending, state.failed, state.bytes,
            if (here) ItemPhase.RUNNING else if (state.pending > 0) ItemPhase.WAITING else ItemPhase.IDLE,
            state.id in activity.firstRunEnded.value, behindOthers = !here && state.pending > 0 && current != null,
            likeHeld = state.likeHeld
        )
    }

    // --- making, stopping and removing items ---

    /**
     * An item is downloaded (the user's tap, a switch turned on, a new like): its origin is made or updated, [tracks] join it and
     * the ones with no file yet are queued; with [replace] the members become exactly [tracks] (a complete, fresh answer: what
     * is no longer in it leaves, an implicit loss), else it only adds. [requeue] puts failed or stopped songs back in the queue.
     * Tracks already on the device count at once, and a finished item absorbs earlier single songs. The worker is started.
     * Null when a Plus-blocked account asked (refused, nothing written).
     */
    suspend fun start(
        spec: ItemSpec, tracks: List<DownloadTrack>, replace: Boolean, requeue: Boolean, userAsked: Boolean,
        generation: Long = activity.generation(spec.account), expectedId: Long? = null
    ): Long? {
        if (spec.itemRef.isNotEmpty() && MediaRef.parse(spec.itemRef)?.fitsQueueOf(spec.account) != true) return null
        if (tracks.any { TrackRef.parse(it.ref)?.fitsQueueOf(spec.account) != true }) return null
        val (originId, change) = index.startItem(spec, tracks, replace, requeue, expectedId) {
            eligible(spec.account, generation)
        } ?: return null
        change.released.takeIf { it.isNotEmpty() }?.let { cleanup.released(it) }
        endFirstRuns()
        enqueue(userAsked)
        coverSync()
        return originId
    }

    /** A song downloaded on its own. Absorbed later by an item of the account that holds it, once that has finished. */
    suspend fun startSong(account: AccountId, track: DownloadTrack): Long? =
        start(ItemSpec(account, Downloads.SONG, track.ref, track.title, track.artist.ifEmpty { null }, track.coverUrl), listOf(track), replace = true, requeue = true, userAsked = true)

    /**
     * Stop (every Cancel but «Remove all downloaded songs»; user, 2026-12-09): the file in progress finishes and stays, nothing
     * is removed, the rest of the item is not fetched now. Its first run is over. The missing songs come at the next app start or
     * pull-to-refresh ([requeue]).
     */
    suspend fun stop(originId: Long) {
        index.stop(originId, _current.value?.trackId)
        activity.markFirstRunEnded(listOf(originId))
    }

    /** The notification's Cancel: every item stops (see [stop]); nothing is removed and nothing asks. */
    suspend fun stopAll() {
        index.origins.value.filter { it.pending > 0 }.forEach { stop(it.id) }
    }

    /** Stops the likes / favourites downloads of [accounts] (all of them when null); other items go on. */
    suspend fun stopLikes(accounts: Collection<AccountId>? = null) {
        likesOf(accounts).forEach { stop(it.id) }
    }

    /**
     * Removes the item (an explicit removal, user, 2026-12-09): the tracks nothing else holds and no other account likes are
     * deleted, the file in progress is discarded. Removing a likes / favourites item also turns that account's auto-download off,
     * or the next sync would bring it back.
     */
    suspend fun remove(originId: Long): CleanupResult? {
        val origin = index.originById(originId) ?: return null
        val result = cleanup.removeOrigin(AccountId(origin.account), originId)
        activity.forgetFirstRuns(listOf(originId))
        if (origin.type == Downloads.LIKES || origin.type == Downloads.FAVOURITES) settings.setAccountAutoDownload(origin.account, false)
        return result
    }

    /**
     * «Remove all» (Settings → Storage → Downloads): every account's reasons go and every download file with them, liked ones too.
     * Auto-download of likes is switched off for every account that had a likes / favourites item, or the next sync would bring the
     * files back. Nothing is fetched afterwards: the queue is empty.
     */
    suspend fun removeAll(): CleanupResult {
        val likers = likesOf().map { it.account }.distinct()
        val ids = index.origins.value.map { it.id }
        val result = cleanup.removeAll()
        activity.forgetFirstRuns(ids)
        likers.forEach { settings.setAccountAutoDownload(it, false) }
        return result
    }

    /** The accounts whose auto-download «Remove all» would switch off: those with a likes / favourites item. */
    fun likersNow(): List<AccountId> = likesOf().map { AccountId(it.account) }.distinct()

    /** The rows of the item's members, in its order: Settings' read-only details. */
    suspend fun membersOf(originId: Long): List<StoredTrackEntity> = index.memberRows(originId)

    /** «Retry» of a failed song: it goes to the end of the queue and the worker starts. */
    suspend fun retry(originId: Long, trackId: String) {
        val account = index.originById(originId)?.account?.let(::AccountId) ?: return
        if (eligible(account) && index.requeueOne(originId, account, trackId)) enqueue(true)
    }

    /** About how many bytes removing the item frees: its downloaded members that no other item holds (other accounts' likes not counted). */
    suspend fun freedBytes(originId: Long): Long = index.exclusiveRows(originId).filter { it.state == Downloads.DONE }.sumOf { it.bytes }

    /** The likes / favourites items of [accounts] (all when null). */
    fun likesOf(accounts: Collection<AccountId>? = null): List<DownloadOriginEntity> = index.origins.value.map { it.origin }
        .filter { (it.type == Downloads.LIKES || it.type == Downloads.FAVOURITES) && (accounts == null || AccountId(it.account) in accounts) }

    /** [account]'s item for [type] / [itemRef], if it has one. */
    fun itemOf(account: AccountId, type: String, itemRef: String): ItemState? =
        itemsNow().firstOrNull { it.origin.account == account.value && it.origin.type == type && it.origin.itemRef == itemRef }

    /** The items of [account] that hold [trackId], for its track menu. */
    suspend fun holdersOf(account: AccountId, trackId: String): List<DownloadOriginEntity> = index.holdersOf(account, trackId)

    // --- the triggers (docs/downloads.md, "What runs when") ---

    /** Failed or stopped songs of every item are queued again: app start and pull-to-refresh only. */
    suspend fun requeue() {
        if (index.requeueFailed() > 0) enqueue(false)
    }

    /**
     * Every album, artist, playlist and folder download of [account] (every account when null) is read again (all-or-nothing,
     * never from a copy): new tracks are queued, tracks the service no longer lists leave the item, a playlist the service no
     * longer has goes (an implicit loss). A failed read changes nothing. [requeue] also puts failed songs back.
     */
    suspend fun refresh(account: AccountId? = null, type: String? = null, requeue: Boolean) {
        val wanted = index.origins.value.map { it.origin }.filter {
            it.type in REFRESHED && (account == null || it.account == account.value) && (type == null || it.type == type)
        }
        for (origin in wanted) {
            currentCoroutineContext().ensureActive()
            val owner = AccountId(origin.account)
            if (!eligible(owner)) continue
            refreshOrigin(origin, owner, requeue)
        }
    }

    // Whatever one item's refresh runs into must not keep the others from theirs: logged, the item stays as it is
    @Suppress("TooGenericExceptionCaught")
    private suspend fun refreshOrigin(origin: DownloadOriginEntity, owner: AccountId, requeue: Boolean) {
        val generation = activity.generation(owner)
        val ref = MediaRef.parse(origin.itemRef)?.takeIf { it.fitsQueueOf(owner) } ?: return
        try {
            val answer = expansion.expand(owner, origin.type, ref, origin.expand, fresh = true)
            if (!eligible(owner, generation)) return
            when (answer) {
                is Expansion.Failed -> Log.i(TAG, "Refresh of ${origin.type} ${origin.title} skipped: ${answer.error ?: "no answer"}")
                Expansion.Gone -> {
                    val released = index.removeOrigin(origin.id)
                    activity.forgetFirstRuns(listOf(origin.id))
                    cleanup.released(released)
                }
                is Expansion.Found -> {
                    val got = answer.value
                    start(
                        ItemSpec(owner, origin.type, origin.itemRef, got.title ?: origin.title, origin.subtitle, got.coverUrl, origin.expand),
                        got.tracks.map { it.toDownloadTrack() }, replace = got.complete, requeue = requeue, userAsked = false,
                        generation = generation, expectedId = origin.id
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Refresh of ${origin.type} ${origin.title} failed", e)
        }
    }

    // --- the queue ---

    /** Marks the first run of every item that has nothing queued any more as ended: it ends once and stays ended. */
    fun endFirstRuns() {
        val done = index.origins.value.filter { it.pending == 0 }.map { it.id }
        if (done.isNotEmpty()) activity.markFirstRunEnded(done)
    }

    /**
     * Fetches the queued files, oldest first, one at a time, until none can be fetched now. [onFile] hears of each before it
     * starts: files through so far, all the run knows of, title, artist. Rows nobody can fetch (Plus) wait and do not hold the
     * queue. Offline ends the run with the rest still queued ([DownloadOutcome.failed] > 0 then, so the worker retries).
     */
    suspend fun drain(onFile: suspend (Int, Int, String, String) -> Unit = { _, _, _, _ -> }): DownloadOutcome {
        // A cold process reads the developer option before the Plus gate is asked
        plusGate.awaitReady()
        val passed = HashSet<String>()
        val refused = HashSet<AccountId>()
        var done = 0
        var failed = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val queue = index.pendingHeld().filter { it.trackId !in passed }
                val next = queue.firstOrNull() ?: break
                gate.awaitClear()
                val result = activity.turn.withLock {
                    attempt(next, refused) { title, artist -> onFile(done + failed, done + failed + queue.size, title, artist) }
                }
                when (result) {
                    FileResult.DONE -> done++
                    FileResult.FAILED -> failed++
                    FileResult.PASSED -> passed += next.trackId
                    FileResult.SKIPPED -> Unit
                    // No connection is no failure: the row stays queued and the worker is asked to come back
                    FileResult.OFFLINE -> {
                        failed++
                        return DownloadOutcome(done, failed)
                    }
                }
                endFirstRuns()
            }
        } finally {
            _current.value = null
            downloads.setDownloadProgress(null)
            endFirstRuns()
        }
        return DownloadOutcome(done = done, failed = failed)
    }

    internal fun eligible(account: AccountId, generation: Long = activity.generation(account)): Boolean =
        accounts.contains(account) && !activity.isLeaving(account) && activity.generation(account) == generation && !plusGate.blocks(account)

    internal suspend fun eligibleHolder(id: String, account: AccountId, generation: Long): Boolean =
        account.value in index.accountsHolding(id) && eligible(account, generation)

    /** fetchAccount is a preference among real holders, never a reason to fetch on its own. */
    internal suspend fun eligibleHolders(row: StoredTrackEntity, refused: Set<AccountId>): List<AccountId> =
        index.accountsHolding(row.trackId).map(::AccountId)
            .filter { it !in refused && eligible(it) && TrackRef.parse(row.ref)?.fitsQueueOf(it) == true }
            .sortedBy { it.value != row.fetchAccount }

    /** One file, in its turn. Who wants it is asked now: an unlike, a Cancel or a removal made while it waited counts. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attempt(first: StoredTrackEntity, refused: MutableSet<AccountId>, announce: suspend (String, String) -> Unit): FileResult {
        val id = first.trackId
        val row = index.rowOf(id)?.takeIf { it.state == Downloads.PENDING } ?: return FileResult.SKIPPED
        val ordered = eligibleHolders(row, refused)
        if (ordered.isEmpty()) return FileResult.PASSED
        val origins = index.originsHolding(id).toSet()
        _current.value = Current(id, origins, row.title, row.artist)
        downloads.setDownloadProgress(DownloadProgressInfo(0, 0, row.title, row.artist))
        announce(row.title, row.artist)
        try {
            return fetchFromHolders(row, ordered, refused)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Download of $id failed", e)
            if (!online()) return FileResult.OFFLINE
            index.markFailed(id)
            return FileResult.FAILED
        } finally {
            _current.value = null
        }
    }

    private suspend fun fetchFromHolders(row: StoredTrackEntity, ordered: List<AccountId>, refused: MutableSet<AccountId>): FileResult {
        var failedAny = false
        for (account in ordered) {
            val generation = activity.generation(account)
            if (!eligibleHolder(row.trackId, account, generation)) continue
            val link = linkFor(row, account)
            if (!eligibleHolder(row.trackId, account, generation)) continue
            when (link) {
                // HTTP 451: skip this account for the run, leaving the file queued.
                DownloadLink.Refused -> refused += account
                DownloadLink.None -> failedAny = true
                is DownloadLink.Stream, is DownloadLink.Direct -> {
                    val result = fetched(row, account, generation, link)
                    if (result != FileResult.SKIPPED) return result
                }
            }
        }
        if (!failedAny) return FileResult.PASSED
        if (!online()) return FileResult.OFFLINE
        index.markFailed(row.trackId)
        return FileResult.FAILED
    }

    private suspend fun fetched(row: StoredTrackEntity, account: AccountId, generation: Long, link: DownloadLink): FileResult {
        val id = row.trackId
        val saved = when (link) {
            is DownloadLink.Stream -> downloads.downloadTrack(
                id, link.stream.url, link.stream.quality, account = account, snapshot = snapshotOf(row),
                storedKey = storedKeyOf(account, id, link.stream.quality), stillWanted = { eligibleHolder(id, account, generation) }
            )
            is DownloadLink.Direct -> downloads.downloadTrack(
                id, link.url, link.quality, headers = link.headers, http = jellyfinClients.downloads, account = account,
                cacheKey = link.cacheKey, snapshot = snapshotOf(row), storedKey = link.cacheKey, stillWanted = { eligibleHolder(id, account, generation) }
            )
            else -> false
        }
        if (!saved && !eligibleHolder(id, account, generation)) return FileResult.SKIPPED
        return finished(id, saved)
    }

    private suspend fun finished(id: String, saved: Boolean): FileResult = when {
        saved -> {
            // Removed or signed out while it was fetched: nothing holds it now, and the keep rule decides what happens to the file
            if (index.accountsHolding(id).isEmpty()) cleanup.settleTrack(id)
            FileResult.DONE
        }
        !index.hasRow(id) -> FileResult.SKIPPED
        !online() -> FileResult.OFFLINE
        else -> {
            index.markFailed(id)
            FileResult.FAILED
        }
    }

    /** How [account] fetches [row]: Yandex's resolver, Jellyfin's download stream. */
    private suspend fun linkFor(row: StoredTrackEntity, account: AccountId): DownloadLink {
        if (account.provider != Provider.JELLYFIN) return resolver.resolve(row.trackId, account)
        val ref = TrackRef.parse(row.ref) ?: return DownloadLink.None
        val stream = (registry.jellyfinStreams(account)?.downloadStream(ref) as? Outcome.Ok)?.value ?: return DownloadLink.None
        return DownloadLink.Direct(
            stream.uri, stream.quality?.let { TrackPreloadManager.StreamQuality(it.codec, it.bitrateKbps) }, stream.headers, stream.cacheKey
        )
    }

    private fun snapshotOf(row: StoredTrackEntity) = TrackSnapshot(row.ref, row.title, row.artist, row.album, row.coverUrl, row.durationMs)

    /** The key a Yandex MP3 / AAC file may later move into the cache under; never a FLAC (stored decrypted, not what was sent). */
    private fun storedKeyOf(account: AccountId, id: String, quality: TrackPreloadManager.StreamQuality?): String? =
        quality?.takeIf { !it.isLossless }?.let { StreamCache.key(account.value, id, "${it.codec}-${it.bitrateKbps}") }

    companion object {
        private const val TAG = "ItemDownloads"
        private val REFRESHED = setOf(Downloads.ALBUM, Downloads.ARTIST, Downloads.PLAYLIST, Downloads.FOLDER)

        internal fun isOnline(context: Context): Boolean = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(true)
    }
}

/** [DownloadResolver] over the links the player's resolver gives for a download. */
internal fun preloadResolver(preload: TrackPreloadManager) = DownloadResolver { trackId, account ->
    var failure: Exception? = null
    val stream = preload.resolveForDownload(trackId, account) { failure = it }
    when {
        stream != null -> DownloadLink.Stream(stream)
        failure?.let { org.tegro.yamp.data.provider.yandex.providerErrorOf(it) } is org.tegro.yamp.domain.provider.ProviderError.Unavailable -> DownloadLink.Refused
        else -> DownloadLink.None
    }
}
