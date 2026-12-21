package org.tegro.yamp.data.network

import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import org.tegro.yamp.data.cache.DownloadHold
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.cache.MovedFile
import org.tegro.yamp.data.cache.StoredTrackEntity
import org.tegro.yamp.data.download.CardStorage
import org.tegro.yamp.data.download.DownloadIndex
import org.tegro.yamp.data.download.PlayingTracks
import org.tegro.yamp.data.download.inMemoryDownloadIndex
import org.tegro.yamp.data.player.TrackSnapshot
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

data class DownloadProgressInfo(
    val current: Int,
    val total: Int,
    val currentTrackTitle: String = "",
    val currentArtistName: String = "",
    val percent: Float = if (total > 0) current.toFloat() / total else 0f
)

@Singleton
class TrackDownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    /** Null in tests that do not need the card. */
    private val card: CardStorage? = null,
    /** The per-account clients a download is fetched through (D60); null in tests: the shared client. */
    private val clients: YandexClients? = null,
    /** What the stream cache holds whole (D91): a converted track played to its end is copied, not fetched again. */
    private val cachedStreams: org.tegro.yamp.data.player.CachedStreams? = null,
    /** What is downloaded, why and where (5a-6): the sets below read it. Built in memory where there is no Hilt (tests). */
    private val index: DownloadIndex = inMemoryDownloadIndex(context),
    /** The tracks the player has open or is about to open: a move never takes their file from under it. */
    private val playing: PlayingTracks = PlayingTracks.None,
    /** Asked for a cover run (5c-2) once a file is recorded: an enqueue only. Null in tests. */
    private val coverSync: org.tegro.yamp.data.download.CoverSyncScheduler? = null
) {
    private val tracksDir = File(context.filesDir, "tracks").apply {
        if (!exists()) mkdirs()
    }

    /** The card's folder while a card is in; its files are encrypted ("<id>.enc"). */
    private fun cardDir(): File? = card?.cardTracksDir()

    private fun internalFile(trackId: String) = File(tracksDir, "$trackId.mp3")
    private fun cardFile(dir: File, trackId: String) = File(dir, "$trackId.${CardStorage.EXTENSION}")

    /** True when new downloads go to the card: chosen in the settings, and the card is in and usable. */
    private suspend fun downloadsToCard(): Boolean = card != null && card.wantedNow() && card.cardUsable

    /** The tracks that are downloaded and readable now, from the index (no directory scan). */
    val downloadedTrackIds = index.downloadedIds

    /** Σ bytes of those files. */
    val cacheSizeBytes = index.sizeBytes

    private val _downloadProgress = MutableStateFlow<DownloadProgressInfo?>(null)
    val downloadProgress = _downloadProgress.asStateFlow()

    /** The codec and bitrate of each downloaded file, from its `.quality` sidecar: read once per file when the index loads it. */
    private val savedQualities = java.util.concurrent.ConcurrentHashMap<String, TrackPreloadManager.StreamQuality>()

    init {
        index.onLoaded = ::loadQualities
        index.start()
    }

    /** Re-reads the index (the card was put in or taken out). Blocking: call it on IO. */
    fun refresh() = index.reload()

    private fun loadQualities(rows: List<StoredTrackEntity>) {
        val present = rows.associateBy { it.trackId }
        savedQualities.keys.removeIf { it !in present }
        for ((id, row) in present) {
            if (savedQualities.containsKey(id)) continue
            val dir = if (row.location == Downloads.CARD) cardDir() else tracksDir
            readQuality(dir, id)?.let { savedQualities[id] = it }
        }
    }

    private fun readQuality(dir: File?, trackId: String): TrackPreloadManager.StreamQuality? {
        if (dir == null) return null
        return runCatching {
            val (codec, kbps) = File(dir, "$trackId.quality").readText().split(':')
            TrackPreloadManager.StreamQuality(codec, kbps.trim().toInt())
        }.getOrNull()
    }

    /** The internal storage's folder and the card's, for the backfill that adopts files the index does not know. */
    internal fun folders(): List<Pair<String, File>> =
        listOf(Downloads.INTERNAL to tracksDir) + listOfNotNull(cardDir()?.let { Downloads.CARD to it })

    /** The quality sidecar of a file in [location], for the backfill. */
    internal fun qualityIn(location: String, trackId: String): TrackPreloadManager.StreamQuality? =
        readQuality(if (location == Downloads.CARD) cardDir() else tracksDir, trackId)

    /** The plain bytes of the file of [trackId] to copy from: the file itself, or on the card a decrypted temporary one. */
    internal fun plainFile(trackId: String): Pair<File, () -> Unit>? {
        val file = getLocalTrackFile(trackId) ?: return null
        if (file.extension != CardStorage.EXTENSION) return file to {}
        val key = card?.key() ?: return null
        val temp = File(tracksDir, "$trackId.import.tmp")
        return try {
            CardStorage.decryptingStream(key, file).use { input -> FileOutputStream(temp).use { input.copyTo(it) } }
            temp to { temp.delete(); Unit }
        } catch (e: java.io.IOException) {
            android.util.Log.w("TrackDownloadManager", "Could not read $trackId from the card", e)
            temp.delete()
            null
        }
    }

    /**
     * Leftover temporary files of a download the previous process did not finish (names only, no scan of the tracks). Only the
     * ones untouched for a while: this runs beside the first downloads of the new process, whose temp files are fresh.
     */
    internal fun deleteLeftoverTemps() {
        val stale = System.currentTimeMillis() - STALE_TEMP_MS
        for (dir in listOfNotNull(tracksDir, cardDir())) {
            dir.list()?.filter { it.endsWith(".tmp") }?.map { File(dir, it) }?.filter { it.lastModified() < stale }?.forEach { it.delete() }
        }
    }

    fun setDownloadProgress(progress: DownloadProgressInfo?) {
        _downloadProgress.value = progress
    }

    /** Unassigned legacy files stay on disk but are not playable until the index has a real download. */
    fun getLocalTrackFile(trackId: String): File? = if (index.isDownloaded(trackId)) physicalFile(trackId) else null

    private fun physicalFile(trackId: String): File? {
        val file = internalFile(trackId)
        if (file.exists() && file.length() > 0) return file
        val onCard = cardDir()?.let { cardFile(it, trackId) }
        if (onCard != null && onCard.exists() && onCard.length() > 0) return onCard
        // Listed as downloaded, but not there: the card went without the system saying so. The list is read
        // again, so the track counts as not downloaded and plays from the network (upstream Н2).
        if (index.isDownloaded(trackId)) index.fileMissing(trackId)
        return null
    }

    fun isTrackDownloaded(trackId: String): Boolean {
        return getLocalTrackFile(trackId) != null
    }

    /** Free bytes where the next download goes: the card when the setting says so and it is in, else the device's own storage. */
    suspend fun freeBytes(): Long = withContext(Dispatchers.IO) {
        val dir = if (downloadsToCard()) cardDir() ?: tracksDir else tracksDir
        runCatching { android.os.StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
    }

    /** Main-thread friendly check against the in-memory index (no disk access). */
    fun isKnownDownloaded(trackId: String): Boolean = index.isDownloaded(trackId)

    /** Codec and bitrate a downloaded file was saved in; null for files from before 1.6 (the best MP3 then). */
    fun downloadedQuality(trackId: String): TrackPreloadManager.StreamQuality? {
        index.awaitLoaded()
        return savedQualities[trackId]
    }

    /** The accounts a Jellyfin track was downloaded for (its origins' accounts); empty for a Yandex track. From memory. */
    fun ownersOf(trackId: String): Set<String> = index.ownersOf(trackId)

    /**
     * The songs [account]'s items hold that are on the device, its likes item apart: what the Downloaded page lists beside the
     * liked songs, for the Library row's count. From memory.
     */
    fun itemTracksOf(account: String): Set<String> {
        val onDevice = index.downloadedIds.value
        return index.itemTracksOf(account).filterTo(HashSet()) { it in onDevice }
    }

    /** Ticks when the rows changed (an item came, went or moved a song): the sets above are read again. */
    val itemsChanged: kotlinx.coroutines.flow.Flow<Unit> get() = index.origins.map { }

    /**
     * Saves the track for offline listening. With [replace] an existing copy is swapped for the new one
     * only once the new file is complete (a better quality), so the track stays playable meanwhile.
     * The file keeps the `.mp3` name whatever the codec: the player detects the format from its content.
     */
    suspend fun downloadTrack(
        trackId: String,
        url: String,
        quality: TrackPreloadManager.StreamQuality? = null,
        replace: Boolean = false,
        /** The account the link was resolved under: its client fetches the file. */
        account: AccountId? = null,
        /**
         * Headers for this URL alone (Jellyfin's auth, gap b): the file is then fetched through [http] with redirects
         * off, so they never reach another host.
         */
        headers: Map<String, String> = emptyMap(),
        http: OkHttpClient? = null,
        /** The Jellyfin account whose favourites hold this file: its reason for it (docs/downloads.md), written with the row. */
        owner: AccountId? = null,
        /** The Yandex accounts whose likes hold this file: their reasons for it, written with the row. */
        likedBy: List<AccountId> = emptyList(),
        /** What the track is, for the row (offline display); the file's id stands in until a sync fills it. */
        snapshot: TrackSnapshot? = null,
        /**
         * The stream key the bytes come as, `account|track|quality`: written to the row only for a file that may later move
         * into the Playback cache (Yandex MP3 / AAC, Jellyfin). Never for a FLAC from Yandex, whatever the caller says.
         */
        storedKey: String? = null,
        /**
         * The stream cache key the bytes of [url] are kept under once played whole (a Jellyfin conversion, D91): when all
         * of them are on disk the file is copied from there, with no request.
         */
        cacheKey: String? = null,
        /**
         * Asked once the bytes are in the temporary file, before the rename: false (the item was removed meanwhile and nothing
         * else wants the file) discards them and saves nothing (user, 2026-12-09: Remove discards the file in progress).
         */
        stillWanted: suspend () -> Boolean = { true }
    ): Boolean {
        // One download per track: several jobs may want it at once (all liked, the like just given, a playlist,
        // the quality upgrade), and they would write the same temporary file together. The others wait and
        // find the finished file.
        // The locks stay in the map: dropping one while a job is about to take it would let two in again
        return trackLocks.getOrPut(trackId) { Mutex() }.withLock {
            val fetch = Fetch(url, quality, account, headers, http, cacheKey)
            downloadNow(trackId, fetch, replace, stillWanted).also { ok ->
                if (ok) {
                    record(trackId, fetch, snapshot, owner, likedBy, account, storedKey)
                    coverSync?.request(org.tegro.yamp.data.download.CoverSyncWhy.AFTER_DOWNLOAD)
                }
                // A track is never both downloaded and cached (D-J): the copy it was fetched from is read, then its keys go
                if (ok) runCatching { cachedStreams?.dropTrack(trackId) }
            }
        }
    }

    private val trackLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private class Fetch(
        val url: String,
        val quality: TrackPreloadManager.StreamQuality?,
        val account: AccountId?,
        val headers: Map<String, String>,
        val http: OkHttpClient?,
        val cacheKey: String?
    ) {
        /** The bytes were fetched (or copied) now, not found on the device. */
        var fetched = false

        /** What was fetched is FLAC (by its type or first bytes). */
        var lossless = false
    }

    /**
     * The file is there: its row and its reasons go into the index in one transaction. A file that was already on the device
     * keeps its bytes and key and only gains the reasons; a file fetched now writes the row (and the `.quality` it has).
     */
    private suspend fun record(
        trackId: String,
        fetch: Fetch,
        snapshot: TrackSnapshot?,
        owner: AccountId?,
        likedBy: List<AccountId>,
        account: AccountId?,
        storedKey: String?
    ) = withContext(Dispatchers.IO) {
        val holds = likedBy.map { DownloadHold(it.value, Downloads.LIKES) } +
            listOfNotNull(owner?.let { DownloadHold(it.value, Downloads.FAVOURITES) })
        val track = snapshot?.let { DownloadTrack(trackId, it.ref, it.title.ifEmpty { trackId }, it.artist, it.album, it.coverUrl, it.durationMs) }
        if (!fetch.fetched && index.holdFile(trackId, track, holds)) return@withContext
        val file = physicalFile(trackId) ?: return@withContext
        val ref = snapshot?.ref ?: if (owner != null) "jellyfin@${owner.id.substringBefore('/')}:track:$trackId" else "yandex:track:$trackId"
        // A FLAC from Yandex is stored decrypted, not what the server sent: it is never imported into the cache
        val key = storedKey.takeIf { fetch.fetched && !(fetch.lossless && it?.startsWith("yandex:") == true) }
        val row = StoredTrackEntity(
            account = "", trackId = trackId, ref = ref, kind = Downloads.KIND,
            location = if (file.extension == CardStorage.EXTENSION) Downloads.CARD else Downloads.INTERNAL,
            state = Downloads.DONE, bytes = file.length(),
            fetchAccount = (account ?: owner ?: likedBy.singleOrNull())?.value,
            title = snapshot?.title?.ifEmpty { null } ?: trackId, artist = snapshot?.artist.orEmpty(), album = snapshot?.album,
            coverUrl = snapshot?.coverUrl, durationMs = snapshot?.durationMs, cacheKey = key, updatedAt = System.currentTimeMillis()
        )
        index.recordFile(row, holds)
    }

    /**
     * The copy loop of a download: one thread, in the background class, so a file being written never competes with the
     * player's own reads and the keeper's writes for the CPU or the disk queue (docs/downloads.md, "Not starving playback").
     */
    private val copyDispatcher: kotlinx.coroutines.CoroutineDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            task.run()
        }, "yamp-download").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private suspend fun downloadNow(trackId: String, fetch: Fetch, replace: Boolean, stillWanted: suspend () -> Boolean): Boolean = withContext(copyDispatcher) {
        val url = fetch.url
        var quality = fetch.quality
        if (!replace && isTrackDownloaded(trackId)) return@withContext true
        // A legacy file can acquire its first real holder after startup. Only Yandex has shared catalogue IDs.
        if (!replace && fetch.account?.provider == Provider.YANDEX && canAdopt(trackId, fetch.account)) {
            return@withContext stillWanted()
        }

        val toCard = downloadsToCard()
        val key = if (toCard) card?.key() else null
        val dir = if (toCard && key != null) cardDir() ?: tracksDir else tracksDir
        val encrypted = dir != tracksDir
        val file = if (encrypted) cardFile(dir, trackId) else internalFile(trackId)
        val tempFile = File(dir, "$trackId.tmp")

        val encrawKey = if (url.contains("#encraw_key=")) {
            url.substringAfter("#encraw_key=").takeIf { it.isNotBlank() }
        } else null
        val cleanUrl = if (encrawKey != null) url.substringBefore("#encraw_key=") else url

        try {
            // A conversion played whole is on disk already (D91): copied from there, else fetched
            val flac = copyFromCache(fetch.cacheKey, tempFile, encrypted, key)
                ?: fetchInto(cleanUrl, fetch, tempFile, encrawKey, encrypted, key)
            if (flac == null) {
                tempFile.delete()
                return@withContext false
            }
            if (!stillWanted()) {
                android.util.Log.i("TrackDownloadManager", "Discarded $trackId: removed while it was fetched")
                tempFile.delete()
                return@withContext false
            }
            fetch.fetched = true
            fetch.lossless = flac
            if (quality == null && flac) quality = TrackPreloadManager.StreamQuality("flac", 0)

            // Rename after successful download
            if (file.exists()) file.delete()
            val renamed = tempFile.renameTo(file)
            if (!renamed) {
                tempFile.copyTo(file, overwrite = true)
                tempFile.delete()
            }
            val qualityFile = File(dir, "$trackId.quality")
            val saved = quality
            if (saved != null) qualityFile.writeText("${saved.codec}:${saved.bitrateKbps}") else qualityFile.delete()
            if (saved != null) savedQualities[trackId] = saved else savedQualities.remove(trackId)
            // A replaced copy in the other place goes, so a track is never kept twice
            removeOtherCopy(trackId, keep = file)
            return@withContext true
        } catch (e: kotlinx.coroutines.CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            android.util.Log.w("TrackDownloadManager", "Download failed", e)
            tempFile.delete()
            return@withContext false
        }
    }

    /**
     * The whole stream under [cacheKey] into [tempFile] (D91, decision 4): a converted track played to its end is on
     * disk already. Null when it is not all there, or the copy broke (then it is fetched as usual); else whether it is
     * FLAC (by its first bytes: FLAC in Ogg, or plain FLAC).
     */
    private fun copyFromCache(cacheKey: String?, tempFile: File, encrypted: Boolean, cardKey: ByteArray?): Boolean? {
        val input = cacheKey?.let { runCatching { cachedStreams?.openComplete(it) }.getOrNull() } ?: return null
        return try {
            val buffered = java.io.BufferedInputStream(input, OGG_HEAD_BYTES.toInt() * 2)
            buffered.mark(OGG_HEAD_BYTES.toInt())
            val head = ByteArray(OGG_HEAD_BYTES.toInt())
            val headLength = buffered.readNBytesCompat(head)
            buffered.reset()
            writeInto(tempFile, buffered, encrypted, cardKey)
            android.util.Log.i("TrackDownloadManager", "Copied ${tempFile.nameWithoutExtension} from the stream cache, no request")
            isFlacHead(head.copyOf(headLength))
        } catch (e: java.io.IOException) {
            android.util.Log.w("TrackDownloadManager", "Copy from the stream cache failed, fetching", e)
            tempFile.delete()
            null
        } finally {
            runCatching { input.close() }
        }
    }

    /** [cleanUrl] into [tempFile]; null when the server did not send it, else whether it is FLAC. */
    private fun fetchInto(cleanUrl: String, fetch: Fetch, tempFile: File, encrawKey: String?, encrypted: Boolean, cardKey: ByteArray?): Boolean? {
        val request = Request.Builder().url(cleanUrl).apply { fetch.headers.forEach { (name, value) -> header(name, value) } }.build()
        val http = when {
            fetch.headers.isNotEmpty() -> (fetch.http ?: okHttpClient).newBuilder().followRedirects(false).followSslRedirects(false).build()
            fetch.http != null -> fetch.http
            clients != null -> clients.http(fetch.account ?: return null)
            else -> okHttpClient
        }
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body
            // A file sent as it is says what it is: a FLAC one must not play in compatible sound (silent)
            val flac = isFlac(body)
            val rawStream = body.byteStream()
            writeInto(tempFile, if (encrawKey != null) EncrawDecryptor.wrapInputStream(rawStream, encrawKey) else rawStream, encrypted, cardKey)
            flac
        }
    }

    /** All of [input] into [tempFile]; on the card written encrypted, the stream itself untouched. */
    private fun writeInto(tempFile: File, input: java.io.InputStream, encrypted: Boolean, cardKey: ByteArray?) {
        FileOutputStream(tempFile).use { fos ->
            val target = if (encrypted && cardKey != null) CardStorage.encrypting(cardKey, fos) else fos
            input.use { source -> target.use { out -> source.copyTo(out) } }
        }
    }

    /**
     * The files of [trackId], wherever they are, and their sidecars (a `.owner` of an older build too). Only for the code that
     * applies the keep rule ([org.tegro.yamp.data.download.DownloadCleanup]): nothing else may delete a download.
     */
    internal suspend fun deleteFiles(trackId: String) = withContext(Dispatchers.IO) {
        for (dir in listOfNotNull(tracksDir, cardDir())) {
            File(dir, "$trackId.quality").delete()
            File(dir, "$trackId.$OWNER_EXTENSION").delete()
            for (file in listOf(internalFile(trackId).takeIf { dir == tracksDir }, cardFile(dir, trackId).takeIf { dir != tracksDir })) {
                if (file != null && file.exists()) file.delete()
            }
        }
        savedQualities.remove(trackId)
        Unit
    }

    /** An `.owner` sidecar of an older build: read once by the backfill, then gone. */
    internal fun deleteOwnerSidecar(trackId: String) {
        File(tracksDir, "$trackId.$OWNER_EXTENSION").delete()
    }

    private suspend fun canAdopt(trackId: String, account: AccountId): Boolean =
        trackId.toLongOrNull() != null && physicalFile(trackId) != null && account.value in index.accountsHolding(trackId)

    private fun removeOtherCopy(trackId: String, keep: File) {
        val other = if (keep.extension == CardStorage.EXTENSION) internalFile(trackId) else cardDir()?.let { cardFile(it, trackId) }
        if (other != null && other.exists()) {
            other.delete()
            File(other.parentFile, "$trackId.quality").takeIf { it.parentFile != keep.parentFile }?.delete()
        }
    }

    /**
     * Moves every downloaded track to the card (encrypting) or back to the internal storage (decrypting),
     * one at a time: each track is complete in its new place before the old copy goes, so stopping half-way
     * loses nothing. [onProgress] gets (moved, total). Returns false when it could not finish.
     *
     * The playing and the next track are not touched until they leave (docs/downloads.md, "SD-card move"): they go last, each after
     * it is no longer in use; one still in use after [BUSY_WAIT_MS] stays where it is (both places are read, so it plays; the next
     * move or the startup reconcile finds it). Each file's row follows it (batched every 10 and at the end).
     */
    suspend fun moveAll(toCard: Boolean, onProgress: (Int, Int) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val cardTracks = cardDir() ?: return@withContext false
        val key = card?.key() ?: return@withContext false
        val sources = if (toCard) {
            tracksDir.listFiles { f -> f.extension == "mp3" && f.length() > 0 }.orEmpty()
        } else {
            cardTracks.listFiles { f -> f.extension == CardStorage.EXTENSION && f.length() > 0 }.orEmpty()
        }
        val inUse = playing.now()
        val (busy, free) = sources.partition { it.nameWithoutExtension in inUse }
        var moved = 0
        val movedRows = mutableListOf<MovedFile>()
        onProgress(0, sources.size)
        for (source in free + busy) {
            val id = source.nameWithoutExtension
            if (source in busy && !awaitLeft(id)) {
                moved++
                onProgress(moved, sources.size)
                continue
            }
            val targetDir = if (toCard) cardTracks else tracksDir
            val target = if (toCard) cardFile(cardTracks, id) else internalFile(id)
            val temp = File(targetDir, "$id.tmp")
            try {
                if (toCard) {
                    source.inputStream().use { input -> FileOutputStream(temp).use { fos -> CardStorage.encrypting(key, fos).use { input.copyTo(it) } } }
                } else {
                    CardStorage.decryptingStream(key, source).use { input -> FileOutputStream(temp).use { input.copyTo(it) } }
                }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                val quality = File(source.parentFile, "$id.quality")
                if (quality.exists()) quality.copyTo(File(targetDir, "$id.quality"), overwrite = true).also { quality.delete() }
                source.delete()
            } catch (e: kotlinx.coroutines.CancellationException) {
                temp.delete()
                throw e
            } catch (e: Exception) {
                android.util.Log.w("TrackDownloadManager", "Move of $id failed", e)
                temp.delete()
                index.moved(movedRows)
                return@withContext false
            }
            moved++
            movedRows += MovedFile(id, if (toCard) Downloads.CARD else Downloads.INTERNAL, target.length())
            onProgress(moved, sources.size)
            if (moved % 10 == 0) {
                index.moved(movedRows.toList())
                movedRows.clear()
            }
        }
        index.moved(movedRows)
        true
    }

    /** Waits until [trackId] is neither playing nor next; false when it still is after [BUSY_WAIT_MS]. */
    private suspend fun awaitLeft(trackId: String): Boolean {
        var waited = 0L
        while (trackId in playing.now()) {
            if (waited >= BUSY_WAIT_MS) return false
            kotlinx.coroutines.delay(BUSY_POLL_MS)
            waited += BUSY_POLL_MS
        }
        return true
    }

    /**
     * A file sent as FLAC: `audio/flac`, or FLAC in Ogg (`audio/ogg`, Jellyfin's lossless conversion in the original
     * mode, 0.6.1) — told from Opus or Vorbis by its first packet, peeked without taking it from the body.
     */
    private fun isFlac(body: okhttp3.ResponseBody): Boolean {
        val type = body.contentType() ?: return false
        if (type.subtype.contains("flac", ignoreCase = true)) return true
        if (!type.subtype.equals("ogg", ignoreCase = true)) return false
        val head = runCatching {
            body.source().peek().run { if (request(OGG_HEAD_BYTES)) readByteArray(OGG_HEAD_BYTES) else null }
        }.getOrNull() ?: return false
        return isOggFlac(head)
    }

    /** A file with no type to go by (a copy from the stream cache): FLAC in Ogg, or plain FLAC ("fLaC"). */
    private fun isFlacHead(head: ByteArray): Boolean =
        isOggFlac(head) || head.size >= FLAC_MARK.length && String(head, 0, FLAC_MARK.length, Charsets.ISO_8859_1) == FLAC_MARK

    private fun isOggFlac(head: ByteArray): Boolean {
        if (head.size <= OGG_SEGMENTS_AT) return false
        // An Ogg page: "OggS", its header up to the segment count (byte 26), the segment table, then the packet
        val packet = OGG_SEGMENTS_AT + 1 + (head[OGG_SEGMENTS_AT].toInt() and 0xFF)
        return String(head, 0, 4, Charsets.ISO_8859_1) == "OggS" && packet + OGG_FLAC_MARK.size <= head.size &&
            OGG_FLAC_MARK.indices.all { head[packet + it] == OGG_FLAC_MARK[it] }
    }

    /** Fills [buffer] as far as the stream goes; the bytes read. */
    private fun java.io.InputStream.readNBytesCompat(buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private companion object {
        const val OWNER_EXTENSION = "owner"
        const val STALE_TEMP_MS = 10 * 60_000L
        const val BUSY_WAIT_MS = 10 * 60_000L
        const val BUSY_POLL_MS = 1_000L
        const val FLAC_MARK = "fLaC"
        const val OGG_HEAD_BYTES = 300L
        const val OGG_SEGMENTS_AT = 26
        /** The first packet of FLAC in Ogg: 0x7F, "FLAC". */
        val OGG_FLAC_MARK = byteArrayOf(0x7F, 'F'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte())
    }
}

