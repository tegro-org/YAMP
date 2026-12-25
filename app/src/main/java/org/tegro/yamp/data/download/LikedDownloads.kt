package org.tegro.yamp.data.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.account.SignInGate
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.network.DownloadProgressInfo
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.player.SoundMode
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.provider.ProviderRegistry
import org.tegro.yamp.data.provider.yandex.network.StreamVariants
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.toTrack
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What one work of an older build, or the quality upgrade, was asked to do. New downloads are not requests: they are items in
 * the index and the queue ([ItemDownloads]).
 */
data class DownloadRequest(
    /** Only this account's likes / favourites; null: every account's. */
    val account: AccountId? = null,
    /** Not the user's button (app start, a likes sync, a new like, a switch): only accounts with auto-download on. */
    val auto: Boolean = false,
    /** Re-download saved tracks the server now offers in a better quality. */
    val upgrade: Boolean = false,
    /** One liked track of [account] (a new like); null account: of every account that likes it. */
    val trackId: String? = null,
    /** The run's number, against which an account's "Cancel" of an older build is read ([DownloadActivity]). */
    val sequence: Long = 0L
)

/** What a Yandex account answers about a file to keep. */
internal sealed interface DownloadLink {
    data class Stream(val stream: TrackPreloadManager.ResolvedStream) : DownloadLink

    /** A file fetched as it is, with headers for its server alone (Jellyfin). */
    data class Direct(val url: String, val quality: TrackPreloadManager.StreamQuality?, val headers: Map<String, String>, val cacheKey: String?) : DownloadLink

    /** The service refuses the account itself (HTTP 451, no Plus): nothing more is asked of it in this run. */
    data object Refused : DownloadLink

    /** No stream for this track, or the request failed. */
    data object None : DownloadLink
}

internal fun interface DownloadResolver {
    suspend fun resolve(trackId: String, account: AccountId): DownloadLink
}

/** Why the likes of an account are looked at (docs/downloads.md, "What runs when"). */
enum class LikesTrigger {
    /** The account's likes changed (a sync, a heart): new likes join the download when its switch is on; nothing is queued again. */
    CHANGED,

    /** App start, pull-to-refresh: as [CHANGED], and failed or stopped songs are queued again. */
    START,

    /** The account's switch was turned on: its likes download is made, its songs queued. */
    TURNED_ON,

    /** The user's button («Download all collection», the page's header button): made whatever the switch says. */
    USER
}

/**
 * The likes (Jellyfin: favourites) of every account as downloads (5a-5, docs/one-page-per-section.md rows 15–20; 5a-6, "Sync"):
 * an account's likes are one item ([ItemDownloads]) whose members the sync keeps in step with the saved list. This class is the
 * likes' side of it: what joins the item, what leaves it, and the quality upgrade of saved files. The files themselves are
 * fetched by the queue, first come, first served; a Yandex file is one per track id whichever accounts hold it.
 */
@Singleton
class LikedDownloads internal constructor(
    private val library: LibraryRepository,
    private val accountContext: AccountContext,
    private val downloads: TrackDownloadManager,
    private val resolver: DownloadResolver,
    private val soundMode: SoundMode,
    private val registry: ProviderRegistry,
    private val settings: SettingsRepository,
    private val plusGate: PlusGate,
    private val activity: DownloadActivity,
    private val index: DownloadIndex,
    private val cleanup: DownloadCleanup,
    private val items: ItemDownloads,
    /** Which accounts must sign in again (D126): nothing of theirs is added, fetched or taken back. */
    private val signInGate: SignInGate = SignInGate.None
) {
    @Inject
    constructor(
        library: LibraryRepository,
        accountContext: AccountContext,
        downloads: TrackDownloadManager,
        preload: TrackPreloadManager,
        soundMode: SoundMode,
        registry: ProviderRegistry,
        settings: SettingsRepository,
        plusGate: PlusGate,
        activity: DownloadActivity,
        index: DownloadIndex,
        cleanup: DownloadCleanup,
        items: ItemDownloads,
        signInGate: SignInGate
    ) : this(
        library, accountContext, downloads, preloadResolver(preload), soundMode, registry, settings, plusGate, activity, index, cleanup, items,
        signInGate
    )

    /**
     * Work queued by an older build (a likes run, one account's, one liked track) is a likes reconcile for what it names, then
     * the queue; the quality upgrade is its own run. An account the older build's «Cancel» covered is left out.
     */
    suspend fun run(request: DownloadRequest, onFile: suspend (Int, Int, String) -> Unit = { _, _, _ -> }): DownloadOutcome {
        // A cold process reads the developer option before the Plus gate is asked
        plusGate.awaitReady()
        if (request.upgrade) return upgradeAll(onFile)
        // One liked track (an older build's work for a new like) is the likes of whoever of the accounts has it liked, unless one is named
        val named = request.account?.let(::listOf)
            ?: if (request.trackId != null) signedIn().filter { account -> likedOf(account)?.any { it.trackId == request.trackId } == true } else signedIn()
        for (account in named) {
            if (activity.isCancelled(account, request.sequence)) continue
            syncLikes(account, if (request.auto) LikesTrigger.CHANGED else LikesTrigger.USER, only = request.trackId)
        }
        return items.drain { current, total, title, _ -> onFile(current, total, title) }
    }

    /**
     * The likes of [account] as a download. With the switch on (or the user's tap) the liked songs that are not members yet join
     * and are queued; with it off nothing is added. A list that could not be read changes nothing.
     */
    suspend fun syncLikes(account: AccountId, trigger: LikesTrigger, only: String? = null) {
        if (activity.isLeaving(account) || account !in signedIn() || refused(account)) return
        val user = trigger == LikesTrigger.USER
        if (!user && !settings.autoDownloadFor(account.value)) return
        val liked = likedOf(account)?.let { all -> if (only == null) all else all.filter { it.trackId == only } } ?: return
        // Favourites of a Jellyfin account come from its server only: a fresh list also takes back what it no longer has
        if (account.provider == Provider.JELLYFIN && trigger == LikesTrigger.START && only == null) cleanup.reconcileLikes(account, liked)
        items.start(
            ItemSpec.likes(account), liked, replace = false,
            requeue = trigger != LikesTrigger.CHANGED, userAsked = user
        )
    }

    /** Plus is missing (D101) or it must sign in again (D126): nothing is fetched for it. */
    private fun refused(account: AccountId) = plusGate.blocks(account) || signInGate.locks(account)

    /** The saved likes of every signed-in account, at app start and on a pull. */
    suspend fun syncAll(trigger: LikesTrigger) {
        for (account in signedIn()) syncLikes(account, trigger)
    }

    /** [account]'s likes changed by a sync (the sync's own signal): the fresh list takes back what it lost, then adds what is new. */
    suspend fun likesChanged(account: AccountId) {
        runCatching { reconcileLikes(account) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        syncLikes(account, LikesTrigger.CHANGED)
    }

    /** The liked songs of [account] for its likes item; null when the list could not be read (Jellyfin away, a storage error). */
    suspend fun likedOf(account: AccountId): List<DownloadTrack>? = when (account.provider) {
        Provider.JELLYFIN -> {
            val provider = registry.provider(account)
            when (val answer = provider?.library?.likedTracks()) {
                is Outcome.Ok -> answer.value.map { it.toDownloadTrack() }.takeIf { provider.reachable?.value != false }
                else -> null
            }
        }
        else -> runCatching { library.likedTracksOf(account).map { it.toTrack().toDownloadTrack() } }.getOrNull()
    }

    /** Every signed-in Yandex account in the user's order (D90), then every Jellyfin one. */
    fun signedIn(): List<AccountId> = accountContext.yandexInOrder() + registry.jellyfin().map { it.account }

    // --- the quality upgrade ---

    /** Every saved Yandex file, of every item and every like (user, 2026-12-01), is offered a better copy by the accounts that hold it. */
    private suspend fun upgradeAll(onFile: suspend (Int, Int, String) -> Unit): DownloadOutcome {
        val refused = mutableSetOf<AccountId>()
        val rows = index.doneRows().filter { it.ref.startsWith("yandex") }.sortedBy { it.trackId }
        var done = 0
        var failed = 0
        try {
            for ((at, row) in rows.withIndex()) {
                currentCoroutineContext().ensureActive()
                val order = signedIn()
                val holders = (index.accountsHolding(row.trackId) + listOfNotNull(row.fetchAccount)).distinct().map(::AccountId)
                    .filter { it in order && !activity.isLeaving(it) && !plusGate.blocks(it) && !signInGate.locks(it) && it !in refused }
                    .sortedBy { order.indexOf(it) }
                if (holders.isEmpty()) continue
                downloads.setDownloadProgress(DownloadProgressInfo(at, rows.size, row.title, row.artist))
                onFile(at, rows.size, row.title)
                when (activity.turn.withLock { upgrade(row.trackId, holders, refused) }) {
                    Upgraded.DONE -> done++
                    Upgraded.FAILED -> failed++
                    Upgraded.SKIPPED -> Unit
                }
            }
        } finally {
            downloads.setDownloadProgress(null)
        }
        return DownloadOutcome(done = done, failed = failed)
    }

    private enum class Upgraded { DONE, FAILED, SKIPPED }

    /**
     * A better copy of a saved file, if one of [accounts] is offered it; only a better one replaces. Accounts with the
     * same sound mode are offered the same, so one of each is asked.
     */
    private suspend fun upgrade(id: String, accounts: List<AccountId>, refused: MutableSet<AccountId>): Upgraded {
        if (!downloads.isTrackDownloaded(id)) return Upgraded.SKIPPED
        val asked = mutableSetOf<Pair<Boolean, Boolean>>()
        var failed = false
        for (account in accounts) {
            val mode = soundMode.compatibleFor(account) to soundMode.economyFor(account)
            if (mode in asked) continue
            when (val link = resolver.resolve(id, account)) {
                DownloadLink.Refused -> refused.add(account)
                DownloadLink.None, is DownloadLink.Direct -> failed = true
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
                    return if (replaced) Upgraded.DONE else Upgraded.FAILED
                }
            }
        }
        return when {
            asked.isNotEmpty() -> Upgraded.DONE
            failed -> Upgraded.FAILED
            else -> Upgraded.SKIPPED
        }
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
        if (activity.isLeaving(account) || account !in signedIn() || signInGate.locks(account)) return
        cleanup.reconcileLikes(account, library.likedTracksOf(account).map { it.toTrack().toDownloadTrack() })
    }

    /** The key a Yandex MP3 / AAC file may later move into the cache under; never a FLAC (stored decrypted, not what was sent). */
    private fun storedKeyOf(account: AccountId, id: String, quality: TrackPreloadManager.StreamQuality?): String? =
        quality?.takeIf { !it.isLossless }?.let { StreamCache.key(account.value, id, "${it.codec}-${it.bitrateKbps}") }
}
