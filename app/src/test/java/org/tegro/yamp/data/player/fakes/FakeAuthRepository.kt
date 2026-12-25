package org.tegro.yamp.data.player.fakes

import kotlinx.coroutines.flow.MutableStateFlow
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository

/**
 * The signed-in accounts as a list, none of them special (Phase 11): one account (more can be put into [allAccounts]); its
 * `accountId()` (`yandex:<uid>`) is the key the controller saves and restores under.
 */
class FakeAuthRepository(
    account: UserAccount? = UserAccount(uid = "1001", login = "driver", token = "token")
) : AuthRepository {
    override val allAccounts = MutableStateFlow(listOfNotNull(account))

    override var listReadable = true
    override fun saveToken(token: String) = true
    override fun getAllAccounts(): List<UserAccount> = allAccounts.value

    /** Replaces the record of the same uid, or adds the account at the end. */
    override fun saveOrUpdateAccount(account: UserAccount) {
        allAccounts.value =
            if (allAccounts.value.any { it.uid == account.uid }) allAccounts.value.map { if (it.uid == account.uid) account else it }
            else allAccounts.value + account
    }

    /** As the real store: the record with the same token and a provisional uid is replaced in place. */
    override fun adoptUid(resolved: UserAccount) {
        val provisional = allAccounts.value.firstOrNull { it.token == resolved.token && it.uid != resolved.uid && !it.hasRealUid }
        val rest = allAccounts.value.filterNot { it === provisional }
        allAccounts.value = when {
            rest.any { it.uid == resolved.uid } -> rest.map { if (it.uid == resolved.uid) resolved else it }
            provisional != null -> allAccounts.value.map { if (it === provisional) resolved else it }
            else -> rest + resolved
        }
    }

    override fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) {
        allAccounts.value = allAccounts.value.map { if (it.uid == uid) it.copy(hasPlus = hasPlus, plusCheckedAt = checkedAt) else it }
    }

    override fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean {
        if (allAccounts.value.none { it.uid == uid }) return false
        allAccounts.value = allAccounts.value.map {
            if (it.uid == uid) it.copy(login = login.ifBlank { it.login }, displayName = displayName.ifBlank { it.displayName }, avatarUrl = avatarUrl ?: it.avatarUrl) else it
        }
        return true
    }

    override fun removeAccount(uid: String): UserAccount? = null
    override fun clearAllAccounts() = Unit
}
