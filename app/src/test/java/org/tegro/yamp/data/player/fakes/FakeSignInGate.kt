package org.tegro.yamp.data.player.fakes

import kotlinx.coroutines.flow.MutableStateFlow
import org.tegro.yamp.data.account.SignInGate
import org.tegro.yamp.domain.account.AccountId

/** A test locks and unlocks accounts by hand; [told] is every refusal that was said. */
class FakeSignInGate : SignInGate {
    override val locked = MutableStateFlow(emptySet<String>())
    val told = java.util.concurrent.CopyOnWriteArrayList<AccountId>()

    fun lock(account: AccountId) {
        locked.value = setOf(account.value)
    }

    override fun refuse(account: AccountId?): Boolean {
        if (!locks(account)) return false
        told += account!!
        return true
    }
}
