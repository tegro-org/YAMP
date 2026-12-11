package org.tegro.yamp.data.player.fakes

import org.tegro.yamp.data.download.OfflineDownloads
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Track

/** What each account has downloaded, by hand (`AccountId.value` → tracks): the offline mix reads it. */
class FakeOfflineDownloads : OfflineDownloads {
    val tracks = mutableMapOf<String, List<Track>>()

    override fun idsOf(account: AccountId): Set<String> = tracks[account.value].orEmpty().mapTo(HashSet()) { it.ref.id }

    override suspend fun tracksOf(account: AccountId): List<Track> = tracks[account.value].orEmpty()
}
