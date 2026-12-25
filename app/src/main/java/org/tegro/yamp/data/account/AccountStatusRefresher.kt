package org.tegro.yamp.data.account

import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository

/** The server's answer about one account: what it says ([answer]) and the avatar found for it, if any. */
internal class StatusReply(val answer: StatusAnswer, val avatar: String?)

/**
 * Asks the server about every stored Yandex account that needs it, one at a time, and writes the answers (Phase 11 step 4,
 * D114): no account is asked first or at all because it is "active". Pure of the network, the queues and the Plus gate — the
 * session hands those in — so a start with several accounts, a fresh sign-in and a Plus re-check are tested as they run.
 *
 * - [status]: one account's full status (profile and Plus), or null when no usable answer came; it never throws a failure other
 *   than its own cancellation.
 * - [plus]: one account's clear Plus answer, null when the server was not clear (a failure or a partial answer keeps what was known).
 * - [named]: the account answered under [uid] (the provisional id of [asked] has just given way to it when they differ); the
 *   session re-keys its data, creates its My Wave queue and so on.
 *
 * The caller serializes calls (the session's lock): a fresh sign-in is seen by several callers, and its provisional id is adopted once.
 */
internal class AccountStatusRefresher(
    private val auth: AuthRepository,
    private val gate: StatusRefreshGate,
    private val status: suspend (UserAccount) -> StatusReply?,
    private val plus: suspend (UserAccount) -> Boolean?,
    private val named: suspend (asked: UserAccount, uid: String, reply: StatusReply) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    /**
     * Every stored account that has a token and is not refreshed yet in this process (a provisional one — a fresh sign-in
     * the server has not named — always is), in the list's order. One account's missing answer leaves the others their turn.
     */
    suspend fun refreshAll() {
        for (asked in auth.getAllAccounts()) {
            // A locked account is not asked (D126): an answer about it would be an anonymous one
            if (asked.token.isEmpty() || asked.rejected || !gate.shouldRefresh(asked)) continue
            refreshOne(asked)
        }
    }

    /**
     * Asks again whether the accounts have Plus: every named account its Plus alone (the profile is read once per start), a
     * provisional one its status — it may not have been named yet.
     */
    suspend fun askPlusOfAll() {
        for (asked in auth.getAllAccounts()) {
            if (asked.token.isEmpty() || asked.rejected) continue
            if (!asked.hasRealUid) {
                refreshOne(asked)
                continue
            }
            val hasPlus = plus(asked) ?: continue
            auth.updatePlus(asked.uid, hasPlus, nowMs())
        }
    }

    private suspend fun refreshOne(asked: UserAccount) {
        val reply = status(asked) ?: return
        // The answer may come back after the account signed out: it is then dropped and nothing is revived (D101)
        val uid = AccountStatusWriter.apply(auth, asked, reply.answer, reply.avatar, nowMs()) ?: return
        named(asked, uid, reply)
        gate.done(uid)
    }
}
