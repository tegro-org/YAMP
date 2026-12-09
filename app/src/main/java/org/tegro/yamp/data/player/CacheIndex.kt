package org.tegro.yamp.data.player

import org.tegro.yamp.data.cache.StoredTrackEntity
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.update

/**
 * What a cached track is, for the offline mix (docs/playback-cache.md, "Data model"): the same fields as the queue
 * entry and the `CACHE` row. Null in the index while nothing has told it (a row the reconcile made from the bytes).
 */
data class TrackSnapshot(
    val ref: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long? = null
)

/**
 * The one complete copy of a track in the Playback cache: the key it sits under (`account|track|quality`), its size,
 * when it was written ([added]) and last started ([played], null while never), and what the track is ([snapshot]).
 */
data class CachedTrack(
    val account: String,
    val trackId: String,
    val key: String,
    val bytes: Long,
    val added: Long,
    val played: Long? = null,
    val snapshot: TrackSnapshot? = null
) {
    /** The quality part of [key]. */
    val quality: String get() = CacheQuality.parse(key)?.quality.orEmpty()

    internal val prefix: String get() = StreamCache.keyPrefix(account, trackId)

    internal fun toRow(updatedAt: Long = added) = StoredTrackEntity(
        account = account,
        trackId = trackId,
        ref = snapshot?.ref.orEmpty(),
        kind = KIND,
        location = LOCATION,
        state = STATE,
        bytes = bytes,
        title = snapshot?.title.orEmpty(),
        artist = snapshot?.artist.orEmpty(),
        album = snapshot?.album,
        coverUrl = snapshot?.coverUrl,
        durationMs = snapshot?.durationMs,
        cacheKey = key,
        lastPlayedAt = played,
        updatedAt = updatedAt
    )

    internal companion object {
        const val KIND = "CACHE"
        const val LOCATION = "STREAM_CACHE"
        const val STATE = "DONE"

        /** A row says what the track is only when it has a title: the reconcile writes rows with none. */
        fun fromRow(row: StoredTrackEntity, key: String, bytes: Long) = CachedTrack(
            account = row.account,
            trackId = row.trackId,
            key = key,
            bytes = bytes,
            added = row.updatedAt,
            played = row.lastPlayedAt,
            snapshot = if (row.title.isEmpty() && row.ref.isEmpty()) null
            else TrackSnapshot(row.ref, row.title, row.artist, row.album, row.coverUrl, row.durationMs)
        )
    }
}

/** A cache key taken apart: `account|track|quality` (D86). */
internal data class ParsedKey(val account: String, val trackId: String, val quality: String) {
    val prefix: String get() = "$account|$trackId|"
}

/**
 * Which of two copies of a track is better, from the quality part of their keys (docs/playback-cache.md, "Quality: one
 * copy per track"). Yandex: `codec-bitrate` (`mp3-320`, `flac-1411`), the order of `StreamVariants.isBetter`: lossless
 * over lossy, then the bitrate, then AAC over MP3. Jellyfin: `direct` (the file as it is) over `lossy-N` (a higher N is
 * better). What follows a `:` is a converted stream's suffix and does not change the rank.
 */
internal object CacheQuality {
    fun parse(key: String): ParsedKey? {
        val first = key.indexOf('|')
        if (first < 0) return null
        val second = key.indexOf('|', first + 1)
        if (second < 0) return null
        return ParsedKey(key.substring(0, first), key.substring(first + 1, second), key.substring(second + 1))
    }

    /** `account|track|` of [key], or null for a key that is not of this shape. */
    fun prefixOf(key: String): String? = parse(key)?.prefix

    /** Higher is better; 0 for a quality nobody knows (`default`). */
    fun rank(quality: String): Long {
        val base = quality.substringBefore(':')
        if (base == DIRECT) return DIRECT_RANK
        val dash = base.lastIndexOf('-')
        val kbps = if (dash > 0) base.substring(dash + 1).toIntOrNull() else null
        val codec = if (dash > 0) base.substring(0, dash) else base
        if (kbps == null) return 0L
        if (codec == LOSSY) return kbps * 100L
        if (codec.startsWith(FLAC)) return LOSSLESS_RANK + kbps
        val codecRank = CODEC_PREFERENCE.indexOf(codec.lowercase()).let { if (it < 0) CODEC_PREFERENCE.size else it }
        return kbps * 100L + (CODEC_PREFERENCE.size - codecRank)
    }

    /**
     * Lossless: what a Yandex FLAC is, or a converted original (`direct:flac-ogg`). The plain `direct` is the file as
     * the server has it: its codec is not in the key, so it is not counted (it plays wherever the engine decodes it).
     */
    fun isLossless(quality: String): Boolean {
        val base = quality.substringBefore(':')
        val suffix = quality.substringAfter(':', "")
        return base.startsWith(FLAC) || suffix.startsWith(FLAC)
    }

    fun isBetter(candidate: String, current: String): Boolean = rank(candidate) > rank(current)

    private const val DIRECT = "direct"
    private const val LOSSY = "lossy"
    private const val FLAC = "flac"
    private const val DIRECT_RANK = 2_000_000_000L
    private const val LOSSLESS_RANK = 3_000_000_000L
    private val CODEC_PREFERENCE = listOf("flac", "flac-mp4", "aac", "mp3")
}

/**
 * The in-memory half of the shared track index (D-J): `account|track|` → the one complete key of the track. It is
 * built once on IO at startup and changed only by [StreamCache]; every question is answered from the map, so the
 * controller's (main) scope never touches the cache or the database.
 */
internal class CacheIndex {
    private val byTrack = ConcurrentHashMap<String, CachedTrack>()

    @Volatile
    var loaded = false

    private val _version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * Ticks after every change of the set of complete tracks (5a-6): a row that is greyed offline asks [get] again when it moves.
     * A state flow, so bursts coalesce; the tick is an in-memory increment, nothing is read or written for it.
     */
    val version: kotlinx.coroutines.flow.StateFlow<Int> = _version

    private fun changed() = _version.update { it + 1 }

    fun get(prefix: String): CachedTrack? = byTrack[prefix]

    fun put(entry: CachedTrack) {
        byTrack[entry.prefix] = entry
        changed()
    }

    /** Drops the entry of [prefix] while it is still [key] (a better key put meanwhile stays). True if it was dropped. */
    fun removeKey(prefix: String, key: String): Boolean {
        val entry = byTrack[prefix] ?: return false
        return (entry.key == key && byTrack.remove(prefix, entry)).also { if (it) changed() }
    }

    fun removeIf(predicate: (CachedTrack) -> Boolean) {
        if (byTrack.values.removeIf(predicate)) changed()
    }

    fun clear() {
        byTrack.clear()
        changed()
    }

    fun all(): List<CachedTrack> = byTrack.values.toList()
}

/**
 * The order the Playback cache gives a track up (docs/playback-cache.md, "Eviction"), over whole tracks. Pure: the
 * evictor feeds it what is on disk and what the index knows.
 *
 *  0. a key of a track that has another, complete key (a worse copy or a better one abandoned mid-way);
 *  1. played entries, the oldest play first;
 *  2. never-played entries that are not upcoming, the oldest write first (a key with no complete copy counts by when it
 *     was last touched);
 *  3. upcoming entries, the furthest from the cursor first, never the playing (0) and the next (1) track, and only when
 *     [allowUpcoming]: a stream being played needs room under a finite limit.
 */
internal object EvictionPolicy {
    data class KeyStat(val bytes: Long, val touched: Long)

    class Victim(val keys: List<String>, val reason: String)

    private data class Rank(val group: Int, val time: Long, val name: String) : Comparable<Rank> {
        override fun compareTo(other: Rank) = compareValuesBy(this, other, Rank::group, Rank::time, Rank::name)
    }

    /**
     * The next to go, or null when nothing may. [busy] keys (being played, written now) are never taken unless
     * [everything] (the limit is 0: the cache is off). [upcoming] maps `account|track|` to its distance from the cursor.
     */
    fun pick(
        keys: Map<String, KeyStat>,
        entryOf: (String) -> CachedTrack?,
        busy: (String) -> Boolean,
        upcoming: Map<String, Int>,
        allowUpcoming: Boolean,
        everything: Boolean,
        skip: Set<String>
    ): Victim? {
        val groups = HashMap<String, MutableList<String>>()
        for (key in keys.keys) if (key !in skip) groups.getOrPut(CacheQuality.prefixOf(key) ?: key) { mutableListOf() }.add(key)
        var best: Rank? = null
        var bestKeys: List<String> = emptyList()
        var bestReason = ""
        fun offer(rank: Rank, take: List<String>, reason: String) {
            if (best == null || rank < best!!) {
                best = rank
                bestKeys = take
                bestReason = reason
            }
        }
        for ((prefix, all) in groups) {
            val idle = if (everything) all else all.filterNot(busy)
            if (idle.isEmpty()) continue
            val entry = entryOf(prefix)
            if (entry != null) {
                for (key in idle) if (key != entry.key) offer(Rank(0, keys.getValue(key).touched, key), listOf(key), "other copy")
            }
            val own = if (entry != null) idle.filter { it == entry.key } else idle
            if (own.isEmpty()) continue
            val distance = upcoming[prefix]
            when {
                everything -> offer(Rank(1, 0L, prefix), own, "cache off")
                distance != null -> if (allowUpcoming && distance >= 2) offer(Rank(3, -distance.toLong(), prefix), own, "upcoming")
                entry?.played != null -> offer(Rank(1, entry.played, prefix), own, "played")
                entry != null -> offer(Rank(2, entry.added, prefix), own, "not played")
                else -> offer(Rank(2, own.minOf { keys.getValue(it).touched }, prefix), own, "partial")
            }
        }
        return if (best == null) null else Victim(bestKeys, bestReason)
    }
}
