package org.tegro.yamp.data.player

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.cache.StoredTrackDao
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamQuality
import org.tegro.yamp.domain.repository.SettingsRepository
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The on-disk stream cache (D86): the bytes of what was played or fetched ahead, kept by account + track + quality
 * ([ResolvedStream.cacheKey]), never by the short-lived link. The next track is written here in full ahead of time
 * ([NextTrackCacher]), so Next is instant even after a dropout; the previous one stays, so Back is instant.
 * Once [maxBytes] is reached whole tracks go, never a piece of one: played ones first, then the unplayed, oldest first,
 * and never the track being played or the ones just ahead ([Evictor], [EvictionPolicy]); 0 switches the cache off
 * (nothing read or written). The cache holds one complete copy per account + track, the best ([CacheIndex]). Separate
 * from downloads and liked tracks, which keep their own storage.
 *
 * What is cached is what the network sends: an encrypted stream stays encrypted on disk and is decrypted on the way
 * to the decoder, above the cache ([EncrawDataSourceFactory]). A stream sent with no length (a server transcode) is
 * never written here while it plays: it is fetched whole into a growing part file ([progressive], D91) and imported
 * once complete.
 */
/** Streams whose bytes are all on disk (D86): what a resolver can fall back on with no network. */
fun interface CachedStreams {
    /** A stream of a track whose bytes are all on disk; [keyPrefix] is [StreamCache.keyPrefix]. */
    fun completeStreamFor(keyPrefix: String): ResolvedStream?

    /**
     * Keeps what plays [stream] with its cache entry, so a track whose bytes all end up on disk plays with no network,
     * even after a restart. No-op where nothing is cached.
     */
    fun remember(stream: ResolvedStream) = Unit

    /**
     * Every byte of [key]'s stream, read from disk — the cache entry or a converted stream's complete download (D91) —
     * for a download that would otherwise fetch it again; null unless all of it is there (never a partial entry).
     */
    fun openComplete(key: String): InputStream? = null

    /**
     * A download now holds [trackId] (D-J: a track is never both cached and downloaded): every key of it, of every account,
     * goes, with its entry and row. A key a player has open goes when the player lets it go. No-op where nothing is cached.
     */
    fun dropTrack(trackId: String) = Unit
}

@androidx.annotation.OptIn(UnstableApi::class)
class StreamCache internal constructor(
    val cache: Cache,
    private val evictor: Evictor,
    partsDir: File,
    /** Where converted streams are downloaded from (D91): the stream host's HTTP source with the longer read timeout. */
    downloadSource: DataSource.Factory = defaultDownloadSource(),
    /** The cache's directory: the volume whose free space the floor looks at. Null: no floor. */
    dir: File? = null,
    /** The `CACHE` rows (D-J); null keeps the index in memory only (tests). */
    private val tracks: StoredTrackDao? = null,
    /** Where the index and its rows are written, one task at a time: IO, never the main thread. */
    private val indexDispatcher: CoroutineDispatcher = defaultIndexDispatcher(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val freeBytes: () -> Long = { freeSpaceOf(dir) }
) : CachedStreams, PlaybackCacheView {

    /** The downloads of converted streams (D91): they read through [wrap] as route 2 and are imported here when complete. */
    val progressive = ProgressiveDownloads(partsDir, downloadSource, ::importPart)

    /** The size limit; 0 = off. Lowering it evicts at once. */
    var maxBytes: Long
        get() = evictor.maxBytes
        set(value) {
            evictor.maxBytes = value.coerceAtLeast(0L)
            evictor.evictNow(cache)
        }

    val enabled: Boolean get() = evictor.maxBytes > 0L

    // --- The track index (D-J; docs/playback-cache.md, "Data model"): memory for every question, Room on IO for the rows ---

    private val index = CacheIndex()
    private val indexScope = CoroutineScope(SupervisorJob() + indexDispatcher)

    /** `account|track|` → its distance from the cursor (0 playing, 1 next): pushed by the controller, never evicted at 0 and 1. */
    @Volatile
    private var upcoming: Map<String, Int> = emptyMap()

    /** The keys a player has open now, and the last few it opened: the playing and the next track, until the controller pushes [upcoming]. */
    private val openKeys = ConcurrentHashMap<String, Int>()
    private val recentKeys = LinkedHashSet<String>()

    /** Told what the index and the evictor do (the journal's `CACHE index …`): never on the main thread, never under the cache lock. */
    @Volatile
    var onIndex: (detail: String) -> Unit = {}

    init {
        evictor.context = object : EvictionContext {
            override fun entryOf(prefix: String): CachedTrack? = index.get(prefix)
            override fun busy(key: String): Boolean = playerHolds(key) || evictor.wroteRecently(key) && !completeUnder(key)
            override fun upcoming(): Map<String, Int> = upcoming
            override fun playerHolds(key: String): Boolean = this@StreamCache.playerHolds(key)
            override fun spanAdded(key: String) = noticeSpan(key)
            override fun spanGone(key: String) = noticeGone(key)
            override fun evicted(victim: EvictionPolicy.Victim, bytes: Long) {
                val track = CacheQuality.parse(victim.keys.first())?.trackId ?: victim.keys.first()
                post { onIndex("evicted track $track (${victim.reason}), ${bytes / KB} KB") }
            }
        }
    }

    private fun post(task: () -> Unit) {
        indexScope.launch {
            runCatching(task).onFailure { onIndex("error: ${it.javaClass.simpleName} ${it.message}") }
        }
    }

    private fun playerHolds(key: String): Boolean = openKeys.containsKey(key) || synchronized(recentKeys) { key in recentKeys }

    private fun playerOpened(key: String) {
        openKeys.merge(key, 1, Int::plus)
        synchronized(recentKeys) {
            recentKeys.remove(key)
            recentKeys.add(key)
            while (recentKeys.size > RECENT_KEYS) recentKeys.remove(recentKeys.first())
        }
    }

    private fun playerClosed(key: String) {
        openKeys.computeIfPresent(key) { _, n -> if (n > 1) n - 1 else null }
        if (dropWhenClosed.isNotEmpty() && !openKeys.containsKey(key)) {
            val trackId = CacheQuality.parse(key)?.trackId
            if (trackId != null && trackId in dropWhenClosed) post { dropKeysOf(trackId) }
        }
    }

    /**
     * The tracks ahead of the cursor as `account|track|` prefixes ([keyPrefix]), the playing one first: they are not
     * evicted, the playing and the next one never. The controller pushes it when the cursor or the queue changes.
     */
    override fun setUpcoming(prefixes: List<String>) {
        upcoming = buildMap { prefixes.forEachIndexed { at, prefix -> putIfAbsent(prefix, at) } }
    }

    /**
     * What is on disk is read once on IO at startup, after [dropStaleEntries]: a complete key with no row gets a row
     * with no snapshot, a row with no bytes goes, one copy of a track is kept (the best), and a track that is already a
     * download ([isDownloaded]) is dropped. The index answers nothing before it is built.
     */
    suspend fun start(isDownloaded: ((account: String, trackId: String) -> Boolean)? = null) = withContext(indexDispatcher) {
        runCatching { reconcile(isDownloaded) }.onFailure { onIndex("error: reconcile ${it.javaClass.simpleName} ${it.message}") }
        index.loaded = true
    }

    private fun reconcile(isDownloaded: ((String, String) -> Boolean)?) {
        val started = System.nanoTime()
        val keys = runCatching { cache.keys.toList() }.getOrDefault(emptyList())
        val byTrack = HashMap<String, MutableList<String>>()
        for (key in keys) CacheQuality.prefixOf(key)?.let { byTrack.getOrPut(it) { mutableListOf() }.add(key) }
        val rows = tracks?.let { runCatching { it.cacheRows() }.getOrDefault(emptyList()) }.orEmpty().associateBy { "${it.account}|${it.trackId}|" }
        var swept = 0
        var worse = 0
        val upserts = mutableListOf<org.tegro.yamp.data.cache.StoredTrackEntity>()
        for ((prefix, trackKeys) in byTrack) {
            val parsed = CacheQuality.parse(trackKeys.first()) ?: continue
            if (isDownloaded != null && runCatching { isDownloaded(parsed.account, parsed.trackId) }.getOrDefault(false)) {
                trackKeys.forEach { runCatching { cache.removeResource(it) } }
                swept++
                continue
            }
            val complete = trackKeys.mapNotNull { key ->
                val length = lengthOf(key)
                if (length > 0L && cache.isCached(key, 0L, length)) key to length else null
            }
            val best = complete.maxWithOrNull(compareBy({ CacheQuality.rank(CacheQuality.parse(it.first)?.quality.orEmpty()) }, { touchedOf(it.first) })) ?: continue
            complete.filter { it !== best }.forEach {
                runCatching { cache.removeResource(it.first) }
                worse++
            }
            val row = rows[prefix]
            val entry = if (row != null) CachedTrack.fromRow(row, best.first, best.second)
            else CachedTrack(parsed.account, parsed.trackId, best.first, best.second, added = touchedOf(best.first))
            index.put(entry)
            if (row == null || row.cacheKey != best.first || row.bytes != best.second) upserts += entry.toRow()
        }
        var dropped = 0
        val dao = tracks
        if (dao != null) {
            runCatching {
                rows.values.filter { index.get("${it.account}|${it.trackId}|") == null }.forEach {
                    dao.delete(it.account, it.trackId)
                    dropped++
                }
                dao.upsertAll(upserts)
            }.onFailure { onIndex("error: rows ${it.javaClass.simpleName} ${it.message}") }
        }
        val millis = (System.nanoTime() - started) / NANOS_PER_MS
        onIndex("loaded ${index.all().size} tracks: ${upserts.size} rows written, $dropped dropped, $worse worse copies and $swept downloaded tracks removed, $millis ms")
    }

    private fun lengthOf(key: String): Long = runCatching { ContentMetadata.getContentLength(cache.getContentMetadata(key)) }.getOrDefault(C.LENGTH_UNSET.toLong())

    private fun touchedOf(key: String): Long = runCatching { cache.getCachedSpans(key).maxOfOrNull { it.lastTouchTimestamp } }.getOrNull() ?: clock()

    /** Under the cache lock, on the writer's thread: a span was added. Only when the key just became complete is the index told (on IO). */
    private fun noticeSpan(key: String) {
        if (CacheQuality.prefixOf(key) == null || !enabled) return
        val length = lengthOf(key)
        if (length > 0L && cache.isCached(key, 0L, length)) post { noteComplete(key) }
    }

    /** Under the cache lock: a span of [key] went. The entry goes with the first one; its row follows on IO. */
    private fun noticeGone(key: String) {
        val parsed = CacheQuality.parse(key) ?: return
        if (index.removeKey(parsed.prefix, key)) post { tracks?.deleteIfKey(parsed.account, parsed.trackId, key) }
    }

    /** On IO: [key] may be complete. One complete key per track stays, the best; its row follows. */
    private fun noteComplete(key: String) {
        val parsed = CacheQuality.parse(key) ?: return
        if (!index.loaded || !enabled) return
        val length = lengthOf(key)
        if (length <= 0L || !cache.isCached(key, 0L, length)) return
        val existing = index.get(parsed.prefix)
        val now = clock()
        when {
            existing == null || existing.key == key -> {
                val told = pendingOf(parsed.prefix)
                val entry = CachedTrack(
                    parsed.account, parsed.trackId, key, length, existing?.added ?: now,
                    existing?.played ?: told?.played, existing?.snapshot ?: told?.snapshot
                )
                if (entry == existing) return
                index.put(entry)
                tracks?.upsert(entry.toRow())
            }
            CacheQuality.isBetter(parsed.quality, existing.quality) -> {
                val told = pendingOf(parsed.prefix)
                val entry = CachedTrack(parsed.account, parsed.trackId, key, length, now, existing.played ?: told?.played, existing.snapshot ?: told?.snapshot)
                index.put(entry)
                tracks?.upsert(entry.toRow())
                dropWorse(existing.key)
            }
            else -> dropWorse(key)
        }
    }

    /** A worse copy goes unless a player has it open (the evictor takes it later: it is another key of a track with a complete one). */
    private fun dropWorse(key: String) {
        if (playerHolds(key)) return
        streams.remove(key)
        readTo.remove(key)
        runCatching { cache.removeResource(key) }
        onIndex("dropped the worse copy ${CacheQuality.parse(key)?.quality} of track ${CacheQuality.parse(key)?.trackId}")
    }

    /** The one complete copy of a track if it is as good as [wanted] (a quality) or better; [wanted] null takes whatever is there. Memory only. */
    override fun bestComplete(account: String?, trackId: String, wanted: String?, soundCompatible: Boolean): CachedTrack? {
        if (!enabled || !index.loaded) return null
        val entry = index.get(keyPrefix(account, trackId)) ?: return null
        if (soundCompatible && CacheQuality.isLossless(entry.quality)) return null
        if (wanted != null && CacheQuality.isBetter(wanted, entry.quality)) return null
        return entry
    }

    /** A copy that plays is on disk: complete, and in compatible sound ([soundCompatible]) not lossless. Memory only. */
    override fun hasPlayable(account: String?, trackId: String, soundCompatible: Boolean): Boolean =
        bestComplete(account, trackId, null, soundCompatible) != null

    /** The complete tracks of [account], for the offline mix. Memory only. */
    override fun completeTracks(account: String, soundCompatible: Boolean): List<CachedTrack> =
        if (!enabled || !index.loaded) emptyList()
        else index.all().filter { it.account == account && !(soundCompatible && CacheQuality.isLossless(it.quality)) }

    /**
     * What the controller told of tracks that are not complete yet (the one playing, the next): their play time and what
     * they are, kept until the entry is made (a few at a time: the playing, the next and the ones just left).
     */
    private class Told(val played: Long?, val snapshot: TrackSnapshot?)

    private val told = object : LinkedHashMap<String, Told>(TOLD_TRACKS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Told>): Boolean = size > TOLD_TRACKS
    }

    private fun pendingOf(prefix: String): Told? = synchronized(told) { told[prefix] }

    /**
     * A track starts: its play time is kept, which puts it first among those that go. The index and the row change on IO,
     * in order with the other index changes; a track that is not complete yet gets it when it is ([told]).
     */
    override fun markPlayed(account: String?, trackId: String) {
        val prefix = keyPrefix(account, trackId)
        val at = clock()
        synchronized(told) { told[prefix] = Told(at, told[prefix]?.snapshot) }
        post {
            val entry = index.get(prefix) ?: return@post
            index.put(entry.copy(played = at))
            tracks?.markPlayed(entry.account, entry.trackId, at)
        }
    }

    /** What a cached track is (the offline mix shows it): kept with the entry and its row, or until the entry is made. On IO. */
    override fun setSnapshot(account: String?, trackId: String, snapshot: TrackSnapshot) {
        val prefix = keyPrefix(account, trackId)
        synchronized(told) { told[prefix] = Told(told[prefix]?.played, snapshot) }
        post {
            val entry = index.get(prefix) ?: return@post
            if (entry.snapshot == snapshot) return@post
            index.put(entry.copy(snapshot = snapshot))
            tracks?.setSnapshot(entry.account, entry.trackId, snapshot.ref, snapshot.title, snapshot.artist, snapshot.album, snapshot.coverUrl, snapshot.durationMs)
        }
    }

    /** [key] goes with its entry and row (a copy that failed). On IO. */
    override fun remove(key: String) {
        post {
            streams.remove(key)
            readTo.remove(key)
            runCatching { cache.removeResource(key) }
        }
    }

    /** Every key of [trackId], of every account, goes with its entry and row (a download now holds the track). On IO. */
    fun removeTrack(trackId: String) {
        post {
            runCatching { cache.keys.filter { CacheQuality.parse(it)?.trackId == trackId } }.getOrDefault(emptyList()).forEach {
                streams.remove(it)
                readTo.remove(it)
                runCatching { cache.removeResource(it) }
            }
            index.removeIf { it.trackId == trackId }
            tracks?.deleteTrack(trackId)
        }
    }

    /** Track ids a download took while a player had one of their keys open: dropped when it lets the key go. */
    private val dropWhenClosed = ConcurrentHashMap.newKeySet<String>()

    override fun dropTrack(trackId: String) {
        dropWhenClosed += trackId
        post { dropKeysOf(trackId) }
    }

    /**
     * On IO: the keys of [trackId] that no player has open go with their entry and row; with one left open the track waits
     * in [dropWhenClosed] (the playing track keeps reading its bytes to the end: it never loses them under the player).
     */
    private fun dropKeysOf(trackId: String) {
        val keys = runCatching { cache.keys.filter { CacheQuality.parse(it)?.trackId == trackId } }.getOrDefault(emptyList())
        var open = false
        for (key in keys) {
            if (openKeys.containsKey(key)) {
                open = true
                continue
            }
            streams.remove(key)
            readTo.remove(key)
            runCatching { cache.removeResource(key) }
        }
        if (open) return
        dropWhenClosed -= trackId
        index.removeIf { it.trackId == trackId }
        tracks?.deleteTrack(trackId)
        if (keys.isNotEmpty()) onIndex("dropped track $trackId: a download holds it")
    }

    /**
     * Room for [expectedBytes] more within the limit, without giving up what is ahead: played tracks go first, then unplayed
     * ones that are not upcoming ([keep] are the keeper's upcoming `account|track|` prefixes, beyond the protected ones the
     * controller pushed). False when only the upcoming are left. Takes the cache's lock: not for the main thread.
     */
    fun makeRoomAhead(expectedBytes: Long, keep: Set<String>): Boolean = evictor.makeRoom(cache, expectedBytes, keep)

    /** The cache is within its limit now (after a write ahead). */
    fun fitsLimit(): Boolean = evictor.fits(0L)

    /** The index is built: nothing is saved ahead before, it would not know what it holds. */
    val indexReady: Boolean get() = index.loaded

    /** Ticks when the set of complete cached tracks changes (5a-6): a row greyed offline asks [hasPlayable] again. In memory only. */
    val version: kotlinx.coroutines.flow.StateFlow<Int> get() = index.version

    /**
     * The free-space floor: a track is saved ahead only while [expectedBytes] more would leave [MIN_FREE_BYTES] free,
     * at every cache size. The track being played still fills its own entry. Not for the main thread (it asks the disk).
     */
    fun hasRoomAhead(expectedBytes: Long): Boolean {
        val free = runCatching { freeBytes() }.getOrDefault(Long.MAX_VALUE)
        val room = free - expectedBytes >= MIN_FREE_BYTES
        if (!room) onIndex("not saved ahead: ${free / MB} MB free, about ${expectedBytes / MB} MB wanted, ${MIN_FREE_BYTES / MB} MB are kept free")
        return room
    }

    /** What saving [stream] takes: its duration at its bitrate, else an average track. */
    fun expectedBytes(stream: ResolvedStream): Long {
        val kbps = stream.quality?.bitrateKbps?.takeIf { it > 0 }
        val ms = stream.durationMs?.takeIf { it > 0 }
        return if (kbps != null && ms != null) kbps * BYTES_PER_KBPS_SECOND * ms / MS_PER_SECOND else AVERAGE_TRACK_BYTES
    }

    /** Tests: waits for the index and row writes queued so far, and for the ones those queue (a removal's row delete). */
    internal fun awaitIdle() = repeat(IDLE_ROUNDS) { runBlocking(indexDispatcher) {} }

    /** The last stream seen for a key: a track whose bytes are all on disk plays from it with no fresh link. */
    private val streams = ConcurrentHashMap<String, ResolvedStream>()

    override fun rememberedStream(key: String): ResolvedStream? = streams[key]

    override fun storedStream(key: String): ResolvedStream? = streams[key] ?: run {
        val stored = runCatching { cache.getContentMetadata(key).get(META_STREAM, null as String?) }.getOrNull()
        stored?.let { StoredStream.decode(it, key) }?.also { streams[key] = it }
    }

    /** Told the key each time a track is handed out from disk with no link (the journal's `CACHE offline start`). */
    @Volatile
    var onOfflineStart: ((key: String) -> Unit)? = null

    /**
     * Also written into the entry's own metadata in the cache's database, so it outlives the process and goes with the
     * entry when it is evicted or cleared (the metadata of a key is dropped with its last byte). Headers are not kept:
     * they may carry a token, and a stream that needs them is rebuilt by its resolver.
     */
    override fun remember(stream: ResolvedStream) {
        val key = stream.cacheKey ?: return
        if (stream.localFile) return
        streams[key] = stream
        if (!enabled || stream.headers.isNotEmpty()) return
        runCatching {
            cache.applyContentMetadataMutations(
                key,
                ContentMetadataMutations().set(META_STREAM, StoredStream.encode(stream))
            )
        }
    }

    /** How far into each key the players have read (the furthest byte). */
    private val readTo = ConcurrentHashMap<String, Long>()

    /**
     * The share of a converted stream's download on disk, 0..1 (canvas 5e) — its size is known only at its end:
     * estimated from the bytes a player read of [key] for the [bufferedMs] it has loaded, over the track's
     * [durationMs]. 1 once complete; 0 with nothing to go by yet (no percent shown).
     */
    fun downloadShare(key: String, bufferedMs: Long, durationMs: Long): Float {
        if (isComplete(key) || progressive.isComplete(key)) return 1f
        return estimateShare(readTo[key] ?: 0L, bufferedMs, durationMs, progressive.written(key))
    }

    /** Bytes kept on disk now: the cache and the converted streams being downloaded. */
    val usedBytes: Long get() = cache.cacheSpace + progressive.partsBytes

    /** Every byte of [key] is on disk (its length known from a full write). */
    fun isComplete(key: String): Boolean = completeUnder(key)

    private fun completeUnder(key: String): Boolean {
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        return length > 0L && cache.isCached(key, 0L, length)
    }

    override fun openComplete(key: String): InputStream? {
        // A complete part not imported (yet, or ever: larger than the cache, the cache off) — else the cache entry
        progressive.openComplete(key)?.let { return it }
        if (!enabled || !completeUnder(key)) return null
        // Cache only: a span evicted meanwhile fails the read rather than reaching any network
        val source = CacheDataSource(cache, null)
        val spec = DataSpec.Builder().setUri(("cache:///" + Uri.encode(key)).toUri()).setKey(key).build()
        return DataSourceInputStream(source, spec).apply { open() }
    }

    /** Journal lines of the converted streams' downloads and imports (`CACHE progressive …`), by key. */
    @Volatile
    var onProgressive: (key: String, detail: String) -> Unit = { _, _ -> }
        set(value) {
            field = value
            progressive.journal = value
        }

    /** A whole stream fetched into [part] (the keeper's converted tracks) goes into the cache under its key: [importPart] with no reader. */
    internal fun importWhole(stream: ResolvedStream, part: File, length: Long): Boolean = importPart(stream, part, length) { }

    /**
     * A file that was a download goes into the cache (docs/downloads.md, GC: an implicit loss), as the bytes the network sent:
     * [file] is plain, complete and was fetched as [quality] (`codec-bitrate` or `direct` …) of [trackId]; it is kept under
     * [account]'s key, with what the track is. Never a Yandex FLAC (the caller's rule: that file's key is null). A copy, so
     * the download file stays for the caller to delete. Not with the cache off or smaller than the file; false then, and
     * when the write fails. The entry carries a stream with no decryption and no link of its own: it plays from the cache.
     * Takes the cache's lock: on IO, never the main thread.
     */
    fun importExisting(account: String, trackId: String, quality: String, file: File, snapshot: TrackSnapshot?): Boolean {
        val key = key(account, trackId, quality)
        val parsed = quality.substringBefore(':').let { base ->
            val dash = base.lastIndexOf('-')
            val kbps = if (dash > 0) base.substring(dash + 1).toIntOrNull() else null
            if (kbps != null) StreamQuality(base.substring(0, dash), kbps) else null
        }
        snapshot?.let { setSnapshot(account, trackId, it) }
        val stream = ResolvedStream(uri = IMPORTED_URI + Uri.encode(trackId), quality = parsed, cacheKey = key)
        return importPart(stream, file, file.length()) { }
    }

    /**
     * A converted stream's complete [part] goes into the cache under its key (one writer, its length known), with the
     * stream kept beside it for offline starts. Not with the cache off, nor when it is larger than the whole cache.
     */
    private fun importPart(stream: ResolvedStream, part: File, length: Long, onCancel: (() -> Unit) -> Unit): Boolean {
        val key = stream.cacheKey ?: return false
        if (!enabled) {
            onProgressive(key, "not imported: the cache is off")
            return false
        }
        if (length > maxBytes) {
            onProgressive(key, "not imported: larger than the cache")
            return false
        }
        // Whatever an older build streamed under the key goes first: it is another transcode's bytes
        runCatching { cache.removeResource(key) }
        val spec = DataSpec.Builder().setUri(Uri.fromFile(part)).setKey(key).build()
        val writer = CacheWriter(CacheDataSource(cache, FileDataSource(), CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR), spec, null, null)
        onCancel { writer.cancel() }
        val error = runCatching { writer.cache() }.exceptionOrNull()
        val ok = error == null && completeUnder(key)
        if (ok) remember(stream)
        onProgressive(key, if (ok) "imported" else "not imported: ${error?.message ?: "incomplete"}")
        return ok
    }

    /**
     * Once at startup (D91): the playing tracks' copies of older builds (`#copy`) and the partial entries of streams
     * sent with no length go — neither can ever be completed. A partial entry of a stream with a length (an original)
     * stays: it resumes by byte range.
     */
    fun dropStaleEntries() {
        runCatching { cache.keys.toList() }.getOrDefault(emptyList()).forEach { key ->
            val length = runCatching { ContentMetadata.getContentLength(cache.getContentMetadata(key)) }.getOrDefault(C.LENGTH_UNSET.toLong())
            if (key.endsWith(OLD_COPY_SUFFIX) || length == C.LENGTH_UNSET.toLong()) runCatching { cache.removeResource(key) }
        }
    }

    /**
     * A stream for a track whose bytes are all on disk, for when no fresh link can be had (offline): its key is
     * what finds the bytes, so the old link is never fetched. [keyPrefix] is "account|track|".
     */
    override fun completeStreamFor(keyPrefix: String): ResolvedStream? {
        if (!enabled) return null
        val found = streams.entries.firstOrNull { it.key.startsWith(keyPrefix) && isComplete(it.key) }?.value
            ?: run {
                // After a restart: what was kept with the entry in the cache's database
                val keys = runCatching { cache.keys.filter { it.startsWith(keyPrefix) } }.getOrDefault(emptyList())
                keys.firstNotNullOfOrNull { key -> if (isComplete(key)) storedStream(key) else null }
            }
        found?.cacheKey?.let { key -> onOfflineStart?.invoke(key) }
        return found
    }

    /** Every entry of [account] goes (sign-out): its downloads first, then its bytes and what was kept with them. */
    fun removeAccount(account: String) {
        val prefix = "$account|"
        progressive.cancelAll(prefix)
        streams.keys.removeIf { it.startsWith(prefix) }
        readTo.keys.removeIf { it.startsWith(prefix) }
        runCatching { cache.keys.filter { it.startsWith(prefix) } }.getOrDefault(emptyList())
            .forEach { runCatching { cache.removeResource(it) } }
        index.removeIf { it.account == account }
        post { tracks?.deleteAccount(account) }
    }

    /**
     * What is on disk of a track, whatever link it came by ([keyPrefix] = "account|track|"): all of it, its start
     * ([START_BYTES] or more from byte 0 — a skip to it sounds at once), or nothing usable.
     */
    fun cachedState(keyPrefix: String): CachedState {
        // A converted stream's download counts too (D91): complete, or with its start written
        val (downloaded, downloading) = progressive.progressOf(keyPrefix)
        if (downloaded) return CachedState.COMPLETE
        if (!enabled) return if (downloading >= START_BYTES) CachedState.START else CachedState.NONE
        val keys = runCatching { cache.keys.filter { it.startsWith(keyPrefix) } }.getOrDefault(emptyList())
        if (keys.any { isComplete(it) }) return CachedState.COMPLETE
        val start = keys.maxOfOrNull { runCatching { cache.getCachedLength(it, 0L, Long.MAX_VALUE) }.getOrDefault(0L) } ?: 0L
        return if (maxOf(start, downloading) >= START_BYTES) CachedState.START else CachedState.NONE
    }

    enum class CachedState { NONE, START, COMPLETE }

    fun clear() {
        progressive.cancelAll()
        streams.clear()
        readTo.clear()
        cache.keys.toList().forEach { runCatching { cache.removeResource(it) } }
        index.clear()
        post { tracks?.deleteAllCache() }
    }

    /**
     * Wraps [upstream]. A network request with a cache key: (1) all of it in the cache → read from there, seekable;
     * (2) a converted stream ([ProgressiveDownloads.register]) → its growing file ([GrowingFileSource], D91); (3) else
     * through the cache, filling it as it goes — and one that turns out to have no length at its start (the probe
     * missed) becomes (2). One without a key (a copy on the device, radio) goes straight to [upstream].
     */
    fun wrap(upstream: DataSource.Factory): DataSource.Factory = DataSource.Factory { Switch(upstream.createDataSource()) }

    /** A cache data source over [upstream] for a full write ([NextTrackCacher]). */
    fun writingSource(upstream: DataSource): CacheDataSource =
        CacheDataSource(cache, upstream, CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    private inner class Switch(private val upstream: DataSource) : DataSource {
        private val cached = CacheDataSource(cache, upstream, CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        private var active: DataSource = upstream

        /** The key being read and where the read is now (absolute), for [downloadShare]. */
        private var key: String? = null
        private var at = 0L

        /** The key counted in [openKeys] for this source, so that [close] gives it back once. */
        private var held: String? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val k = dataSpec.key
            at = dataSpec.position
            key = null
            if (k == null || !dataSpec.uri.scheme.isNetwork()) {
                active = upstream
                return upstream.open(dataSpec)
            }
            key = k
            if (held != k) {
                held?.let { playerClosed(it) }
                playerOpened(k)
                held = k
            }
            if (enabled && completeUnder(k)) {
                active = cached
                return cached.open(dataSpec)
            }
            if (progressive.isProgressive(k)) openGrowing(k, dataSpec)?.let { return it }
            if (enabled && completeUnder(k)) { // imported meanwhile
                active = cached
                return cached.open(dataSpec)
            }
            active = if (enabled) cached else upstream
            val length = active.open(dataSpec)
            if (length != C.LENGTH_UNSET.toLong() || dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) return length
            // No length at its start: a conversion the probe did not see. One wasted request; from now on route 2
            try {
                active.close()
            } finally {
                active = upstream
            }
            if (enabled) runCatching { cache.removeResource(k) }
            progressive.register(ResolvedStream(dataSpec.uri.toString(), cacheKey = k, progressive = true))
            onProgressive(k, "no length at its start: downloaded whole")
            return openGrowing(k, dataSpec) ?: throw java.io.IOException("progressive stream $k could not be opened")
        }

        private fun openGrowing(k: String, dataSpec: DataSpec): Long? {
            val reader = progressive.attach(k, dataSpec.uri.toString()) ?: return null
            val source = GrowingFileSource(reader, dataSpec.uri)
            active = source
            return try {
                source.open(dataSpec)
            } catch (e: java.io.IOException) {
                source.close()
                active = upstream
                throw e
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = active.read(buffer, offset, length)
            val k = key
            if (n > 0 && k != null) {
                at += n
                readTo.merge(k, at, ::maxOf)
            }
            return n
        }

        override fun getUri(): Uri? = active.uri

        override fun getResponseHeaders(): Map<String, List<String>> = active.responseHeaders

        override fun close() {
            try {
                active.close()
            } finally {
                active = upstream
                held?.let { playerClosed(it) }
                held = null
            }
        }
    }

    /**
     * Gives up whole tracks, never a piece of one, with a limit that can change while the app runs (Media3's own
     * evictor takes it once, at construction): in the order of [EvictionPolicy]. [maxBytes] 0 keeps nothing; the maximum
     * keeps everything. It runs on the writing thread (a loader, a [CacheWriter]) under the cache's lock, as before, and
     * never on the main thread: what it learns for the index it hands to [EvictionContext] to queue.
     */
    internal class Evictor(@Volatile var maxBytes: Long, private val now: () -> Long = System::currentTimeMillis) : CacheEvictor {
        @Volatile
        var context: EvictionContext = EvictionContext.NONE

        /** Per key: its bytes on disk and when a span of it was last touched. */
        private val stats = HashMap<String, EvictionPolicy.KeyStat>()

        /** Per key: when a write to it last began or ended. */
        private val wrote = HashMap<String, Long>()
        private var size = 0L

        /** The first spans are added while the cache scans its directory: nothing is asked of the index until it is done. */
        @Volatile
        private var ready = false

        override fun requiresCacheSpanTouches(): Boolean = true
        override fun onCacheInitialized() {
            ready = true
        }

        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
            synchronized(this) { wrote[key] = now() }
            if (length != C_LENGTH_UNSET) evict(cache, length, key)
        }

        @Synchronized
        override fun onSpanAdded(cache: Cache, span: CacheSpan) {
            val old = stats[span.key]
            stats[span.key] = EvictionPolicy.KeyStat((old?.bytes ?: 0L) + span.length, maxOf(old?.touched ?: 0L, span.lastTouchTimestamp))
            size += span.length
            if (ready) wrote[span.key] = now()
            evict(cache, 0L, span.key)
            if (ready) context.spanAdded(span.key)
        }

        @Synchronized
        override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
            val old = stats[span.key]
            if (old != null) {
                size -= span.length
                val left = old.bytes - span.length
                if (left > 0L) {
                    stats[span.key] = old.copy(bytes = left)
                } else {
                    stats.remove(span.key)
                    wrote.remove(span.key)
                }
            }
            context.spanGone(span.key)
        }

        /** A read renews the span (same bytes, a new timestamp): not an eviction, and the track stays in the index. */
        @Synchronized
        override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
            stats[newSpan.key]?.let { stats[newSpan.key] = it.copy(touched = maxOf(it.touched, newSpan.lastTouchTimestamp)) }
        }

        /** A write to [key] began or ended within [withinMs]: it may be the track being cached now. */
        @Synchronized
        fun wroteRecently(key: String, withinMs: Long = WRITE_GRACE_MS): Boolean = wrote[key]?.let { now() - it < withinMs } == true

        /** The cache's lock first, then ours: the order the cache itself calls us in. */
        fun evictNow(cache: Cache) = synchronized(cache) { evict(cache, 0L, null) }

        /**
         * Room for [required] more bytes without a player's stream asking: what the policy gives up goes, never an upcoming
         * track ([keep] adds the keeper's whole upcoming queue to the ones the controller protects). False when it still
         * does not fit.
         */
        fun makeRoom(cache: Cache, required: Long, keep: Set<String>): Boolean = synchronized(cache) {
            evict(cache, required, null, keep)
            fits(required)
        }

        /** [required] more bytes are within the limit now. */
        @Synchronized
        fun fits(required: Long): Boolean = maxBytes == Long.MAX_VALUE || size + required <= maxBytes

        /**
         * Until the cache fits with [required] more bytes: the next track in [EvictionPolicy] order goes whole. The
         * upcoming tracks go only for a stream a player has open ([trigger]) that needs room: the cache cannot refuse
         * its write.
         */
        @Synchronized
        private fun evict(cache: Cache, required: Long, trigger: String?, keep: Set<String> = emptySet()) {
            val limit = maxBytes
            if (limit == Long.MAX_VALUE || size + required <= limit) return
            val ctx = context
            val upcoming = if (keep.isEmpty()) ctx.upcoming() else buildMap {
                putAll(ctx.upcoming())
                keep.forEach { putIfAbsent(it, Int.MAX_VALUE) }
            }
            val allowUpcoming = trigger != null && ctx.playerHolds(trigger)
            val tried = HashSet<String>()
            while (size + required > limit) {
                val victim = EvictionPolicy.pick(stats, ctx::entryOf, ctx::busy, upcoming, allowUpcoming, limit <= 0L, tried) ?: break
                tried += victim.keys
                val before = size
                victim.keys.forEach { runCatching { cache.removeResource(it) } }
                if (size < before) ctx.evicted(victim, before - size)
            }
        }

        private companion object {
            const val C_LENGTH_UNSET = -1L

            /** A key written this recently and not complete is being cached now: not for the evictor. */
            const val WRITE_GRACE_MS = 30_000L
        }
    }

    /** What the [Evictor] asks of the cache around it: what is known of tracks, what is in use, where to report. */
    internal interface EvictionContext {
        /** The index's one complete copy of `account|track|`, if any. */
        fun entryOf(prefix: String): CachedTrack?

        /** A player has [key] open or just had, or it is being written now. */
        fun busy(key: String): Boolean

        /** The tracks ahead of the cursor, by `account|track|`. */
        fun upcoming(): Map<String, Int>

        /** A player has [key] open or just had (not a writer of the keeper's). */
        fun playerHolds(key: String): Boolean

        /** A span of [key] was added: it may be complete now. */
        fun spanAdded(key: String)

        /** A span of [key] went: its entry is stale. */
        fun spanGone(key: String)

        /** [victim] went to make room, [bytes] in all. */
        fun evicted(victim: EvictionPolicy.Victim, bytes: Long)

        companion object {
            val NONE = object : EvictionContext {
                override fun entryOf(prefix: String): CachedTrack? = null
                override fun busy(key: String) = false
                override fun upcoming(): Map<String, Int> = emptyMap()
                override fun playerHolds(key: String) = false
                override fun spanAdded(key: String) = Unit
                override fun spanGone(key: String) = Unit
                override fun evicted(victim: EvictionPolicy.Victim, bytes: Long) = Unit
            }
        }
    }

    companion object {
        private const val KB = 1024L

        /** The link kept with an entry made from a file: the bytes are all in the cache, so it is never requested. */
        private const val IMPORTED_URI = "https://imported.yamp.invalid/"
        private const val MB = 1024L * 1024L

        /** Saving ahead stops when it would leave less than this free, at every cache size (D-A as revised, 2026-12-01). */
        const val MIN_FREE_BYTES = 1024L * MB

        /** What a track takes when neither its length nor its bitrate is known. */
        const val AVERAGE_TRACK_BYTES = 5L * MB

        /** The last keys a player opened that are kept as the playing and the next track. */
        private const val RECENT_KEYS = 3

        /** How many tracks' play time and snapshot wait for their entry ([Told]): the keeper tells one for every track it saves ahead. */
        private const val TOLD_TRACKS = 256
        private const val IDLE_ROUNDS = 3
        private const val BYTES_PER_KBPS_SECOND = 125L
        private const val MS_PER_SECOND = 1000L
        private const val NANOS_PER_MS = 1_000_000L

        /** The limit in bytes of a size setting: 0 is off, [SettingsRepository.UNLIMITED_CACHE_MB] has no limit. */
        fun bytesOf(mb: Int): Long = if (mb == SettingsRepository.UNLIMITED_CACHE_MB) Long.MAX_VALUE else mb.coerceAtLeast(0) * MB

        /**
         * The cache lives in the app's files (not `cacheDir`: the system would wipe it under storage pressure).
         * It opens with no limit: the cache evicts each span it finds as it initializes, so a limit below what is
         * on disk would trim the cache before the setting is read; the setting then applies its size ([maxBytes]).
         */
        fun create(
            context: Context,
            maxMb: Int = SettingsRepository.UNLIMITED_CACHE_MB,
            dir: File = PlaybackCacheMigration.streamCacheDir(context),
            tracks: StoredTrackDao? = null
        ): StreamCache = createWithLimit(context, bytesOf(maxMb), dir, File(context.cacheDir, "stream_parts"), tracks = tracks)

        internal fun createWithLimit(
            context: Context,
            maxBytes: Long,
            dir: File,
            partsDir: File = File(dir.path + "_parts"),
            downloadSource: DataSource.Factory? = null,
            tracks: StoredTrackDao? = null,
            indexDispatcher: CoroutineDispatcher = defaultIndexDispatcher(),
            clock: () -> Long = System::currentTimeMillis,
            freeBytes: (() -> Long)? = null
        ): StreamCache {
            val evictor = Evictor(maxBytes, clock)
            val cache = SimpleCache(dir, evictor, StandaloneDatabaseProvider(context))
            return StreamCache(
                cache, evictor, partsDir, downloadSource ?: defaultDownloadSource(), dir, tracks, indexDispatcher, clock,
                freeBytes ?: { freeSpaceOf(dir) }
            )
        }

        /** What is really free on the volume of [dir] (not what the system could clear): the floor protects the user's own space. */
        @android.annotation.SuppressLint("UsableSpace")
        private fun freeSpaceOf(dir: File?): Long = dir?.usableSpace ?: Long.MAX_VALUE

        private fun defaultDownloadSource(): DataSource.Factory = EncrawDataSourceFactory.httpFactory(PlaybackBuffering.DOWNLOAD_READ_TIMEOUT_MS)

        /** The index and its rows are written one task at a time on IO. */
        private fun defaultIndexDispatcher(): CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

        /** The key for [trackId] of [account] in one quality: the same three always give the same key (D86). */
        fun key(account: String?, trackId: String, quality: String): String = "${account ?: "none"}|$trackId|$quality"

        /** What the playing track's disk copy of older builds (before D91) was kept under: dropped at startup. */
        private const val OLD_COPY_SUFFIX = "#copy"

        /** The start of every key of [trackId] of [account], whatever the quality. */
        fun keyPrefix(account: String?, trackId: String): String = "${account ?: "none"}|$trackId|"

        /** About 15 s of a 256 kbps stream: enough on disk for a skip to the track to start at once. */
        const val START_BYTES = 512L * 1024L

        /** The metadata name under which the stream of an entry is kept (a JSON string). */
        internal const val META_STREAM = "yamp-stream"

        private fun String?.isNetwork(): Boolean = this == "http" || this == "https"

        /**
         * [written] bytes of a file whose size is estimated from [readBytes] read for [bufferedMs] of sound, over
         * [durationMs]; 0 with nothing to go by, at most [MAX_ESTIMATE] (only a complete file is 1).
         */
        fun estimateShare(readBytes: Long, bufferedMs: Long, durationMs: Long, written: Long): Float {
            if (readBytes <= 0L || bufferedMs <= 0L || durationMs <= 0L) return 0f
            val total = readBytes.toDouble() / bufferedMs * durationMs
            return (maxOf(written, readBytes) / total).coerceIn(0.0, MAX_ESTIMATE).toFloat()
        }

        private const val MAX_ESTIMATE = 0.99
    }
}
