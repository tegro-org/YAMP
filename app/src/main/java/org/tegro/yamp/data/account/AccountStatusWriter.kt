package org.tegro.yamp.data.account

import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.domain.account.accountId
import org.tegro.yamp.data.cache.CacheKeyMigration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What an account-status answer says, apart from its wire format: [plus] is null unless the answer is clear about Plus (D101). */
internal class StatusAnswer(val uid: String, val login: String?, val displayName: String, val plus: Boolean?)

/** Serialize UID adoption with sign-out, not with network requests. */
internal object AccountStatusWriter {
    val membership = Mutex()

    /** Migrate before publishing the real UID. If interrupted, the stored provisional login retries the same move. */
    suspend fun accept(
        auth: AuthRepository, keys: CacheKeyMigration, asked: UserAccount, session: Any, status: StatusAnswer, avatar: String?
    ): String? = membership.withLock {
        if (auth.session(asked.accountId()) !== session) return@withLock null
        if (!asked.hasRealUid) {
            if (!asked.copy(uid = status.uid).hasRealUid) return@withLock null
            keys.adoptRealUid(asked, status.uid)
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            apply(auth, asked, status, avatar, System.currentTimeMillis(), session)
        }
    }

    fun apply(
        auth: AuthRepository, asked: UserAccount, status: StatusAnswer, avatar: String?, nowMs: Long, session: Any
    ): String? = synchronized(auth) {
        if (auth.session(asked.accountId()) !== session) return null
        val stored = auth.getAllAccounts().firstOrNull { it.uid == asked.uid && it.token == asked.token } ?: return null
        if (stored.hasRealUid && status.uid.isNotBlank() && status.uid != stored.uid) return null
        val uid = if (stored.hasRealUid) stored.uid else status.uid
        if (!stored.copy(uid = uid).hasRealUid) return null
        val existing = auth.getAllAccounts().firstOrNull { it.uid == uid } ?: stored
        val saved = auth.saveOrUpdateAccount(
            existing.copy(
                uid = uid, token = stored.token, displayName = status.displayName.ifBlank { existing.displayName },
                login = status.login?.takeIf { it.isNotBlank() } ?: existing.login, avatarUrl = avatar ?: existing.avatarUrl,
                hasPlus = status.plus ?: existing.hasPlus,
                plusCheckedAt = if (status.plus != null) nowMs else existing.plusCheckedAt
            )
        )
        uid.takeIf { saved }
    }
}

/** Plus is asked again when the app comes to the screen or the service starts, but at most once per [gapMs] (D101). */
internal class PlusAskThrottle(private val gapMs: Long) {
    private var askedAt: Long? = null

    fun due(nowMs: Long): Boolean = askedAt.let { it == null || nowMs - it >= gapMs }

    fun asked(nowMs: Long) {
        askedAt = nowMs
    }
}
