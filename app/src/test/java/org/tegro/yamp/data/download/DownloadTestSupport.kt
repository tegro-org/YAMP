package org.tegro.yamp.data.download

import org.tegro.yamp.data.network.TrackDownloadManager
import org.tegro.yamp.data.player.TrackSnapshot
import org.tegro.yamp.domain.account.AccountId
import java.io.File

/** The signed-in accounts, as the test says. */
internal class FakeDownloadAccounts(
    var yandex: List<AccountId> = emptyList(),
    var jellyfin: List<AccountId> = emptyList(),
    /** The user's order of every account; the Yandex ones then the Jellyfin ones unless the test sets it. */
    var order: List<AccountId>? = null
) : DownloadAccounts {
    override fun yandex(): List<AccountId> = yandex

    override fun jellyfin(): List<AccountId> = jellyfin

    override fun inOrder(): List<AccountId> = order ?: (yandex + jellyfin)
}

/** Saved likes by account; a null list is one that could not be read, an account not named has never saved any. */
internal class FakeLikes : LikesReader {
    val lists = mutableMapOf<AccountId, List<String>?>()

    override suspend fun likedIds(account: AccountId): LikesRead = when {
        account !in lists -> LikesRead.Ok(emptySet())
        else -> lists[account]?.let { LikesRead.Ok(LinkedHashSet(it)) } ?: LikesRead.Unreadable
    }
}

/** What went into the Playback cache, in place of the real one. */
internal class FakeCache(override var enabled: Boolean = true, var succeeds: Boolean = true) : DownloadCache {
    class Imported(val account: String, val trackId: String, val quality: String, val bytes: ByteArray, val snapshot: TrackSnapshot?)

    val imported = mutableListOf<Imported>()

    override fun import(account: String, trackId: String, quality: String, file: File, snapshot: TrackSnapshot?): Boolean {
        if (!succeeds) return false
        imported += Imported(account, trackId, quality, file.readBytes(), snapshot)
        return true
    }
}

internal fun cleanupOf(
    index: DownloadIndex,
    downloads: TrackDownloadManager,
    likes: LikesReader,
    accounts: DownloadAccounts,
    cache: DownloadCache = FakeCache(),
    leaving: (AccountId) -> Boolean = { false }
) = DownloadCleanup(
    index,
    object : DownloadFiles {
        override suspend fun delete(trackId: String) = downloads.deleteFiles(trackId)

        override fun plain(trackId: String) = downloads.plainFile(trackId)
    },
    cache, likes, accounts, leaving
)

internal fun backfillOf(
    index: DownloadIndex,
    downloads: TrackDownloadManager,
    likes: LikesReader,
    accounts: DownloadAccounts,
    snapshots: Map<String, TrackSnapshot> = emptyMap()
) = DownloadIndexBackfill(
    index = index,
    folders = downloads::folders,
    qualityIn = downloads::qualityIn,
    ownersOf = { id -> runCatching { File(downloads.folders().first().second, "$id.owner").readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList()) },
    deleteOwner = downloads::deleteOwnerSidecar,
    likes = likes,
    accounts = accounts,
    snapshots = { ids -> snapshots.filterKeys { it in ids } },
    deleteTemps = downloads::deleteLeftoverTemps
)
