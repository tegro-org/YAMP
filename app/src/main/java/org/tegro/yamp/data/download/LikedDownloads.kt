package org.tegro.yamp.data.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.player.OfflineMix
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.jellyfin.JellyfinClients
import org.tegro.yamp.data.provider.jellyfin.JellyfinOnDevice
import org.tegro.yamp.data.provider.yandex.providerErrorOf
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.data.provider.yandex.network.StreamVariants
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** What one download work was asked to do. */
data class DownloadRequest(
    /** Only this account's likes / favourites; null: every account's. */
    val account: AccountId? = null,
    /** Not the user's button (app start, a likes sync, a new like, a switch): only accounts with auto-download on. */
    val auto: Boolean = false,
    /** Re-download saved tracks the server now offers in a better quality. */
    val upgrade: Boolean = false,
    /** One liked track of [account] (a new like); null account: the context's. */
    val trackId: String? = null,
    /** The run's number, against which an account's "Cancel" is read ([DownloadActivity]). */
    val sequence: Long = 0L
)

/** What a Yandex account answers about a file to keep. */
internal sealed interface DownloadLink {
    data class Stream(val stream: TrackPreloadManager.ResolvedStream) : DownloadLink

    /** The service refuses the account itself (HTTP 451, no Plus): nothing more is asked of it in this run. */
    data object Refused : DownloadLink

    /** No stream for this track, or the request failed. */
    data object None : DownloadLink
}

internal fun interface DownloadResolver {
    suspend fun resolve(trackId: String, account: AccountId): DownloadLink
}

/**
 * The liked tracks (Jellyfin: favourites) of every account on the device (5a-5, docs/one-page-per-section.md rows
 * 15–20). A Yandex file is one per track id, whichever accounts like it: one job per file, fetched through the first of
 * them that can, and kept while at least one signed-in account likes it. One file is fetched at a time.
 */
@Singleton
class LikedDownloads internal constructor(
    private val library: LibraryRepository,
    private val auth: AuthRepository,
    private val context: AccountContext,
    private val downloads: TrackDownloadManager,
    private val resolver: DownloadResolver,
    private val soundMode: SoundMode,
    private val registry: ProviderRegistry,
    private val jellyfinClients: JellyfinClients,
    private val settings: SettingsRepository,
    private val plusGate: PlusGate,
    private val activity: DownloadActivity,
    private val index: DownloadIndex,
    private val cleanup: DownloadCleanup
) {
    @Inject
    constructor(
        library: LibraryRepository,
        auth: AuthRepository,
        context: AccountContext,
        downloads: TrackDownloadManager,
        preload: TrackPreloadManager,
        soundMode: SoundMode,
        registry: ProviderRegistry,
        jellyfinClients: JellyfinClients,
        settings: SettingsRepository,
        plusGate: PlusGate,
        activity: DownloadActivity,
        index: DownloadIndex,
        cleanup: DownloadCleanup
    ) : this(
        library, auth, context, downloads, preloadResolver(preload), soundMode, registry, jellyfinClients, settings,
        plusGate, activity, index, cleanup
    )

    private enum class Result { DONE, FAILED, SKIPPED }

    /** One file to fetch, and the accounts that want it, in the order they are tried. */
    private class Job(
        val title: String,
        val artist: String,
        val accounts: List<AccountId>,
        val run: suspend (List<AccountId>) -> Result
    )

    /** A liked file and the accounts that like it. */
    private class Wanted(val track: DownloadTrack, val artist: String, val accounts: MutableSet<AccountId> = LinkedHashSet())

    /** Runs [request]; [onFile] hears of each file before it is fetched: done so far, all of them, its title. */
    suspend fun run(request: DownloadRequest, onFile: suspend (Int, Int, String) -> Unit = { _, _, _ -> }): DownloadOutcome {
        // A cold process reads the developer option before the Plus gate is asked
        plusGate.awaitReady()
        // Accounts the service turned out to refuse while this ran
        val refused = mutableSetOf<AccountId>()
        val yandex = yandexJobs(request, refused)
        // The Jellyfin favourites join a whole run (gap b); a single track and the upgrade are Yandex's
        val jobs = yandex + if (request.trackId == null && !request.upgrade) jellyfinJobs(request) else emptyList()
        if (jobs.isEmpty()) return DownloadOutcome(done = 0, failed = 0)
        return drain(request, jobs, refused, onFile)
    }

    private suspend fun drain(
        request: DownloadRequest,
        jobs: List<Job>,
        refused: Set<AccountId>,
        onFile: suspend (Int, Int, String) -> Unit
    ): DownloadOutcome {
        val shown = request.trackId == null
        val totals = jobs.flatMap { it.accounts }.groupingBy { it }.eachCount()
        val through = mutableMapOf<AccountId, Int>()
        fun wanted(job: Job) = job.accounts.filter { it !in refused && !activity.isCancelled(it, request.sequence) && !activity.isLeaving(it) }
        val tally = Tally()
        try {
            for (job in jobs) {
                currentCoroutineContext().ensureActive()
                val live = wanted(job)
                if (shown && live.isNotEmpty()) {
                    announce(request, job, tally.done + tally.failed, jobs.size - tally.skipped, shares(totals, through, refused, live, job), onFile)
                }
                tally.add(inTurn(job) { wanted(job) })
                job.accounts.forEach { through[it] = (through[it] ?: 0) + 1 }
            }
        } finally {
            if (shown) downloads.setDownloadProgress(null)
            if (shown && !request.upgrade) activity.publish(null)
        }
        return DownloadOutcome(done = tally.done, failed = tally.failed)
    }

    /**
     * [job] when its turn comes. Who wants it is asked then: a like taken back or a "Cancel" while it waited counts, and
     * with nobody left it is skipped without waiting for a turn.
     */
    private suspend fun inTurn(job: Job, wanted: () -> List<AccountId>): Result {
        if (wanted().isEmpty()) return Result.SKIPPED
        return activity.turn.withLock {
            val now = wanted()
            if (now.isEmpty()) Result.SKIPPED else job.run(now)
        }
    }

    private class Tally {
        var done = 0
            private set
        var failed = 0
            private set
        var skipped = 0
            private set

        fun add(result: Result) {
            when (result) {
                Result.DONE -> done++
                Result.FAILED -> failed++
                Result.SKIPPED -> skipped++
            }
        }
    }

    /** Tells the dialog, the accounts' pages and the notification which file is next. */
    private suspend fun announce(
        request: DownloadRequest,
        job: Job,
        current: Int,
        total: Int,
        shares: Map<String, AccountDownload>,
        onFile: suspend (Int, Int, String) -> Unit
    ) {
        downloads.setDownloadProgress(DownloadProgressInfo(current, total, job.title, job.artist))
        // The upgrade is not a download of anyone's list: it has no share per account
        if (!request.upgrade) activity.publish(RunProgress(request.sequence, shares))
        onFile(current, total, job.title)
    }

    private fun shares(
        totals: Map<AccountId, Int>,
        through: Map<AccountId, Int>,
        refused: Set<AccountId>,
        live: List<AccountId>,
        job: Job
    ): Map<String, AccountDownload> = totals.filterKeys { it !in refused }.map { (account, total) ->
        val active = account in live
        account.value to AccountDownload(
            done = through[account] ?: 0,
            total = total,
            active = active,
            title = if (active) job.title else "",
            artist = if (active) job.artist else ""
        )
    }.toMap()

    /** The Yandex accounts [request] is for, the context's first: its files come first, as when it was the only one. */
    private suspend fun yandexAccounts(request: DownloadRequest): List<AccountId> {
        val current = context.current()
        val ordered = (listOfNotNull(current) + auth.getAllAccounts().map { it.accountId() }).distinct()
        val scoped = when {
            request.trackId != null -> listOfNotNull(request.account ?: current)
            request.account != null -> ordered.filter { it == request.account }
            else -> ordered
        }
        // An account without Plus downloads nothing until Plus is back; its files stay (D101)
        return scoped.filter {
            isSignedIn(it) && !plusGate.blocks(it) && (!request.auto || settings.autoDownloadFor(it.value))
        }
    }

    private suspend fun yandexJobs(request: DownloadRequest, refused: MutableSet<AccountId>): List<Job> {
        val wanted = LinkedHashMap<String, Wanted>()
        for (account in yandexAccounts(request)) {
            for (track in library.likedTracksOf(account)) {
                val id = track.idString
                if (request.trackId != null && id != request.trackId) continue
                wanted.getOrPut(id) { Wanted(downloadTrackOf(track.toTrack()), track.artists.firstOrNull()?.name.orEmpty()) }.accounts.add(account)
            }
        }
        val onDevice = wanted.keys.filter { downloads.isTrackDownloaded(it) }.toSet()
        // A file that is there already needs no fetch, but the accounts that like it have it as their reason (members of their
        // likes download): the file stays with them, and a sign-out of another account does not take it away
        if (!request.upgrade) holdOnDevice(wanted, onDevice)
        return wanted.entries
            .filter { (id, _) -> (id in onDevice) == request.upgrade }
            .map { (id, file) ->
                Job(file.track.title, file.artist, file.accounts.toList()) { live ->
                    // Still signed in and still liking it
                    val likers = live.filter { isSignedIn(it) && id in likedIds(it) }
                    when {
                        likers.isEmpty() -> Result.SKIPPED
                        request.upgrade -> upgrade(id, likers, refused)
                        else -> fetch(id, likers, refused, file.track)
                    }
                }
            }
    }

    /** The liked files already on the device become members of their likers' likes downloads. */
    private suspend fun holdOnDevice(wanted: Map<String, Wanted>, onDevice: Set<String>) {
        val byAccount = LinkedHashMap<AccountId, MutableList<DownloadTrack>>()
        for ((id, file) in wanted) {
            if (id !in onDevice) continue
            file.accounts.forEach { byAccount.getOrPut(it) { mutableListOf() }.add(file.track) }
        }
        byAccount.forEach { (account, tracks) -> index.holdLikes(account, tracks) }
    }

    /** A new file, through the first of [accounts] that has a stream for it; every one of them holds it. */
    private suspend fun fetch(id: String, accounts: List<AccountId>, refused: MutableSet<AccountId>, track: DownloadTrack): Result {
        var failed = false
        for (account in accounts) {
            when (val link = resolver.resolve(id, account)) {
                DownloadLink.Refused -> refused.add(account)
                DownloadLink.None -> failed = true
                is DownloadLink.Stream -> {
                    val stream = link.stream
                    val saved = downloads.downloadTrack(
                        id, stream.url, stream.quality, account = account, likedBy = accounts, snapshot = snapshotOf(track),
                        storedKey = storedKeyOf(account, id, stream.quality)
                    )
                    if (!saved) return Result.FAILED
                    // Unliked meanwhile by one of them (or signed out): it no longer holds the file, and when nobody does it goes
                    accounts.filterNot { isSignedIn(it) && id in likedIds(it) }.forEach { cleanup.unliked(it, id) }
                    return Result.DONE
                }
            }
        }
        return if (failed) Result.FAILED else Result.SKIPPED
    }

    /**
     * A better copy of a saved file, if one of [accounts] is offered it; only a better one replaces. Accounts with the
     * same sound mode are offered the same, so one of each is asked.
     */
    private suspend fun upgrade(id: String, accounts: List<AccountId>, refused: MutableSet<AccountId>): Result {
        if (!downloads.isTrackDownloaded(id)) return Result.SKIPPED
        val asked = mutableSetOf<Pair<Boolean, Boolean>>()
        var failed = false
        for (account in accounts) {
            val mode = soundMode.compatibleFor(account) to soundMode.economyFor(account)
            if (mode in asked) continue
            when (val link = resolver.resolve(id, account)) {
                DownloadLink.Refused -> refused.add(account)
                DownloadLink.None -> failed = true
                is DownloadLink.Stream -> {
                    asked.add(mode)
                    val stream = link.stream
                    val saved = downloads.downloadedQuality(id) ?: stream.bestMp3
                    // A FLAC file is silent on a device in compatible sound, so the ordinary one is an upgrade
                    val silentFile = saved?.isLossless == true && soundMode.isCompatible()
                    if (saved != null && !silentFile && !StreamVariants.isBetter(stream.quality, saved)) continue
                    val replaced = downloads.downloadTrack(
                        id, stream.url, stream.quality, replace = true, account = account, storedKey = storedKeyOf(account, id, stream.quality)
                    )
                    return if (replaced) Result.DONE else Result.FAILED
                }
            }
        }
        return when {
            asked.isNotEmpty() -> Result.DONE
            failed -> Result.FAILED
            else -> Result.SKIPPED
        }
    }

    /**
     * Every signed-in Jellyfin account's favourites not on the device yet (gap b), each saved for its account: the
     * file as the account's quality now plays it, fetched with its auth header for its server alone.
     */
    private suspend fun jellyfinJobs(request: DownloadRequest): List<Job> {
        val accounts = registry.jellyfin().filter {
            (request.account == null || it.account == request.account) &&
                (!request.auto || settings.autoDownloadFor(it.account.value))
        }
        android.util.Log.i(TAG, "Jellyfin accounts: ${accounts.size}")
        return accounts.flatMap { provider ->
            val account = provider.account
            val result = provider.library?.likedTracks()
            val favourites = (result as? Outcome.Ok)?.value.orEmpty()
            android.util.Log.i(TAG, "Jellyfin favourites of ${account.value}: ${favourites.size}" + if (result is Outcome.Err) " (${result.error})" else "")
            favourites.mapNotNull { track ->
                val itemId = track.ref.id
                if (downloads.isTrackDownloaded(itemId) && JellyfinOnDevice.sameServer(downloads.ownersOf(itemId), account)) {
                    index.holdLikes(account, listOf(downloadTrackOf(track)))
                    return@mapNotNull null
                }
                Job(track.title, track.artists.firstOrNull()?.name.orEmpty(), listOf(account)) { fetchFavourite(account, track) }
            }
        }
    }

    private suspend fun fetchFavourite(account: AccountId, track: org.tegro.yamp.domain.media.Track): Result {
        fun signedIn() = registry.jellyfin().any { it.account == account }
        if (!signedIn()) return Result.SKIPPED
        val stream = (registry.jellyfinStreams(account)?.downloadStream(track.ref) as? Outcome.Ok)?.value ?: return Result.FAILED
        val saved = downloads.downloadTrack(
            track.ref.id, stream.uri, stream.quality?.let { TrackPreloadManager.StreamQuality(it.codec, it.bitrateKbps) },
            headers = stream.headers, http = jellyfinClients.downloads, owner = account, cacheKey = stream.cacheKey,
            snapshot = OfflineMix.snapshotOf(track), storedKey = stream.cacheKey
        )
        // Signed out while it was being fetched: its claim on the file goes again
        if (saved && !signedIn()) cleanup.removeAccount(account)
        return if (saved) Result.DONE else Result.FAILED
    }

    /**
     * [except] no longer likes [trackId] (unlike, dislike): it leaves that account's likes download, and the file stays while
     * any account has a reason for it or any other signed-in account likes it (the keep rule, [DownloadCleanup]); otherwise
     * it moves into the Playback cache (Yandex MP3 / AAC) or goes.
     */
    suspend fun removeUnlessLiked(trackId: String, except: AccountId?) {
        if (except != null) cleanup.unliked(except, trackId) else cleanup.settleTrack(trackId)
    }

    /**
     * A fresh, successful likes list of [account] has arrived (the sync's own signal): what it no longer likes leaves its
     * likes download. A failed or saved list never gets here.
     */
    suspend fun reconcileLikes(account: AccountId) {
        if (activity.isLeaving(account) || !isSignedIn(account)) return
        cleanup.reconcileLikes(account, library.likedTracksOf(account).map { downloadTrackOf(it.toTrack()) })
    }

    private suspend fun likedIds(account: AccountId): Set<String> = library.likedIdsFlow(account).first()

    private fun isSignedIn(account: AccountId): Boolean =
        !activity.isLeaving(account) && auth.getAllAccounts().any { it.accountId() == account }

    private fun downloadTrackOf(track: org.tegro.yamp.domain.media.Track): DownloadTrack = OfflineMix.snapshotOf(track).let {
        DownloadTrack(track.ref.id, it.ref, it.title.ifEmpty { track.ref.id }, it.artist, it.album, it.coverUrl, it.durationMs)
    }

    private fun snapshotOf(track: DownloadTrack) =
        TrackSnapshot(track.ref, track.title, track.artist, track.album, track.coverUrl, track.durationMs)

    /** The key a Yandex MP3 / AAC file may later move into the cache under; never a FLAC (stored decrypted, not what was sent). */
    private fun storedKeyOf(account: AccountId, id: String, quality: TrackPreloadManager.StreamQuality?): String? =
        quality?.takeIf { !it.isLossless }?.let { StreamCache.key(account.value, id, "${it.codec}-${it.bitrateKbps}") }

    private companion object {
        const val TAG = "LikedTracksDownload"
    }
}

/** [DownloadResolver] over the links the player's resolver gives for a download. */
private fun preloadResolver(preload: TrackPreloadManager) = DownloadResolver { trackId, account ->
    var failure: Exception? = null
    val stream = preload.resolveForDownload(trackId, account) { failure = it }
    when {
        stream != null -> DownloadLink.Stream(stream)
        failure?.let { providerErrorOf(it) } is ProviderError.Unavailable -> DownloadLink.Refused
        else -> DownloadLink.None
    }
}
