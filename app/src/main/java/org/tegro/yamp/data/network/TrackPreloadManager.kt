package org.tegro.yamp.data.network

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tegro.yamp.data.account.AccountContext
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.provider.yandex.network.StreamVariants

@Singleton
class TrackPreloadManager @Inject constructor(
    private val clients: YandexClients,
    private val downloadManager: TrackDownloadManager,
    private val authRepository: org.tegro.yamp.domain.repository.AuthRepository,
    private val soundMode: org.tegro.yamp.data.player.SoundMode,
    private val accountContext: AccountContext
) : TrackUrlResolver {
    /** The account a call is for: the one named, else the account context (docs/phase-2a-accounts.md §4). */
    private fun accountOf(account: AccountId?): AccountId? = account ?: accountContext.current()

    /**
     * Links are kept per account and quality: one resolved for another account's subscription is never reused,
     * and neither is one of the other quality once the account's choice or the network's metered flag changes.
     */
    private fun key(account: AccountId?, trackId: String): String {
        val forAccount = accountOf(account)
        val mode = when {
            !soundMode.compatibleFor(forAccount) -> "b"
            soundMode.economyFor(forAccount) -> "e"
            else -> "c"
        }
        return "${forAccount?.value ?: "none"}|$trackId|$mode"
    }

    /** The stream of the account's sound mode: economy, compatible, or the best there is. */
    private suspend fun resolveFor(account: AccountId?, trackId: String): ResolvedStream? = when {
        !soundMode.isCompatible(account) -> resolveBest(account, trackId)
        soundMode.economyFor(account) -> resolveCompatible(account, trackId, economy = true)
        else -> resolveCompatible(account, trackId)
    }

    private fun hasPlus(account: AccountId?): Boolean {
        val id = accountOf(account) ?: return false
        // The account of the item being resolved: its own record, never a stored "active account" standing in for it
        return authRepository.getAllAccounts().firstOrNull { it.accountId() == id }?.hasPlus == true
    }

    private data class CachedTrackUrl(val url: String, val fetchedAtMs: Long)

    /**
     * A playable link and what it is. [bestMp3] is the best MP3 offered: what a file downloaded before 1.6
     * holds, as those always took the best MP3. [encrawKey] is the AES-CTR decryption key for lossless streams.
     */
    data class ResolvedStream(
        val url: String,
        val quality: StreamQuality,
        val bestMp3: StreamQuality? = null,
        val encrawKey: String? = null
    )

    companion object {
        const val URL_TTL_MS = 45 * 60 * 1000L // 45 минут
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolvedUrls = ConcurrentHashMap<String, CachedTrackUrl>()
    private val inFlightRequests = ConcurrentHashMap<String, Deferred<String?>>()

    data class StreamQuality(val codec: String, val bitrateKbps: Int) {
        val isLossless: Boolean get() = codec.startsWith("flac", ignoreCase = true)
    }
    private val qualities = ConcurrentHashMap<String, StreamQuality>()

    override fun qualityOf(trackId: String): StreamQuality? = qualities[trackId]

    /** Every variant the server offered for a track ("AAC 192 · MP3 192 · …"), for the player's quality details. */
    private val offered = ConcurrentHashMap<String, String>()
    override fun offeredOf(trackId: String): String? = offered[trackId]

    /** Diagnostic failure reason for Lossless if fallback occurred. */
    private val lastLosslessError = ConcurrentHashMap<String, String>()

    override fun getResolvedUrl(trackId: String, account: AccountId?): String? {
        val key = key(account, trackId)
        val cached = resolvedUrls[key] ?: return null
        if (System.currentTimeMillis() - cached.fetchedAtMs > URL_TTL_MS) {
            resolvedUrls.remove(key)
            return null
        }
        return cached.url
    }

    /**
     * The best stream for keeping offline, ignoring any copy already downloaded.
     * Null when the track has no playable stream or the network failed; [onError] hears what failed (the downloader
     * tells a refused account from a missing track).
     */
    suspend fun resolveForDownload(
        trackId: String,
        account: AccountId? = null,
        onError: (Exception) -> Unit = {}
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        try {
            resolveFor(accountOf(account), trackId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("TrackPreloadManager", "Error resolving download for $trackId", e)
            onError(e)
            null
        }
    }

    /**
     * The ordinary stream the service offers this app: full tracks only (without a subscription there are just
     * previews, so null), and only what download-info lists. Nothing calls it since the road reserve stopped (5a-1,
     * step 3); the cache keeper (step 4) takes the playback quality instead and this goes then.
     */
    override suspend fun resolveOrdinaryStream(trackId: String, account: AccountId?): ResolvedStream? = withContext(Dispatchers.IO) {
        try {
            val forAccount = accountOf(account)
            val offered = clients.api(forAccount).getTrackDownloadInfo(trackId).result.orEmpty()
            // An economy account takes its economy variant: it saves traffic, it doesn't spend more
            val order = if (soundMode.economyFor(forAccount)) StreamVariants.economy(offered) else StreamVariants.ranked(offered)
            order.filter { !it.preview }.firstNotNullOfOrNull { variant ->
                resolveXmlToStreamUrl(clients.http(forAccount), variant.downloadInfoUrl, variant.codec)?.let { url ->
                    ResolvedStream(url, StreamQuality(variant.codec, variant.bitrateInKbps))
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackPreloadManager", "No ordinary stream for $trackId", e)
            null
        }
    }

    /**
     * Compatible sound: what download-info offers, from the best down, previews included as usual. Economy: in
     * [StreamVariants.economy]'s order.
     */
    private suspend fun resolveCompatible(
        account: AccountId?,
        trackId: String,
        economy: Boolean = false
    ): ResolvedStream? {
        val offeredList = clients.api(account).getTrackDownloadInfo(trackId).result.orEmpty()
        offered[trackId] = StreamVariants.describe(offeredList)
        val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
            .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
        val order = if (economy) StreamVariants.economy(offeredList) else StreamVariants.ranked(offeredList)
        if (economy) Log.i("TrackPreloadManager", "Track $trackId economy: ${order.firstOrNull()?.let { "${it.codec} ${it.bitrateInKbps}" }} of ${offered[trackId]}")
        return order.firstNotNullOfOrNull { variant ->
            resolveXmlToStreamUrl(clients.http(account), variant.downloadInfoUrl, variant.codec)?.let { url ->
                ResolvedStream(url, StreamQuality(variant.codec, variant.bitrateInKbps), bestMp3)
            }
        }
    }

    /** The downloaded file to play. In compatible sound a FLAC file does not count: on this device it would be silent. */
    override fun playableCopy(trackId: String): java.io.File? =
        downloadManager.getLocalTrackFile(trackId)?.takeUnless { isSilentCopy(trackId) }

    /** Main-thread friendly [playableCopy]: answers from memory. */
    override fun hasPlayableCopy(trackId: String): Boolean = downloadManager.isKnownDownloaded(trackId) && !isSilentCopy(trackId)

    override fun isCompatibleSound(account: AccountId?): Boolean = soundMode.compatibleFor(accountOf(account))

    private fun isSilentCopy(trackId: String): Boolean =
        soundMode.compatible.value && downloadManager.downloadedQuality(trackId)?.isLossless == true

    /** Tries the offered variants from the best down until one gives a link. */
    private suspend fun resolveBest(account: AccountId?, trackId: String): ResolvedStream? {
        val api = clients.api(account)
        // STEP 1: Attempt to get true Lossless (FLAC)
        val losslessStream = tryResolveLossless(api, trackId)
        if (losslessStream != null) return losslessStream

        // STEP 2: If FLAC is unavailable for this track, attempt to get HQ 320 kbps MP3 via get-file-info
        val hqStream = tryResolveHq(api, trackId)
        if (hqStream != null) return hqStream

        val offeredList = api.getTrackDownloadInfo(trackId).result.orEmpty()
        val baseDesc = StreamVariants.describe(offeredList)
        val losslessErr = lastLosslessError[trackId]
        val desc = if (!losslessErr.isNullOrBlank()) {
            val userFriendly = when {
                losslessErr.contains("превью", ignoreCase = true) -> "нужен Яндекс Плюс (превью)"
                losslessErr.contains("not-allowed", ignoreCase = true) || losslessErr.contains("no-rights", ignoreCase = true) -> {
                    if (!hasPlus(account)) {
                        "нужен Яндекс Плюс"
                    } else {
                        "нет FLAC для этого трека"
                    }
                }
                losslessErr.contains("bad-signature", ignoreCase = true) -> "ошибка подписи"
                losslessErr.contains("403") -> {
                    if (!hasPlus(account)) {
                        "нужен Яндекс Плюс (403)"
                    } else {
                        "доступ ограничен (403)"
                    }
                }
                else -> losslessErr
            }
            "$baseDesc (Lossless: $userFriendly)"
        } else {
            baseDesc
        }
        offered[trackId] = desc
        Log.i("TrackPreloadManager", "Track $trackId offered: $desc")
        val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
            .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
        for (variant in StreamVariants.ranked(offeredList)) {
            val url = resolveXmlToStreamUrl(clients.http(account), variant.downloadInfoUrl, variant.codec) ?: continue
            return ResolvedStream(url, StreamQuality(variant.codec, variant.bitrateInKbps), bestMp3)
        }
        return null
    }

    private fun extractServerError(body: String?): String? {
        if (body.isNullOrBlank()) return null
        if (body.contains("not-allowed", ignoreCase = true)) return "not-allowed"
        if (body.contains("bad-signature", ignoreCase = true)) return "bad-signature"
        if (body.contains("no-rights", ignoreCase = true)) return "no-rights"
        val messageRegex = """"message"\s*:\s*"([^"]+)"""".toRegex()
        val match = messageRegex.find(body)
        if (match != null) {
            val msg = match.groupValues[1]
            if (msg.isNotBlank()) return msg
        }
        val nameRegex = """"name"\s*:\s*"([^"]+)"""".toRegex()
        val nameMatch = nameRegex.find(body)
        if (nameMatch != null) {
            val name = nameMatch.groupValues[1]
            if (name.isNotBlank()) return name
        }
        return null
    }

    private suspend fun tryResolveLossless(api: YandexMusicApi, trackId: String): ResolvedStream? {
        val numericId = LosslessSigner.parseNumericTrackId(trackId) ?: run {
            lastLosslessError[trackId] = "некорректный ID"
            return null
        }
        val idString = numericId.toString()
        var finalError: String? = null

        for (strategy in LosslessSigner.LOSSLESS_STRATEGIES) {
            try {
                val sign = LosslessSigner.signFileInfo(
                    numericTrackId = numericId,
                    quality = "lossless",
                    codecs = strategy.codecs,
                    transport = strategy.transport,
                    key = strategy.key
                )
                val response = api.getFileInfo(
                    clientHeader = strategy.clientHeader,
                    userAgent = strategy.userAgent,
                    trackId = idString,
                    quality = "lossless",
                    codecs = strategy.codecs,
                    transports = strategy.transport,
                    ts = sign.ts,
                    sign = sign.sign
                )
                val downloadInfo = response.activeDownloadInfo
                if (downloadInfo != null && downloadInfo.streamUrls.isNotEmpty()) {
                    if (downloadInfo.isPreview) {
                        finalError = "требуется Яндекс Плюс (сервер выдал превью)"
                        Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned preview for $trackId")
                        continue
                    }

                    val codec = downloadInfo.codec?.lowercase() ?: ""
                    // CRITICAL: Strict validation! Only accept if the stream is ACTUALLY Lossless FLAC!
                    // If the server ignored 'lossless' and downgraded to aac-mp4 or mp3, do NOT stop here!
                    if (!codec.startsWith("flac")) {
                        Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned non-lossless codec ($codec) for $trackId, continuing...")
                        finalError = "нет FLAC (сервер предложил $codec)"
                        continue
                    }

                    val directUrl = downloadInfo.streamUrls.first()
                    val encrawKey = downloadInfo.key
                    val playableUrl = if (!encrawKey.isNullOrBlank() && strategy.transport == "encraw") {
                        "$directUrl#encraw_key=$encrawKey"
                    } else directUrl

                    val quality = StreamQuality(codec, downloadInfo.bitrate?.takeIf { it > 0 } ?: 1411)

                    val offeredList = try {
                        api.getTrackDownloadInfo(trackId).result.orEmpty()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
                        .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
                    val label = "FLAC Lossless"
                    val desc = label + if (offeredList.isNotEmpty()) " · " + StreamVariants.describe(offeredList) else ""
                    offered[trackId] = desc
                    lastLosslessError.remove(trackId)
                    Log.i("TrackPreloadManager", "Track $trackId resolved via get-file-info (${strategy.name}): $desc")
                    return ResolvedStream(playableUrl, quality, bestMp3, encrawKey)
                } else {
                    val err = response.failureReason ?: "нет аудиопотока"
                    finalError = err
                    Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) returned no stream for $trackId: $err")
                }
            } catch (e: Exception) {
                val httpErrorBody = (e as? retrofit2.HttpException)?.response()?.errorBody()?.string()
                val parsed = extractServerError(httpErrorBody)
                finalError = parsed ?: e.message ?: e.javaClass.simpleName
                Log.w("TrackPreloadManager", "get-file-info (${strategy.name}) failed for $trackId: $finalError")
            }
        }

        lastLosslessError[trackId] = finalError ?: "нет FLAC для этого трека"
        return null
    }

    private suspend fun tryResolveHq(api: YandexMusicApi, trackId: String): ResolvedStream? {
        val numericId = LosslessSigner.parseNumericTrackId(trackId) ?: return null
        val idString = numericId.toString()

        for (strategy in LosslessSigner.HQ_STRATEGIES) {
            try {
                val sign = LosslessSigner.signFileInfo(
                    numericTrackId = numericId,
                    quality = "hq",
                    codecs = strategy.codecs,
                    transport = strategy.transport,
                    key = strategy.key
                )
                val response = api.getFileInfo(
                    clientHeader = strategy.clientHeader,
                    userAgent = strategy.userAgent,
                    trackId = idString,
                    quality = "hq",
                    codecs = strategy.codecs,
                    transports = strategy.transport,
                    ts = sign.ts,
                    sign = sign.sign
                )
                val downloadInfo = response.activeDownloadInfo
                if (downloadInfo != null && downloadInfo.streamUrls.isNotEmpty() && !downloadInfo.isPreview) {
                    val directUrl = downloadInfo.streamUrls.first()
                    val codec = downloadInfo.codec?.lowercase() ?: "mp3"
                    val bitrate = downloadInfo.bitrate?.takeIf { it > 0 } ?: 320
                    val quality = StreamQuality(codec, bitrate)

                    // Only take if it's high quality (>= 256 / 320 kbps)
                    if (bitrate < 256) {
                        Log.w("TrackPreloadManager", "HQ strategy ${strategy.name} returned low bitrate $bitrate for $trackId")
                        continue
                    }

                    val offeredList = try {
                        api.getTrackDownloadInfo(trackId).result.orEmpty()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val bestMp3 = offeredList.filter { !it.preview && it.codec.equals("mp3", ignoreCase = true) }
                        .maxByOrNull { it.bitrateInKbps }?.let { StreamQuality(it.codec, it.bitrateInKbps) }
                    val label = "${quality.codec.uppercase()} ${quality.bitrateKbps}"
                    val desc = label + if (offeredList.isNotEmpty()) " · " + StreamVariants.describe(offeredList) else ""
                    offered[trackId] = desc
                    Log.i("TrackPreloadManager", "Track $trackId resolved via get-file-info HQ (${strategy.name}): $desc")
                    return ResolvedStream(directUrl, quality, bestMp3, null)
                }
            } catch (e: Exception) {
                Log.w("TrackPreloadManager", "get-file-info HQ (${strategy.name}) failed for $trackId: ${e.message}")
            }
        }
        return null
    }

    /** For tests: a stream that needs no account. */
    @androidx.annotation.VisibleForTesting
    internal fun seedForTest(trackId: String, url: String, quality: StreamQuality) {
        resolvedUrls[key(null, trackId)] = CachedTrackUrl(url, System.currentTimeMillis())
        qualities[trackId] = quality
    }

    override fun evictUrl(trackId: String, account: AccountId?) {
        val key = key(account, trackId)
        resolvedUrls.remove(key)
        inFlightRequests.remove(key)?.cancel()
    }

    override fun preloadTracks(trackIds: List<String>, account: AccountId?) {
        // The account is fixed now: a context change while these resolve doesn't move them to another account
        val forAccount = accountOf(account)
        scope.launch {
            trackIds.map { trackId ->
                async {
                    fetchOrAwait(trackId, forAccount)
                }
            }.awaitAll()
        }
    }

    suspend fun preloadSingleTrackPriority(trackId: String, account: AccountId? = null): String? {
        return fetchOrAwait(trackId, accountOf(account))
    }

    override suspend fun getOrFetchUrl(trackId: String, account: AccountId?): String? = fetchOrAwait(trackId, accountOf(account))

    private suspend fun fetchOrAwait(trackId: String, account: AccountId?): String? {
        if (trackId.startsWith("radio_")) return null
        if (playableCopy(trackId) != null) return null
        val key = key(account, trackId)
        // Reuse a cached link unless its quality was neither lossless nor 320k — then re-resolve to try for better.
        // Economy asks for less on purpose: its link is kept.
        resolvedUrls[key]?.takeIf {
            qualities[trackId]?.isLossless == true || (qualities[trackId]?.bitrateKbps ?: 0) >= 320 || soundMode.economyFor(accountOf(account))
        }?.let { getResolvedUrl(trackId, account)?.let { url -> return url } }

        val deferred = inFlightRequests.computeIfAbsent(key) {
            scope.async(Dispatchers.IO) {
                try {
                    val stream = resolveFor(accountOf(account), trackId) ?: return@async null
                    resolvedUrls[key] = CachedTrackUrl(stream.url, System.currentTimeMillis())
                    qualities[trackId] = stream.quality
                    stream.url
                } catch (e: Exception) {
                    Log.e("TrackPreloadManager", "Error resolving URL for track $trackId", e)
                    null
                } finally {
                    inFlightRequests.remove(key)
                }
            }
        }
        return try {
            deferred.await()
        } catch (e: Exception) {
            inFlightRequests.remove(key)
            null
        }
    }

    override fun clearCache() {
        resolvedUrls.clear()
        inFlightRequests.values.forEach { it.cancel() }
        inFlightRequests.clear()
    }

    private suspend fun resolveXmlToStreamUrl(http: OkHttpClient, infoUrl: String, codec: String): String? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(infoUrl).build()
            val xmlData = http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val xmlResponse = response.body.string().ifEmpty { return@use null }
                DownloadInfoParser.parseXml(xmlResponse)
            }
            if (xmlData != null) {
                return@withContext Md5Helper.generateStreamUrl(
                    xmlData.host,
                    xmlData.path,
                    xmlData.ts,
                    xmlData.s,
                    codec
                )
            }
            null
        } catch (e: Exception) {
            Log.e("TrackPreloadManager", "Error parsing XML for url: $infoUrl", e)
            null
        }
    }
}
