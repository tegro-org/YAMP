package org.tegro.yamp.data.provider.jellyfin

import kotlinx.serialization.Serializable
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount

/**
 * A signed-in Jellyfin account: one server + one user (docs/phase-3-providers.md D78). Its access token is stored sealed,
 * the rest in plain ([JellyfinAccountStore]); [token] is empty while it cannot be read. The password is never kept.
 */
@Serializable
data class JellyfinAccount(
    val serverUrl: String,
    val serverId: String,
    val serverName: String,
    /** The server's version as last read (sign-in or [JellyfinVersionRefresh]); blank in accounts stored before it existed. */
    val serverVersion: String = "",
    /** When [serverVersion] was read, epoch ms; 0 = unknown (an account stored before the refresh existed). */
    val serverVersionAt: Long = 0L,
    val userId: String,
    val userName: String,
    val token: String,
    val addedAt: Long = System.currentTimeMillis(),
    /** The server answered that the token is not valid ("Sign in again"); a new sign-in clears it. */
    val rejected: Boolean = false
) {
    val id: AccountId get() = AccountId.jellyfin(serverId, userId)

    /** "alex · Home Media" — who on which server, as the accounts list and the markers name it. */
    val label: String get() = listOf(userName, serverName).filter { it.isNotBlank() }.joinToString(" · ")

    fun toProviderAccount() = ProviderAccount(Provider.JELLYFIN, id, label, avatarUrl = null, hasPlus = false)
}
