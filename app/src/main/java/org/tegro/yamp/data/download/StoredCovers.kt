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
import org.tegro.yamp.data.player.BrowseArtwork
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.queue.MediaRef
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
    /** One line of the journal, tag already chosen; may be called from any thread but the main one. */
    private val journal: (String) -> Unit = {}
) {
    @Inject
    constructor(index: DownloadIndex, store: CoverStore, log: DiagnosticLog) :
        this(index.coverRefs, store, CoroutineScope(SupervisorJob() + Dispatchers.Default), { log.event(JOURNAL_TAG, it) })

    private val stats = CoverLookupStats(journal, scope)

    /** The keys by their form: one fixed URL as it is, a template under its normalised key. Replaced whole, never changed. */
    private data class Key(val url: String, val server: String?, val owner: String? = null)

    private class Keys(val fixed: Map<Key, String>, val templates: Map<Key, String>) {
        val isEmpty: Boolean get() = fixed.isEmpty() && templates.isEmpty()
    }

    @Volatile
    private var keys = Keys(emptyMap(), emptyMap())

    init {
        // The lookup of the notification and the car (BrowseArtwork) is this one's; the process has one
        BrowseArtwork.storedHash = ::hashFor
        scope.launch {
            refs.collectLatest {
                val built = build(it)
                keys = built
                journal("index rebuilt: ${built.templates.size} template keys, ${built.fixed.size} fixed keys")
            }
        }
    }

    /**
     * The hash of the local image of [cover] (a cover key, or the URL a screen loads for it), or null: no download has it. A map lookup
     * and nothing else; it does not know whether the file is still there.
     */
    fun hashFor(cover: String?, owner: AccountId? = null): String? {
        if (cover.isNullOrEmpty()) return null
        val known = keys
        if (known.isEmpty) return null
        val server = owner?.server()
        fun Map<Key, String>.lookup(url: String): String? {
            val key = Key(url, server)
            return get(key) ?: owner?.let { get(key.copy(owner = it.value)) }
        }
        return known.fixed.lookup(cover) ?: known.templates.lookup(normalizeCoverKey(cover))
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
    suspend fun fileFor(cover: String?, owner: AccountId? = null): File? {
        if (cover.isNullOrEmpty()) return null
        val hash = hashFor(cover, owner)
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

        private fun AccountId.server(): String? = id.substringBefore('/').takeIf { provider == Provider.JELLYFIN && it.isNotEmpty() }

        private fun CoverRef.key(): Key? {
            val media = ref?.let { MediaRef.parse(it) }
            val instance = media?.takeIf { it.providerType == Provider.JELLYFIN.key }?.instance
            val ownerServer = owner?.let { AccountId(it).server() }
            if (ownerServer != null && instance != null && ownerServer != instance) return null
            val key = Key(if (isCoverTemplate(coverUrl)) normalizeCoverKey(coverUrl) else coverUrl, instance ?: ownerServer)
            return key.takeUnless { it.server == null && it.url.startsWith("Items/") }
        }

        private fun build(refs: List<CoverRef>): Keys {
            val fixed = HashMap<Key, String>()
            val templates = HashMap<Key, String>()
            val ambiguous = HashSet<Key>()
            fun add(ref: CoverRef, key: Key) {
                val map = if (isCoverTemplate(ref.coverUrl)) templates else fixed
                val prior = map.putIfAbsent(key, ref.coverHash)
                if (prior != null && prior != ref.coverHash && key.server != null) ambiguous += key
            }
            for (ref in refs) ref.key()?.let { add(ref, it) }
            // A server returned distinct bytes for the same image. Only a matching owner can disambiguate it.
            if (ambiguous.isNotEmpty()) for (ref in refs) {
                val key = ref.key() ?: continue
                if (key in ambiguous && ref.owner != null) add(ref, key.copy(owner = ref.owner))
            }
            ambiguous.forEach { fixed.remove(it); templates.remove(it) }
            return Keys(fixed, templates)
        }
    }
}
