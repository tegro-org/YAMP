package org.tegro.yamp.data.download

import android.util.Log
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.network.TrackPreloadManager
import org.tegro.yamp.data.player.StreamCache
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/** What one backfill pass found and did. [deferred]: a likes list could not be read, so nothing was decided or written. */
data class BackfillResult(
    val seen: Int = 0,
    val adopted: Int = 0,
    val liked: Int = 0,
    val orphans: Int = 0,
    val deferred: Boolean = false
)

/**
 * Puts the files that are on the device and that the index does not know into the index (docs/downloads.md, "Migration 5 → 6
 * is done; the backfill is not"): the b431 layout is `files/tracks/<id>.mp3` and, on a card, `<card>/tracks/<id>.enc`, with the
 * sidecars `<id>.quality` and, for Jellyfin, `<id>.owner`. A Room migration cannot see files or the Keystore accounts, so this
 * runs in code, on IO, before the Playback cache builds its index.
 *
 * - **Yandex:** a file that a signed-in account's saved likes contain becomes a member of that account's `LIKES` origin
 *   (every account that likes it); a Jellyfin file becomes a member of the `FAVOURITES` origin of each signed-in account
 *   its `.owner` names. Nothing else is invented: the backfill makes no `SONG` or item origin, so there is nothing to absorb.
 * - **Orphans** (no account holds the file) get a row with no member. They are not decided here: the startup cleanup finds a
 *   row with no member and no like and moves it into the Playback cache (Yandex MP3 / AAC, under the first Yandex account in the user's order) or
 *   deletes it (Yandex FLAC, a file with no known quality, a Jellyfin file of an older build, no signed-in account, the
 *   cache off). One path serves the backfill, a crash, and a delete cut short. An account whose saved likes are missing gets
 *   no special treatment: its files are orphans (user, 2026-12-07; accepted risk). A likes list that cannot be *read* is
 *   different: it defers the whole pass to the next start.
 * - **Idempotent and crash-safe.** The write is one transaction that only inserts what is missing (a row, an origin, a
 *   member), so a pass killed at any point leaves either nothing or everything, and a second pass adds nothing. The sets of
 *   files are re-listed each start, not flagged once: a file that was fetched when the process died, a card put in later, a
 *   file restored by hand all arrive the same way. Nothing is fetched, nothing is deleted here except what has been indexed
 *   already (a leftover `.owner`).
 */
internal class DownloadIndexBackfill(
    private val index: DownloadIndex,
    /** `INTERNAL` / `CARD` and their folders; the card's only while it is in. */
    private val folders: () -> List<Pair<String, File>>,
    private val qualityIn: (location: String, trackId: String) -> TrackPreloadManager.StreamQuality?,
    /** The lines of `<id>.owner` beside the internal files; empty when there is none. */
    private val ownersOf: (trackId: String) -> List<String>,
    private val deleteOwner: (trackId: String) -> Unit,
    private val likes: LikesReader,
    private val accounts: DownloadAccounts,
    /** What the cached lists say a track is (the cache database's `tracks`); a track not there is not in the map. */
    private val snapshots: suspend (List<String>) -> Map<String, TrackSnapshot>,
    private val deleteTemps: () -> Unit = {},
    /** True while an account must sign in again or the list cannot be read (D126): nothing is adopted, its owner is not sure. */
    private val held: () -> Boolean = { false }
) {
    suspend fun run(): BackfillResult {
        deleteTemps()
        val result = adopt()
        retireOwners()
        locations()
        index.changed()
        Log.i(TAG, "Backfill: ${result.seen} unindexed file(s), ${result.adopted} adopted (${result.liked} held by likes or favourites, ${result.orphans} orphans)" + if (result.deferred) ", deferred" else "")
        return result
    }

    private suspend fun adopt(): BackfillResult {
        val known = index.allRowIds()
        val found = LinkedHashMap<String, Pair<String, File>>()
        for ((location, dir) in folders()) {
            val extension = if (location == Downloads.CARD) CARD_EXTENSION else INTERNAL_EXTENSION
            val names = dir.list() ?: continue
            for (name in names) {
                if (!name.endsWith(".$extension")) continue
                val id = name.removeSuffix(".$extension")
                if (id in known || id in found) continue
                val file = File(dir, name)
                if (file.length() > 0L) found[id] = location to file
            }
        }
        if (found.isEmpty()) return BackfillResult()
        if (held()) return BackfillResult(seen = found.size, deferred = true)

        val yandexLikes = LinkedHashMap<AccountId, Set<String>>()
        for (account in accounts.yandex()) {
            when (val read = likes.likedIds(account)) {
                is LikesRead.Ok -> yandexLikes[account] = read.ids
                LikesRead.Unreadable -> return BackfillResult(seen = found.size, deferred = true)
            }
        }
        val jellyfin = accounts.jellyfin().toSet()
        // An orphaned Yandex file is kept for the first Yandex account in the user's order (nothing is "current")
        val orphanOwner = accounts.inOrder().firstOrNull { it.provider == org.tegro.yamp.domain.account.Provider.YANDEX } ?: accounts.yandex().firstOrNull()
        val meta = snapshots(found.keys.toList())

        // Held files first, each account's in the order of its likes; orphans after
        val ordered = LinkedHashSet<String>()
        for ((_, ids) in yandexLikes) ids.filterTo(ordered) { it in found }
        ordered += found.keys
        val rows = mutableListOf<StoredTrackEntity>()
        val holds = HashMap<String, List<DownloadHold>>()
        var liked = 0
        var orphans = 0
        val now = System.currentTimeMillis()
        for (id in ordered) {
            val (location, file) = found.getValue(id)
            val owners = ownersOf(id)
            val isJellyfin = owners.isNotEmpty() || looksLikeJellyfin(id)
            val heldBy: List<AccountId>
            val type: String
            if (isJellyfin) {
                heldBy = owners.map(::AccountId).filter { it in jellyfin }.distinct()
                type = Downloads.FAVOURITES
            } else {
                heldBy = yandexLikes.filter { id in it.value }.keys.toList()
                type = Downloads.LIKES
            }
            val fetchAccount = heldBy.firstOrNull() ?: if (isJellyfin) null else orphanOwner
            if (heldBy.isEmpty()) orphans++ else liked++
            holds[id] = heldBy.map { DownloadHold(it.value, type) }
            val snapshot = meta[id]
            rows += StoredTrackEntity(
                account = "", trackId = id, ref = snapshot?.ref ?: refOf(id, isJellyfin, owners.firstOrNull()), kind = Downloads.KIND,
                location = location, state = Downloads.DONE, bytes = file.length(), fetchAccount = fetchAccount?.value,
                title = snapshot?.title?.ifEmpty { null } ?: id, artist = snapshot?.artist.orEmpty(), album = snapshot?.album,
                coverUrl = snapshot?.coverUrl, durationMs = snapshot?.durationMs,
                cacheKey = if (isJellyfin) null else keyOf(fetchAccount, id, qualityIn(location, id)), updatedAt = now
            )
        }
        val adopted = index.adopt(rows, holds)
        return BackfillResult(seen = found.size, adopted = adopted, liked = liked, orphans = orphans)
    }

    /** The key a Yandex MP3 / AAC file may later move into the cache under: never a FLAC, never a file of unknown quality. */
    private fun keyOf(account: AccountId?, trackId: String, quality: TrackPreloadManager.StreamQuality?): String? {
        if (account == null || quality == null || quality.isLossless) return null
        return StreamCache.key(account.value, trackId, "${quality.codec}-${quality.bitrateKbps}")
    }

    private fun refOf(trackId: String, jellyfin: Boolean, owner: String?): String = when {
        !jellyfin -> "yandex:track:$trackId"
        owner != null -> "jellyfin@${owner.removePrefix("jellyfin:").substringBefore('/')}:track:$trackId"
        else -> "jellyfin:track:$trackId"
    }

    /** A Jellyfin item id is a GUID in hex; a Yandex track id is a number (`id` or `id:album`). */
    private fun looksLikeJellyfin(trackId: String): Boolean = trackId.length >= GUID_MIN && trackId.all { it in HEX }

    /** An `.owner` sidecar is read once, here: it goes as soon as its track has a row. */
    private suspend fun retireOwners() {
        val internal = folders().firstOrNull { it.first == Downloads.INTERNAL }?.second ?: return
        val names = internal.list()?.filter { it.endsWith(".$OWNER_EXTENSION") } ?: return
        if (names.isEmpty()) return
        val known = index.allRowIds()
        for (name in names) {
            val id = name.removeSuffix(".$OWNER_EXTENSION")
            if (id in known) deleteOwner(id)
        }
    }

    /**
     * Rows against files, by names only: an internal row whose file is gone goes (nothing to keep); a row that says internal
     * while the file is on the card, or the reverse, follows the file (a move cut short). A card row while the card is out is
     * left alone, and so is one the card should hold but does not list: the player's own check settles it.
     */
    private suspend fun locations() {
        val listed = folders().associate { (location, dir) -> location to dir.list()?.toSet() }
        val internal = listed[Downloads.INTERNAL] ?: return
        val card = listed[Downloads.CARD]
        val rows = index.locked { doneRows() }
        val gone = mutableListOf<String>()
        val moved = mutableListOf<org.tegro.yamp.data.cache.MovedFile>()
        for (row in rows) {
            val inInternal = "${row.trackId}.$INTERNAL_EXTENSION" in internal
            val onCard = card != null && "${row.trackId}.$CARD_EXTENSION" in card
            when {
                row.location == Downloads.INTERNAL && !inInternal -> if (onCard) moved += org.tegro.yamp.data.cache.MovedFile(row.trackId, Downloads.CARD, row.bytes) else gone += row.trackId
                row.location == Downloads.CARD && card != null && !onCard && inInternal -> moved += org.tegro.yamp.data.cache.MovedFile(row.trackId, Downloads.INTERNAL, row.bytes)
            }
        }
        if (gone.isNotEmpty()) {
            index.locked { gone.forEach { deleteRow(it) } }
            Log.i(TAG, "${gone.size} download row(s) had no file and were dropped")
        }
        index.moved(moved)
    }

    private companion object {
        const val TAG = "DownloadIndex"
        const val INTERNAL_EXTENSION = "mp3"
        const val CARD_EXTENSION = "enc"
        const val OWNER_EXTENSION = "owner"
        const val GUID_MIN = 32
        val HEX = ('0'..'9') + ('a'..'f') + ('A'..'F') + '-'
    }
}
