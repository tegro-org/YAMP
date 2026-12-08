package org.tegro.yamp.data.provider.jellyfin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.tegro.yamp.domain.account.AccountId
import java.util.concurrent.TimeUnit

/**
 * Keeps a Jellyfin account's stored `serverVersion` current: what playlist editing is gated by
 * (docs/playlist-editing.md). Asked when the account's provider is created: a blank version, or one read more than a
 * day ago, is read again from `GET /System/Info/Public` in [scope] (never on the caller's thread). A failed read
 * changes nothing — the next provider creation tries again — and never reaches the caller.
 */
internal class JellyfinVersionRefresh(
    private val store: JellyfinAccountStore,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** [fetch] answers the server's version (null when it names none). */
    fun ifStale(id: AccountId, fetch: suspend () -> String?) {
        val account = store.account(id) ?: return
        if (account.serverVersion.isNotBlank() && now() - account.serverVersionAt in 0 until MAX_AGE_MS) return
        scope.launch {
            val version = try {
                fetch()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!version.isNullOrBlank()) store.updateServerVersion(id, version.trim(), now())
        }
    }

    private companion object {
        val MAX_AGE_MS = TimeUnit.DAYS.toMillis(1)
    }
}
