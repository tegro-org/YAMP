package org.tegro.yamp.data.player.fakes

import kotlinx.coroutines.flow.MutableStateFlow
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository

/** One signed-in account (more can be added to [allAccounts]); its `accountId()` (`yandex:<uid>`) is the key the controller saves and restores under. */
class FakeAuthRepository(
    account: UserAccount? = UserAccount(uid = "1001", login = "driver", token = "token")
) : AuthRepository {
    override val allAccounts = MutableStateFlow(listOfNotNull(account))

    override fun recoverToken(token: String): Boolean = error("No credential store in fixture")
    override fun saveToken(token: String) = Unit
    override fun saveOrUpdateAccount(account: UserAccount): Boolean {
        val remaining = allAccounts.value.filterNot { !it.hasRealUid && it.token == account.token }
        allAccounts.value = if (remaining.any { it.uid == account.uid }) {
            remaining.map { if (it.uid == account.uid) account else it }
        } else remaining + account
        return true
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
    override fun removeAccounts(uids: Set<String>, keepCredentials: Boolean): Boolean = error("No credential store in fixture")
    override fun restoreHiddenAccount(uid: String): Boolean = error("No credential store in fixture")
    override fun removeAccount(uid: String): UserAccount? {
        val removed = allAccounts.value.firstOrNull { it.uid == uid } ?: return null
        allAccounts.value = allAccounts.value - removed
        return removed
    }
    override fun clearAllAccounts() {
        allAccounts.value = emptyList()
    }
}
