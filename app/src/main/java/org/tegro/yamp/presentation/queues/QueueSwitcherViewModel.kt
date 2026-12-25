package org.tegro.yamp.presentation.queues

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tegro.yamp.data.player.PlaybackController
import org.tegro.yamp.domain.repository.AuthRepository
import org.tegro.yamp.domain.repository.SettingsRepository
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.account.providerAccountTags
import org.tegro.yamp.presentation.account.removedAccountTag
import org.tegro.yamp.domain.queue.QueueKind
import org.tegro.yamp.domain.queue.QueueSummary
import javax.inject.Inject

/** One row of the switcher: what the canvas `QueueRow` shows. Strings are composed in the UI (D2). */
@Immutable
data class QueueRowState(
    val id: Long,
    val name: String,
    val kind: QueueKind,
    val trackTitle: String?,
    val artist: String?,
    val coverUrl: String?,
    /** Where the current track stands, 0..1; 0 while nothing is current. */
    val progress: Float,
    /** 1-based place of the current track, null while nothing is current. */
    val position: Int?,
    val total: Int,
    val isActive: Boolean,
    /** A radio's Keep (D52); false for every other kind. */
    val keepHistory: Boolean = false,
    /** The account the queue is bound to (`AccountId.value`, D57); null for a queue of no account. */
    val account: String? = null,
    /** An account's offline mix (5a-6): listed only while it is the active queue, or as its account's offline row. */
    val offlineMix: Boolean = false
) {
    val editable: Boolean get() = kind == QueueKind.STATIC
}

/** An account's offline mix row (canvas `p5-mix-list`): the account cannot be reached and has [tracks] tracks offline. */
@Immutable
data class OfflineMixRowState(val account: String, val tracks: Int)

/** What a removed account's opened queue shows (canvas `ac-removed-open`, D62). */
@Immutable
data class RemovedQueueView(val next: List<Track>, val position: Int?, val total: Int) {
    @Immutable
    data class Track(val title: String, val artist: String)
}

@Immutable
data class QueueSwitcherUiState(
    val queues: List<QueueRowState>,
    val activeId: Long?,
    /** Null while the switcher is closed. */
    val mode: QueueSwitcherRequest?,
    /** The signed-in accounts; markers, headers and selectors only with more than one (D58). */
    val accounts: List<AccountTag> = emptyList(),
    /** "Group" in Settings → Accounts (D64). */
    val grouped: Boolean = true,
    /** Signed-out accounts' names by key, for their hidden queues' marker (D62). */
    val removedNames: Map<String, String> = emptyMap(),
    /** The Yandex accounts without Plus (D101): their queues stay, dimmed and tappable, under a header that says why. */
    val plusBlocked: Set<String> = emptySet(),
    /** Accounts that must sign in again (D126): their header carries a lock. */
    val signInLocked: Set<String> = emptySet(),
    /** The offline mix rows of the accounts that cannot be reached now (5a-6): checked while the list is open. */
    val offlineMix: List<OfflineMixRowState> = emptyList()
) {
    fun isBlocked(row: QueueRowState): Boolean = row.account != null && (row.account in plusBlocked || isLocked(row))

    /** Its account must sign in again (D126): the row is dimmed and carries a lock. */
    fun isLocked(row: QueueRowState): Boolean = row.account != null && row.account in signInLocked

    val multiAccount: Boolean get() = accounts.size > 1

    /** The accounts that can start a radio — Yandex's: the radio picker offers no other (D51, D84). */
    val radioAccounts: List<AccountTag>
        get() = accounts.filter { org.tegro.yamp.domain.account.AccountId(it.key).provider == org.tegro.yamp.domain.account.Provider.YANDEX }

    /** The active queue's account: the default of every selector (D57). */
    val activeQueueAccount: String? get() = queues.firstOrNull { it.isActive }?.account?.takeIf { key -> accounts.any { it.key == key } }
        ?: accounts.firstOrNull()?.key

    fun tagOf(account: String?): AccountTag? = account?.let { key -> accounts.firstOrNull { it.key == key } }

    /**
     * The accounts the open "Add to queue…" may target (D84): those whose queues can hold every track being added.
     * Outside the picker, every account.
     */
    val addAccounts: List<AccountTag>
        get() {
            val adding = mode as? QueueSwitcherRequest.AddTo ?: return accounts
            return accounts.filter { tag -> adding.fits(tag.key) }
        }

    /** A queue whose account is no longer signed in (D62): kept, shown only in the collapsed group. */
    fun isRemoved(row: QueueRowState): Boolean = row.account != null && tagOf(row.account) == null

    /** The marker of a removed account's queue: the name it had, dimmed (D62). */
    fun removedTagOf(account: String?): AccountTag? = account?.let { removedAccountTag(it, removedNames[it]) }
}

/**
 * The queue switcher and the "Add to queue…" picker (docs/phase-1-queues.md §5). Depends on the controller
 * only (B3): every edit is a controller call, the rows are its [PlaybackController.queues].
 */
@HiltViewModel
class QueueSwitcherViewModel @Inject constructor(
    private val playbackController: PlaybackController,
    authRepository: AuthRepository,
    settings: SettingsRepository,
    signedInAccounts: org.tegro.yamp.data.account.SignedInAccounts,
    plusGate: org.tegro.yamp.data.account.PlusGate,
    signInGate: org.tegro.yamp.data.account.SignInGate,
    private val offlineMixAccounts: org.tegro.yamp.data.player.OfflineMixAccounts
) : ViewModel() {

    private val mode = MutableStateFlow<QueueSwitcherRequest?>(null)

    /** The accounts that cannot be reached and have something offline: asked when the list opens, again while it stays open. */
    private val offlineMix = MutableStateFlow<List<OfflineMixRowState>>(emptyList())
    private var probing: kotlinx.coroutines.Job? = null

    val state: StateFlow<QueueSwitcherUiState> = combine(
        playbackController.queues, mode, signedInAccounts.accounts, settings.groupQueuesByAccount, authRepository.removedAccountNames
    ) { queues, mode, accounts, grouped, removed ->
        QueueSwitcherUiState(
            queues = queues.map { it.toRow() },
            activeId = queues.firstOrNull { it.isActive }?.queue?.id,
            mode = mode,
            accounts = providerAccountTags(accounts),
            grouped = grouped,
            removedNames = removed
        )
    }.combine(plusGate.blocked) { state, blocked -> state.copy(plusBlocked = blocked) }
        .combine(signInGate.locked) { state, locked -> state.copy(signInLocked = locked) }
        .combine(offlineMix) { state, rows -> state.copy(offlineMix = rows) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), QueueSwitcherUiState(emptyList(), null, null))

    fun open(request: QueueSwitcherRequest) {
        mode.value = request
        if (request is QueueSwitcherRequest.Switch) startProbing() else probing?.cancel()
    }

    fun close() {
        mode.value = null
        probing?.cancel()
        offlineMix.value = emptyList()
    }

    /** The reachability of the accounts, only while the list is open: one short check per server, then again every [PROBE_INTERVAL_MS]. */
    private fun startProbing() {
        probing?.cancel()
        probing = viewModelScope.launch {
            while (true) {
                val rows = withContext(Dispatchers.IO) {
                    offlineMixAccounts.rows(playbackController.playingAccount, playbackController.linkState.value == org.tegro.yamp.data.player.LinkState.NONE)
                }
                offlineMix.value = rows.map { OfflineMixRowState(it.account.value, it.tracks) }
                delay(PROBE_INTERVAL_MS)
            }
        }
    }

    /** A tap on an account's offline mix row: its mix plays in its own queue and stays until the user leaves it. */
    fun playOfflineMix(account: String) = playbackController.playOfflineMixOf(org.tegro.yamp.domain.account.AccountId(account))

    fun switchTo(queueId: Long) = playbackController.switchQueue(queueId)

    fun create(name: String, account: org.tegro.yamp.domain.account.AccountId) = playbackController.createQueue(name, account.value)

    fun rename(queueId: Long, name: String) = playbackController.renameQueue(queueId, name)

    fun delete(queueId: Long) = playbackController.deleteQueue(queueId)

    fun duplicate(queueId: Long, name: String) = playbackController.duplicateQueue(queueId, name)

    fun clear(queueId: Long) = playbackController.clearQueue(queueId)

    /** The tracks of [queueId] as stored, for "Save as playlist" (5a-4); null when the queue is gone. */
    suspend fun queueTracks(queueId: Long): List<org.tegro.yamp.domain.media.Track>? = playbackController.peekQueue(queueId)?.tracks

    /** The picker's row: the tracks of the open [QueueSwitcherRequest.AddTo] go to [queueId]. */
    fun addTo(queueId: Long) {
        val request = mode.value as? QueueSwitcherRequest.AddTo ?: return
        playbackController.addToQueue(queueId, request.tracks, request.account)
    }

    /** The radio picker's row: [queueId] is re-seeded, keeping its account (D61), with the sheet's Keep switch. */
    fun reseedRadio(queueId: Long, keepHistory: Boolean) {
        val request = mode.value as? QueueSwitcherRequest.StartRadio ?: return
        playbackController.reseedRadio(queueId, request.seed, keepHistory, request.track)
    }

    /** The radio picker's "New radio" on [account] (`AccountId.value`, the sheet's selector), with the Keep switch. */
    fun newRadio(account: String, keepHistory: Boolean) {
        val request = mode.value as? QueueSwitcherRequest.StartRadio ?: return
        playbackController.startNewRadio(request.seed, org.tegro.yamp.domain.account.AccountId(account), keepHistory, request.track)
    }

    fun setKeepHistory(queueId: Long, on: Boolean) = playbackController.setKeepHistory(queueId, on)

    /**
     * A removed account's queue looked at (D62): its tracks from the cursor on, as stored — nothing is made active,
     * nothing plays. Null when the queue is gone.
     */
    suspend fun removedQueue(queueId: Long): RemovedQueueView? {
        val queue = playbackController.peekQueue(queueId) ?: return null
        val from = queue.cursorIndex.coerceAtLeast(0)
        return RemovedQueueView(
            next = queue.entries.drop(from).map { RemovedQueueView.Track(it.title, it.artist) },
            position = queue.cursorEntry?.let { queue.cursorIndex + 1 },
            total = queue.size
        )
    }

    /** The picker's "New queue": created and filled in one go. */
    fun createAndAdd(name: String, account: org.tegro.yamp.domain.account.AccountId) {
        val request = mode.value as? QueueSwitcherRequest.AddTo ?: return
        playbackController.createQueueWith(name, request.tracks, request.account, account.value)
    }

    private fun QueueSummary.toRow(): QueueRowState {
        val current = current
        val duration = current?.durationMs ?: 0L
        return QueueRowState(
            id = queue.id,
            name = queue.name,
            kind = queue.kind,
            trackTitle = current?.title,
            artist = current?.artist,
            coverUrl = current?.coverUrl,
            progress = if (current != null && duration > 0L) (queue.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            position = current?.let { it.position + 1 },
            total = size,
            isActive = isActive,
            keepHistory = queue.kind == QueueKind.RADIO && queue.keepHistory,
            account = queue.account,
            offlineMix = queue.origin == PlaybackController.OFFLINE_MIX_ORIGIN
        )
    }

    private companion object {
        const val PROBE_INTERVAL_MS = 10_000L
    }
}
