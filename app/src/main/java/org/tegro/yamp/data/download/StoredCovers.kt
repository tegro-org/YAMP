package org.tegro.yamp.data.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.cache.CoverRef
import org.tegro.yamp.data.diagnostics.DiagnosticLog
import org.tegro.yamp.data.diagnostics.PlaybackTrace
import org.tegro.yamp.data.player.BrowseArtwork
import org.tegro.yamp.utils.isCoverTemplate
import org.tegro.yamp.utils.normalizeCoverKey
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which cover keys have a local image (5c-3, docs/phase-5c-download-covers-and-badges.md §5): the cover key of a download row or
 * item, as the app knows it (a size template, or one fixed URL), to the hash of its file in [CoverStore]. The image loader asks it
 * for the URL a screen loads, the notification, the session and the car for the cover of a track; none of them knows which downloads
 * have a cover.
 *
 * A template key (`{px}`, `%%`, and any Jellyfin image: [isCoverTemplate]) stands for the image at every size, so it is filed and found
 * under its [normalizeCoverKey] form; for a Jellyfin cover that form has no host, so a key saved under the server's old address (a queue
 * entry made before the address changed) finds the file a download stored under the new one. A fixed
 * URL is found only by that exact URL, even when it happens to end in `/200x200`. Rebuilt on a background thread whenever the
 * download rows change ([DownloadIndex.coverRefs], which [CoverSync]'s writes reach too); readers only do a map lookup, so
 * [hashFor] is safe on the main thread. The file check is another matter: [fileFor] does it on IO.
 *
 * Journal (tag `COVERS`, no URL, token or id ever): a line per rebuild with the number of template and fixed keys, and what the image
 * loader's lookups found ([CoverLookupStats]).
 */
@Singleton
class StoredCovers internal constructor(
    refs: Flow<List<CoverRef>>,
    private val store: CoverStore,
    scope: CoroutineScope,
    /** Only for the duration of a rebuild in the journal line. */
    private val trace: PlaybackTrace = PlaybackTrace.NONE,
    /** One line of the journal, tag already chosen; may be called from any thread but the main one. */
    private val journal: (String) -> Unit = {}
) {
    @Inject
    constructor(index: DownloadIndex, store: CoverStore, log: DiagnosticLog, trace: PlaybackTrace) :
        this(index.coverRefs, store, CoroutineScope(SupervisorJob() + Dispatchers.Default), trace, { log.event(JOURNAL_TAG, it) })

    private val stats = CoverLookupStats(journal, scope)

    /** The keys by their form: one fixed URL as it is, a template under its normalised key. Replaced whole, never changed. */
    private class Keys(val fixed: Map<String, String>, val templates: Map<String, String>) {
        val isEmpty: Boolean get() = fixed.isEmpty() && templates.isEmpty()
    }

    @Volatile
    private var keys = Keys(emptyMap(), emptyMap())

    init {
        // The lookup of the notification and the car (BrowseArtwork) is this one's; the process has one
        BrowseArtwork.storedHash = ::hashFor
        scope.launch {
            refs.collectLatest {
                val startedAt = trace.now()
                val built = build(it)
                keys = built
                journal("index rebuilt: ${built.templates.size} template keys, ${built.fixed.size} fixed keys in ${trace.now() - startedAt} ms")
            }
        }
    }

    /**
     * The hash of the local image of [cover] (a cover key, or the URL a screen loads for it), or null: no download has it. A map lookup
     * and nothing else; it does not know whether the file is still there.
     */
    fun hashFor(cover: String?): String? {
        if (cover.isNullOrEmpty()) return null
        val known = keys
        if (known.isEmpty) return null
        return known.fixed[cover] ?: known.templates[normalizeCoverKey(cover)]
    }

    /**
     * Drops the entries of [hashes] now, without waiting for the next rebuild: their file is about to be deleted (5c-4), so nothing
     * should be sent to it. The rows no longer have them, so a rebuild agrees.
     */
    fun forget(hashes: Set<String>) {
        if (hashes.isEmpty()) return
        val known = keys
        keys = Keys(known.fixed.filterValues { it !in hashes }, known.templates.filterValues { it !in hashes })
    }

    /**
     * The file of [cover]'s local image, or null when there is none or it is not on the disk. Checks the disk on IO, whoever calls. Each
     * answer is counted for the journal ([CoverLookupStats]): a hit, a cover no download has (`no-entry`), a row whose file is gone
     * (`file-missing`).
     */
    suspend fun fileFor(cover: String?): File? {
        if (cover.isNullOrEmpty()) return null
        val hash = hashFor(cover)
        if (hash == null) {
            stats.noEntry(cover)
            return null
        }
        val file = withContext(Dispatchers.IO) { store.file(hash).takeIf { it.isFile } }
        if (file == null) stats.fileMissing(cover) else stats.hit()
        return file
    }

    internal companion object {
        /** The journal tag of every line of the local covers: the index, the lookups and [CoverSync]. */
        const val JOURNAL_TAG = "COVERS"

        private fun build(refs: List<CoverRef>): Keys {
            val fixed = HashMap<String, String>()
            val templates = HashMap<String, String>()
            for (ref in refs) {
                if (isCoverTemplate(ref.coverUrl)) templates.putIfAbsent(normalizeCoverKey(ref.coverUrl), ref.coverHash)
                else fixed.putIfAbsent(ref.coverUrl, ref.coverHash)
            }
            return Keys(fixed, templates)
        }
    }
}
