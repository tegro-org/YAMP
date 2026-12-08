package org.tegro.yamp.presentation.likes

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.tegro.yamp.data.player.PlaylistSource
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.catalog.CatalogDownloads
import org.tegro.yamp.presentation.catalog.CatalogPlayer
import org.tegro.yamp.presentation.catalog.PageDownload

/** Notes what the catalog pages ask to be played; the source is noted when it is not the plain search one. */
internal class RecordingCatalogPlayer(private val played: MutableList<String>) : CatalogPlayer {
    private fun label(source: PlaylistSource) = if (source == PlaylistSource.SEARCH) "" else " · $source"

    override fun playInAccount(account: AccountId, tracks: List<Track>, startId: String?, source: PlaylistSource) {
        played += "in ${account.value}: ${tracks.joinToString { it.ref.id }} from $startId${label(source)}"
    }

    override fun playTrack(trackId: String, tracks: List<Track>, source: PlaylistSource) {
        played += "context: ${tracks.joinToString { it.ref.id }} from $trackId${label(source)}"
    }

    override fun playAllLiked(shuffle: Boolean) {
        played += "all liked, shuffle $shuffle"
    }
}

/** The files on the device and each account's download, set by the test; notes the button and Cancel. */
internal class FakeCatalogDownloads : CatalogDownloads {
    override val savedIds = MutableStateFlow<Set<String>>(emptySet())
    private val runs = mutableMapOf<AccountId, MutableStateFlow<PageDownload>>()
    val calls = java.util.concurrent.CopyOnWriteArrayList<String>()

    fun run(account: AccountId): MutableStateFlow<PageDownload> = synchronized(runs) { runs.getOrPut(account) { MutableStateFlow(PageDownload()) } }

    override fun of(account: AccountId): Flow<PageDownload> = run(account)

    override suspend fun download(account: AccountId) {
        calls += "download ${account.value}"
    }

    override fun cancel(account: AccountId) {
        calls += "cancel ${account.value}"
    }
}
