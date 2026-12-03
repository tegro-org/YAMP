package org.tegro.yamp.data.player

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.tegro.yamp.domain.provider.ResolvedStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest

/**
 * Saves tracks into the Playback cache for the [CacheKeeper] (docs/playback-cache.md, "Whole file into SimpleCache"),
 * on [io], one at a time:
 *
 *  - a stream with a length is written whole by a [CacheWriter] over the cache's writing source, exactly as the next
 *    track is ([NextTrackCacher]): the entry is complete when every byte is there, and the player's own source fills
 *    what a cancelled write left, by byte range;
 *  - a stream with no length (a server conversion, or one the probe took for a plain file) cannot go through a
 *    [CacheWriter]: it is fetched whole into a part file and imported ([StreamCache.importWhole]). Nothing reads it
 *    while it comes, and a break starts it again from byte 0 on a later try (a failure here).
 *
 * Both read through a source that waits while the playing stream needs the line and ends at the next read once the
 * track is wanted elsewhere ([Gate]).
 */
@androidx.annotation.OptIn(UnstableApi::class)
class AheadWriter(
    private val streamCache: StreamCache,
    /** Where a stream with no length is fetched to before it is imported: emptied on the first save of a run. */
    private val partsDir: File,
    private val upstream: DataSource.Factory = EncrawDataSourceFactory.httpFactory(),
    /** The conversions' source: the longer read timeout, as for [ProgressiveDownloads]. */
    private val wholeUpstream: DataSource.Factory = EncrawDataSourceFactory.httpFactory(PlaybackBuffering.DOWNLOAD_READ_TIMEOUT_MS),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : AheadCache {

    override val ready: Boolean get() = streamCache.indexReady

    override val usedBytes: Long get() = streamCache.usedBytes

    override fun hasRoomAhead(expectedBytes: Long): Boolean = streamCache.hasRoomAhead(expectedBytes)

    override fun makeRoomAhead(expectedBytes: Long, keep: Set<String>): Boolean = streamCache.makeRoomAhead(expectedBytes, keep)

    override fun fitsLimit(): Boolean = streamCache.fitsLimit()

    override fun expectedBytes(stream: ResolvedStream): Long = streamCache.expectedBytes(stream)

    override fun remove(key: String) = streamCache.remove(key)

    /** The parts of a run that was killed mid-fetch are of no use: emptied once, on IO, before the first fetch. */
    private val cleaned by lazy {
        partsDir.deleteRecursively()
        partsDir.mkdirs()
        true
    }

    override suspend fun save(stream: ResolvedStream, stopNow: () -> Boolean, yieldTo: () -> Boolean): AheadCache.Save {
        val key = stream.cacheKey
        if (key == null || stream.localFile) return AheadCache.Save.FAILED
        if (!streamCache.enabled) return AheadCache.Save.ABORTED
        val gate = Gate(stopNow, yieldTo)
        return withContext(io) {
            check(cleaned)
            streamCache.remember(stream)
            if (streamCache.isComplete(key)) return@withContext AheadCache.Save.ALREADY
            try {
                if (stream.progressive || streamCache.progressive.isProgressive(key)) {
                    saveWhole(stream, key, gate)
                } else {
                    saveWithLength(stream, key, gate)
                }
            } catch (e: CancellationException) {
                gate.stop()
                throw e
            }
        }
    }

    private suspend fun saveWithLength(stream: ResolvedStream, key: String, gate: Gate): AheadCache.Save {
        StreamHeaders.register(stream.uri, stream.headers)
        val spec = DataSpec.Builder().setUri(EncrawDataSourceFactory.networkUri(stream.uri.toUri())).setKey(key).build()
        // A stream that comes with no length is a conversion the probe did not see: fetched whole instead
        var noLength = false
        lateinit var writer: CacheWriter
        // (the length is told before the first new bytes; the call at the very start comes before any request)
        val progress = CacheWriter.ProgressListener { requestLength, _, newBytes ->
            if (newBytes > 0L && requestLength == C.LENGTH_UNSET.toLong() && !noLength) {
                noLength = true
                writer.cancel()
            }
        }
        writer = CacheWriter(streamCache.writingSource(PoliteSource(upstream.createDataSource(), gate)), spec, null, progress)
        val result = try {
            runInterruptible(io) { writer.cache() }
            if (streamCache.isComplete(key)) AheadCache.Save.SAVED else AheadCache.Save.FAILED
        } catch (e: CancellationException) {
            writer.cancel()
            throw e
        } catch (e: IOException) {
            // CacheWriter.cancel() and the gate's stop both surface as an interrupted read
            ended(e, gate)
        }
        if (noLength && !gate.stopped) {
            runCatching { streamCache.cache.removeResource(key) }
            return saveWhole(stream.copy(progressive = true), key, gate)
        }
        return result
    }

    private suspend fun saveWhole(stream: ResolvedStream, key: String, gate: Gate): AheadCache.Save {
        StreamHeaders.register(stream.uri, stream.headers)
        val part = File(partsDir, "${digest(key)}.part")
        try {
            val length = try {
                runInterruptible(io) { fetchWhole(stream, part, gate) }
            } catch (e: IOException) {
                return ended(e, gate)
            }
            if (length <= 0L) return AheadCache.Save.FAILED
            return if (streamCache.importWhole(stream, part, length)) AheadCache.Save.SAVED else AheadCache.Save.FAILED
        } finally {
            part.delete()
        }
    }

    /** A save that ended with [e]: stopped on purpose, or a failure. */
    private fun ended(e: IOException, gate: Gate): AheadCache.Save {
        android.util.Log.d(TAG, "Save ${if (gate.stopped) "stopped" else "failed"}: ${e.message}")
        return if (gate.stopped) AheadCache.Save.ABORTED else AheadCache.Save.FAILED
    }

    /** The whole stream into [part], from byte 0 to the end; its length. A break throws: it starts again on a later try. */
    private fun fetchWhole(stream: ResolvedStream, part: File, gate: Gate): Long {
        partsDir.mkdirs()
        val source = PoliteSource(wholeUpstream.createDataSource(), gate)
        try {
            source.open(DataSpec.Builder().setUri(EncrawDataSourceFactory.networkUri(stream.uri.toUri())).build())
            FileOutputStream(part).use { out -> copyAll(source, out) }
        } finally {
            runCatching { source.close() }
        }
        return part.length()
    }

    private fun copyAll(source: DataSource, out: FileOutputStream) {
        val buffer = ByteArray(CHUNK_BYTES)
        while (true) {
            val n = source.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) return
            if (n > 0) out.write(buffer, 0, n)
        }
    }

    private fun digest(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }

    /** What ends or holds a save: asked before every request and read, on the writer's thread. */
    private class Gate(val stopNow: () -> Boolean, val yieldTo: () -> Boolean) {
        /** The save was ended on purpose (the track is wanted elsewhere, the caller was cancelled): not a failure. */
        @Volatile
        var stopped = false
            private set

        fun stop() {
            stopped = true
        }
    }

    /**
     * Waits while the playing stream needs the line ([Gate.yieldTo]), before the request and between reads, and ends
     * the save with an [InterruptedIOException] once it is stopped or the track is wanted elsewhere ([Gate.stopNow]).
     */
    private class PoliteSource(private val upstream: DataSource, private val gate: Gate) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            pause()
            return upstream.open(dataSpec).also { opened = true }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            pause()
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        /** Closed only once opened: a save that gave way before its request has nothing to close. */
        override fun close() {
            if (opened) upstream.close()
            opened = false
        }

        private fun pause() {
            try {
                while (!gate.stopped && !gate.stopNow() && gate.yieldTo()) Thread.sleep(YIELD_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                gate.stop()
                throw InterruptedIOException("interrupted").apply { initCause(e) }
            }
            if (!gate.stopped && gate.stopNow()) gate.stop()
            if (gate.stopped) throw InterruptedIOException("stopped")
        }
    }

    private companion object {
        /** How often a save that must give way looks at the line again (the reserve's own pace). */
        const val YIELD_POLL_MS = 500L
        const val CHUNK_BYTES = 64 * 1024
        const val TAG = "AheadWriter"
    }
}
