package org.tegro.yamp.data.download

import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.CacheQuality
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** What an account's saved likes (a Jellyfin account's favourite tracks) say: the ids, or that they could not be read (never an empty list). */
sealed interface LikesRead {
    data class Ok(val ids: Set<String>) : LikesRead

    /** A storage error: nothing is known of what the account likes, so nothing it may like is let go. */
    data object Unreadable : LikesRead
}

/**
 * The saved likes of an account, read without the network. A Yandex list never read is an empty [LikesRead.Ok], as built; a Jellyfin
 * account's mirror never read from the server is [LikesRead.Unreadable] (the app starts with nothing known of its favourites).
 */
fun interface LikesReader {
    suspend fun likedIds(account: AccountId): LikesRead
}

/** The signed-in accounts, by service. */
interface DownloadAccounts {
    fun yandex(): List<AccountId>

    fun jellyfin(): List<AccountId>

    /**
     * The signed-in accounts in the user's order (D90; nothing is stored as "active"): the first one that can fetch a file is
     * tried first, and the first Yandex account is the one an orphaned file moves into the cache for.
     */
    fun inOrder(): List<AccountId>
}

/** The files of a download, and what the cleanup needs to hand them to the Playback cache. */
internal interface DownloadFiles {
    suspend fun delete(trackId: String)

    /** The plain bytes to copy and what to call when done with them; null when the file cannot be read. */
    fun plain(trackId: String): Pair<File, () -> Unit>?
}

/** The Playback cache, as far as a file moving into it needs. */
internal interface DownloadCache {
    val enabled: Boolean

    fun import(account: String, trackId: String, quality: String, file: File, snapshot: TrackSnapshot?): Boolean
}

/** Why a file leaves the downloads: an implicit loss moves into the cache what can move; an explicit removal deletes. */
enum class Loss { IMPLICIT, EXPLICIT }

/** What a cleanup did, for the log and the tests. */
data class CleanupResult(val kept: Int = 0, val moved: Int = 0, val deleted: Int = 0, val deferred: Int = 0) {
    operator fun plus(other: CleanupResult) = CleanupResult(kept + other.kept, moved + other.moved, deleted + other.deleted, deferred + other.deferred)
}

/**
 * Every deletion of a download, through the keep rule (user, 2026-12-09; docs/downloads.md): **a file stays while an account
 * has a member row for it or a signed-in account likes it.** What else follows from it:
 *  - an *implicit* loss (an unlike, a dislike, a track gone from the server, an orphan, a leftover found at startup) moves
 *    Yandex MP3 / AAC and Jellyfin files into the Playback cache under the account that held them last and deletes the rest,
 *    every Yandex FLAC included (its bytes are not what the server sent);
 *  - an *explicit* removal and a sign-out delete, and never import.
 * The likes that count are the signed-in accounts' saved lists, not those of the account that is removing or leaving. A list
 * that could not be read keeps the file. A file's row stays until its file is handled; one found without a member (and no
 * like) at startup is an implicit loss whatever cut the earlier cleanup short ([settleLeftovers]).
 *
 * A like is a favourite of a Jellyfin account too (5b, D110 decision 3): a favourited Jellyfin track keeps its file, read from the
 * account's mirror of favourite ids, never the network, and held to the same rule: a mirror that was never read from the server or
 * cannot be read holds everything.
 */
@Singleton
class DownloadCleanup internal constructor(
    private val index: DownloadIndex,
    private val files: DownloadFiles,
    private val cache: DownloadCache,
    private val likes: LikesReader,
    private val accounts: DownloadAccounts,
    /** The accounts being signed out: their likes hold nothing, and nothing is moved for them. */
    private val leaving: (AccountId) -> Boolean
) {
    @Inject
    constructor(
        index: DownloadIndex,
        downloads: TrackDownloadManager,
        streamCache: StreamCache,
        likes: LikesReader,
        accounts: DownloadAccounts,
        activity: DownloadActivity,
        playing: PlayingTracks,
        signInGate: org.tegro.yamp.data.account.SignInGate
    ) : this(
        index,
        object : DownloadFiles {
            override suspend fun delete(trackId: String) = downloads.deleteFiles(trackId)

            override fun plain(trackId: String) = downloads.plainFile(trackId)
        },
        object : DownloadCache {
            override val enabled: Boolean get() = streamCache.enabled

            override fun import(account: String, trackId: String, quality: String, file: File, snapshot: TrackSnapshot?) =
                streamCache.importExisting(account, trackId, quality, file, snapshot)
        },
        likes, accounts, activity::isLeaving
    ) {
        this.playing = playing
        this.held = { !signInGate.mayRemove }
    }

    /**
     * True while any account must sign in again or the account list cannot be read (D126): no automatic cleanup deletes or
     * moves a file then. The user's own removals still do.
     */
    internal var held: () -> Boolean = { false }

    /** The player's tracks: a file of the playing or the next track is handled once it leaves. */
    internal var playing: PlayingTracks = PlayingTracks.None

    /** One cleanup at a time: they read the likes, then change files. */
    private val serial = Mutex()

    /**
     * Rows whose last holder is gone but whose file the player has open or is about to: the row and the file stay (so a crash in
     * between is found at startup as a leftover, [settleLeftovers]) and go when the track leaves.
     */
    private val deferred = java.util.concurrent.ConcurrentHashMap<String, Loss>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var watcher: kotlinx.coroutines.Job? = null

    /** The tracks waiting for the player to let go of their file. */
    internal fun deferredNow(): Set<String> = deferred.keys.toSet()

    private fun watchDeferred() {
        if (watcher?.isActive == true) return
        watcher = scope.launch { playing.changes.collect { finishDeferred(it) } }
    }

    /** The deferred deletes whose track is no longer in [inUse]: their file and row go (unless something holds them again). */
    internal suspend fun finishDeferred(inUse: Set<String> = playing.now()) = serial.withLock {
        val ready = deferred.entries.filter { it.key !in inUse && (it.value == Loss.EXPLICIT || !held()) }.map { it.key }
        for (id in ready) {
            index.locked {
                if (memberCount(id) == 0) {
                    files.delete(id)
                    deleteRow(id)
                }
            }
            deferred.remove(id)
        }
        index.changed()
        if (deferred.isEmpty()) watcher?.cancel()
    }

    // --- the entry points ---

    /** [account] no longer likes [trackId] (unlike, dislike): it leaves that account's likes download; the file follows the rule. */
    suspend fun unliked(account: AccountId, trackId: String): CleanupResult = serial.withLock {
        index.removeLike(account, trackId)
        settle(listOf(trackId), Loss.IMPLICIT, setOf(account))
    }

    /** Tracks that an item just lost (a refresh, a deleted playlist): each follows the rule as an implicit loss. */
    suspend fun released(trackIds: List<String>): CleanupResult = serial.withLock { settle(trackIds, Loss.IMPLICIT, emptySet()) }

    /** Nobody is named: [trackId] is checked against the rule as it stands (an implicit loss when nothing holds it). */
    suspend fun settleTrack(trackId: String): CleanupResult = serial.withLock { settle(listOf(trackId), Loss.IMPLICIT, emptySet()) }

    /** [account] signs out: its reasons go, and the files nothing else holds are deleted (never moved). */
    suspend fun removeAccount(account: AccountId): CleanupResult = serial.withLock {
        val released = index.removeAccount(account)
        settle(released + leftovers(), Loss.EXPLICIT, setOf(account))
    }

    /** «Очистить»: the likes download of [account] goes, with the files that nothing else holds or likes. */
    suspend fun removeLikes(account: AccountId): CleanupResult = serial.withLock {
        val released = index.likesOrigin(account)?.let { index.removeOrigin(it.id) }.orEmpty()
        settle(released + leftovers(), Loss.EXPLICIT, setOf(account))
    }

    /** One item of [account] is removed by the user: the files nothing else holds or likes are deleted. */
    suspend fun removeOrigin(account: AccountId, originId: Long): CleanupResult = serial.withLock {
        settle(index.removeOrigin(originId), Loss.EXPLICIT, setOf(account))
    }

    /** «Remove all»: every account's reasons go, and every download file with them: no like counts. */
    suspend fun removeAll(): CleanupResult = serial.withLock {
        val released = index.removeAllOrigins()
        settle(released + index.rowsWithoutMembers().map { it.trackId }, Loss.EXPLICIT, emptySet(), likesCount = false)
    }

    /**
     * A fresh, successful likes list of [account]: tracks that left it leave its likes download, and the file follows the
     * rule (an implicit loss). Never call it with a saved copy, a failure or a partial list.
     */
    suspend fun reconcileLikes(account: AccountId, liked: List<DownloadTrack>): CleanupResult = serial.withLock {
        settle(index.reconcileLikes(account, liked), Loss.IMPLICIT, setOf(account))
    }

    /**
     * Startup, after the Playback cache has its index: every download row with no member and no like is an implicit loss
     * (a delete cut short, an orphan the backfill found); rows of a download that never started go.
     */
    suspend fun settleLeftovers(): CleanupResult = serial.withLock {
        if (held()) {
            Log.i(TAG, "Leftover downloads wait: an account must sign in again")
            return@withLock CleanupResult()
        }
        val rows = index.rowsWithoutMembers()
        val (done, abandoned) = rows.partition { it.state == Downloads.DONE }
        var result = settle(done.map { it.trackId }, Loss.IMPLICIT, emptySet())
        // A queued or failed row nothing wants any more has no file to keep
        val gone = abandoned.filter { likeHeld(listOf(it.trackId), emptySet()).isEmpty() }
        if (gone.isNotEmpty()) {
            index.locked { gone.forEach { if (memberCount(it.trackId) == 0) deleteRow(it.trackId) } }
            result += CleanupResult(deleted = gone.size)
        }
        index.changed()
        result
    }

    // --- the rule ---

    /** Nothing while cleanup is held: a row without a member may then be what a locked account still holds by a like. */
    private suspend fun leftovers(): List<String> = if (held()) emptyList() else index.rowsWithoutMembers().map { it.trackId }

    /**
     * Of [trackIds], the rows no member holds and no counted like holds go: moved into the cache or deleted per [loss]. The
     * likes of [ignoreLikesOf] and of leaving accounts do not count; with [likesCount] off none does.
     */
    private suspend fun settle(trackIds: Collection<String>, loss: Loss, ignoreLikesOf: Set<AccountId>, likesCount: Boolean = true): CleanupResult {
        if (trackIds.isEmpty()) return CleanupResult()
        if (loss == Loss.IMPLICIT && held()) {
            index.changed()
            return CleanupResult(kept = trackIds.size)
        }
        val all = index.rowsOf(trackIds)
        // A member of any account holds a row: nothing to decide for it
        val rows = index.locked { all.filter { memberCount(it.trackId) == 0 } }
        var result = CleanupResult(kept = all.size - rows.size)
        val liked = if (likesCount) likeHeld(rows.map { it.trackId }, ignoreLikesOf) else emptySet()
        for (row in rows) {
            if (row.trackId in liked) {
                result += CleanupResult(kept = 1)
                continue
            }
            result += release(row, loss)
        }
        index.changed()
        if (result.moved + result.deleted + result.deferred > 0) {
            Log.i(TAG, "Downloads released ($loss): ${result.moved} moved to the cache, ${result.deleted} deleted, ${result.deferred} waiting for the player, ${result.kept} kept")
        }
        return result
    }

    /** One row nothing holds: the file goes into the cache (an implicit loss that can move) or is deleted. */
    private suspend fun release(row: StoredTrackEntity, loss: Loss): CleanupResult {
        var imported = false
        if (loss == Loss.IMPLICIT && row.state == Downloads.DONE) imported = moveIntoCache(row)
        // The row is looked at again with the rows held: a reason that came meanwhile keeps the file
        var gone = false
        var waits = false
        index.locked {
            if (memberCount(row.trackId) == 0) {
                if (row.trackId in playing.now()) {
                    // The player has it open or opens it next: it goes when the track leaves
                    deferred[row.trackId] = loss
                    waits = true
                } else {
                    files.delete(row.trackId)
                    deleteRow(row.trackId)
                    gone = true
                }
            }
        }
        if (waits) {
            watchDeferred()
            return CleanupResult(deferred = 1)
        }
        return when {
            !gone -> CleanupResult(kept = 1)
            imported -> CleanupResult(moved = 1)
            else -> CleanupResult(deleted = 1)
        }
    }

    /** True when the copy is in the cache. Never a file with no key (a Yandex FLAC, a file of an older build). */
    private suspend fun moveIntoCache(row: StoredTrackEntity): Boolean {
        val key = row.cacheKey ?: return false
        val account = row.fetchAccount?.let(::AccountId) ?: return false
        if (leaving(account) || account !in accounts.yandex() + accounts.jellyfin()) return false
        if (!cache.enabled) return false
        val quality = CacheQuality.parse(key)?.quality ?: return false
        val (file, done) = files.plain(row.trackId) ?: return false
        return try {
            val snapshot = TrackSnapshot(row.ref, row.title, row.artist, row.album, row.coverUrl, row.durationMs)
            runCatching { cache.import(account.value, row.trackId, quality, file, snapshot) }
                .onFailure { Log.w(TAG, "Move of ${row.trackId} into the cache failed", it) }
                .getOrDefault(false)
        } finally {
            done()
        }
    }

    /**
     * Of [trackIds], those a signed-in account other than [ignore] (and not leaving) likes: a Yandex like or a Jellyfin favourite. A
     * list that could not be read (or a Jellyfin mirror never read) holds everything it might have.
     */
    private suspend fun likeHeld(trackIds: List<String>, ignore: Set<AccountId>): Set<String> {
        if (trackIds.isEmpty()) return emptySet()
        val wanted = trackIds.toSet()
        val held = mutableSetOf<String>()
        for (account in accounts.yandex() + accounts.jellyfin()) {
            if (account in ignore || leaving(account)) continue
            when (val read = likes.likedIds(account)) {
                is LikesRead.Ok -> held += read.ids.filter { it in wanted }
                LikesRead.Unreadable -> return wanted
            }
        }
        return held
    }

    private companion object {
        const val TAG = "DownloadCleanup"
    }
}
