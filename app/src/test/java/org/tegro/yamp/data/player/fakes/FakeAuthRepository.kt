package org.tegro.yamp.data.player.fakes

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository

/** One signed-in account (more can be added to [allAccounts]); its `accountId()` (`yandex:<uid>`) is the key the controller saves and restores under. */
class FakeAuthRepository(
    account: UserAccount? = UserAccount(uid = "1001", login = "driver", token = "token")
) : AuthRepository {
    override val activeAccount = MutableStateFlow(account)
    override val allAccounts = MutableStateFlow(listOfNotNull(account))

    override fun getToken(): String? = activeAccount.value?.token
    override fun saveToken(token: String) = Unit
    override fun isAuthorized(): Flow<Boolean> = activeAccount.map { it != null }
    override fun clearToken() = Unit
    override fun getActiveAccount(): UserAccount? = activeAccount.value
    override fun getAllAccounts(): List<UserAccount> = allAccounts.value
    override fun saveOrUpdateAccount(account: UserAccount) {
        activeAccount.value = account
    }
    /** As the real store: the record with the same token and a provisional uid is replaced, and the active account stays as it is. */
    override fun adoptUid(resolved: UserAccount) {
        val provisional = allAccounts.value.firstOrNull { it.token == resolved.token && it.uid != resolved.uid && !it.hasRealUid }
        allAccounts.value = allAccounts.value.filterNot { it === provisional }.let { rest ->
            if (rest.any { it.uid == resolved.uid }) rest.map { if (it.uid == resolved.uid) resolved else it } else rest + resolved
        }
        if (provisional != null && activeAccount.value?.uid == provisional.uid) activeAccount.value = resolved
    }
    override fun updatePlus(uid: String, hasPlus: Boolean, checkedAt: Long) {
        allAccounts.value = allAccounts.value.map { if (it.uid == uid) it.copy(hasPlus = hasPlus, plusCheckedAt = checkedAt) else it }
        activeAccount.value = activeAccount.value?.let { active -> allAccounts.value.firstOrNull { it.uid == active.uid } ?: active }
    }
    override fun updateProfile(uid: String, login: String, displayName: String, avatarUrl: String?): Boolean {
        if (allAccounts.value.none { it.uid == uid }) return false
        allAccounts.value = allAccounts.value.map {
            if (it.uid == uid) it.copy(login = login.ifBlank { it.login }, displayName = displayName.ifBlank { it.displayName }, avatarUrl = avatarUrl ?: it.avatarUrl) else it
        }
        activeAccount.value = activeAccount.value?.let { active -> allAccounts.value.firstOrNull { it.uid == active.uid } ?: active }
        return true
    }
    /** Every uid [switchAccount] was asked for: the playback controller no longer calls it (Phase 11 step 4). */
    val switched = mutableListOf<String>()

    /** Makes another of [allAccounts] the active one, as the real store does. */
    override fun switchAccount(uid: String): Boolean {
        switched += uid
        val target = allAccounts.value.firstOrNull { it.uid == uid } ?: return false
        activeAccount.value = target
        return true
    }
    override fun removeAccount(uid: String): UserAccount? = null
    override fun clearAllAccounts() = Unit
}
