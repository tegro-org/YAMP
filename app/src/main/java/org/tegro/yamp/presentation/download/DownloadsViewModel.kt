package org.tegro.yamp.presentation.download

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.tegro.yamp.data.account.PlusGate
import org.tegro.yamp.data.account.SignedInAccounts
import org.tegro.yamp.data.cache.DownloadOriginEntity
import org.tegro.yamp.data.cache.DownloadTrack
import org.tegro.yamp.data.cache.Downloads
import org.tegro.yamp.data.download.DownloadActivity
import org.tegro.yamp.data.download.DownloadPlan
import org.tegro.yamp.data.download.DownloadPlanner
import org.tegro.yamp.data.download.Expansion
import org.tegro.yamp.data.download.ItemDownloads
import org.tegro.yamp.data.download.ItemExpansion
import org.tegro.yamp.data.download.ItemSpec
import org.tegro.yamp.data.download.ItemState
import org.tegro.yamp.data.download.LikedDownloads
import org.tegro.yamp.data.download.toDownloadTrack
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.fitsQueueOf
import javax.inject.Inject

/** What the screens say about a download that did not start. */
enum class DownloadMessage { REFUSED, LOAD_FAILED, NOTHING }

/** The dialogs of the download flows (docs/downloads.md, Flows; boards `p5-dl-*`), one at a time. */
sealed interface DownloadAsk {
    /** The item is being expanded ("Counting…") with Cancel. */
    data class Counting(val title: String) : DownloadAsk

    /** "N tracks, about X MB" with Download / Cancel; when it does not fit, only Close. */
    data class Size(val title: String, val plan: DownloadPlan) : DownloadAsk

    /** Cancel in a first run: stop and keep, remove all, or dismiss (the download goes on). */
    data class CancelRun(val items: List<ItemState>, val names: List<String>, val likes: Boolean) : DownloadAsk

    /** «Remove download», confirmed. [freed] bytes are about what it frees. */
    data class Remove(val item: ItemState, val name: String, val freed: Long) : DownloadAsk
}

/**
 * Starting, cancelling and removing downloads from the screens (5a-6, step 5): the size popup for the user's taps, the first-run
 * Cancel prompt, the removal confirmation. The work itself is [ItemDownloads]'s; the dialogs are drawn by [DownloadHost].
 */
@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val items: ItemDownloads,
    private val expansion: ItemExpansion,
    private val planner: DownloadPlanner,
    private val likes: LikedDownloads,
    private val plusGate: PlusGate,
    private val accounts: SignedInAccounts,
    private val activity: DownloadActivity
) : ViewModel() {
    /** Every item with its counts and phase, for the menus that name their download. */
    val states: StateFlow<List<ItemState>> = items.items
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), items.itemsNow())

    /** What the account's menu says about [track]: the items of that account that hold it (docs/downloads.md, "The track menu"). */
    suspend fun holdersOf(account: AccountId, trackId: String): List<DownloadOriginEntity> = items.holdersOf(account, trackId)

    private val _ask = MutableStateFlow<DownloadAsk?>(null)
    val ask: StateFlow<DownloadAsk?> = _ask.asStateFlow()

    private val _messages = MutableSharedFlow<DownloadMessage>(extraBufferCapacity = 4)
    val messages: SharedFlow<DownloadMessage> = _messages.asSharedFlow()

    private var counting: Job? = null
    private var onConfirm: (suspend () -> Unit)? = null

    init {
        // The run ended while the prompt was open: there is nothing left to cancel
        items.items.onEach { states ->
            val open = _ask.value as? DownloadAsk.CancelRun ?: return@onEach
            val live = open.items.mapNotNull { shown -> states.firstOrNull { it.id == shown.id } }
            if (live.none { it.cancelAsks }) _ask.value = null
        }.launchIn(viewModelScope)
    }

    /** A ref can reject a wrong server, never supply a missing owner. */
    fun accountFor(track: Track, given: AccountId?): AccountId? =
        given?.takeIf { track.ref.fitsQueueOf(it) && accounts.isSignedIn(it.value) }

    /** The name an account goes by in the dialogs. */
    fun accountName(account: AccountId): String = accounts.current().firstOrNull { it.id == account }?.displayName ?: account.id

    // --- start ---

    /** Downloads an album, artist, playlist or folder of [account]: the popup counts it first. */
    fun downloadItem(spec: ItemSpec) {
        val generation = activity.generation(spec.account)
        if (!allowed(spec.account, generation)) return
        val ref = MediaRef.parse(spec.itemRef)?.takeIf { it.fitsQueueOf(spec.account) } ?: return fail(DownloadMessage.LOAD_FAILED)
        dismiss()
        _ask.value = DownloadAsk.Counting(spec.title)
        counting = viewModelScope.launch {
            when (val answer = expansion.expand(spec.account, spec.type, ref, spec.expand, fresh = false)) {
                is Expansion.Found -> offer(spec, generation, answer.value.tracks.map { it.toDownloadTrack() }, replace = answer.value.complete)
                else -> fail(DownloadMessage.LOAD_FAILED)
            }
        }
    }

    /** Downloads one song of [account] (its track menu). */
    fun downloadSong(account: AccountId, track: Track) {
        val generation = activity.generation(account)
        if (!allowed(account, generation)) return
        if (!track.ref.fitsQueueOf(account)) return fail(DownloadMessage.LOAD_FAILED)
        dismiss()
        val title = track.title
        val spec = ItemSpec(account, Downloads.SONG, track.ref.value, title, track.artists.joinToString { it.name }.ifEmpty { null }, null)
        counting = viewModelScope.launch {
            offer(spec, generation, listOf(track.toDownloadTrack()), replace = true)
        }
    }

    /** The header button: [account]'s likes / favourites as one item. */
    fun downloadLikes(account: AccountId) {
        val generation = activity.generation(account)
        if (!allowed(account, generation)) return
        dismiss()
        _ask.value = DownloadAsk.Counting(accountName(account))
        counting = viewModelScope.launch {
            val tracks = likes.likedOf(account)
            if (tracks == null) fail(DownloadMessage.LOAD_FAILED)
            else offer(ItemSpec.likes(account), generation, tracks, replace = false)
        }
    }

    /** «Download all collection»: the likes of every account, one popup with the totals. */
    fun downloadAll(title: String) {
        val every = likes.signedIn().filter { items.eligible(it) }.associateWith(activity::generation)
        dismiss()
        _ask.value = DownloadAsk.Counting(title)
        counting = viewModelScope.launch {
            val lists = every.keys.mapNotNull { account -> likes.likedOf(account)?.let { account to it } }
            if (lists.isEmpty()) return@launch fail(DownloadMessage.NOTHING)
            val plan = planner.plan(lists)
            show(title, plan) {
                lists.forEach { (owner, tracks) -> start(ItemSpec.likes(owner), every.getValue(owner), tracks, replace = false) }
            }
        }
    }

    private suspend fun offer(spec: ItemSpec, generation: Long, tracks: List<DownloadTrack>, replace: Boolean) {
        if (tracks.isEmpty()) return fail(DownloadMessage.NOTHING)
        if (!items.eligible(spec.account, generation)) return fail(DownloadMessage.LOAD_FAILED)
        val title = spec.title.ifEmpty { accountName(spec.account) }
        show(title, planner.plan(listOf(spec.account to tracks))) { start(spec, generation, tracks, replace) }
    }

    private suspend fun start(spec: ItemSpec, generation: Long, tracks: List<DownloadTrack>, replace: Boolean) {
        if (!allowed(spec.account, generation)) return
        if (items.start(spec, tracks, replace, requeue = true, userAsked = true, generation = generation) == null) {
            _messages.tryEmit(DownloadMessage.LOAD_FAILED)
        }
    }

    private fun show(title: String, plan: DownloadPlan, start: suspend () -> Unit) {
        onConfirm = start
        _ask.value = DownloadAsk.Size(title, plan)
    }

    private fun fail(message: DownloadMessage) {
        _ask.value = null
        _messages.tryEmit(message)
    }

    /** A Plus-blocked account is refused with the existing message, and nothing is written. */
    private fun allowed(account: AccountId, generation: Long): Boolean {
        if (account.provider == Provider.LOCAL) return false
        if (plusGate.blocks(account)) {
            _messages.tryEmit(DownloadMessage.REFUSED)
            return false
        }
        if (items.eligible(account, generation)) return true
        _messages.tryEmit(DownloadMessage.LOAD_FAILED)
        return false
    }

    /** The popup's Download. */
    fun confirm(shown: DownloadAsk.Size) {
        if (_ask.value !== shown) return
        val start = onConfirm
        onConfirm = null
        _ask.value = null
        if (start != null) viewModelScope.launch { start() }
    }

    /** The popup's Cancel / Close or a tap outside: nothing was written. */
    fun dismiss() {
        counting?.cancel()
        onConfirm = null
        _ask.value = null
    }

    // --- cancel ---

    /** Cancel of the items [ids]: in a first run it asks, later it just stops (Stop keeps the file in progress). */
    fun cancel(ids: Collection<Long>) {
        dismiss()
        val states = items.itemsNow().filter { it.id in ids }
        val (asking, later) = states.partition { it.cancelAsks }
        viewModelScope.launch { later.forEach { items.stop(it.id) } }
        if (asking.isNotEmpty()) _ask.value = DownloadAsk.CancelRun(asking, asking.map { nameOf(it.origin) }, asking.all { it.isLikes })
    }

    /** The header button's dialog: [account]'s likes item. */
    fun cancelLikes(account: AccountId) = cancel(items.likesOf(listOf(account)).map { it.id })

    /** «Stop and keep what's downloaded». */
    fun stopKeep(prompt: DownloadAsk.CancelRun) {
        if (_ask.value !== prompt) return
        _ask.value = null
        viewModelScope.launch { prompt.items.forEach { items.stop(it.id) } }
    }

    /** «Remove all downloaded songs»: the item goes (a likes item also switches its account's auto-download off). */
    fun stopRemove(prompt: DownloadAsk.CancelRun) {
        if (_ask.value !== prompt) return
        _ask.value = null
        viewModelScope.launch { prompt.items.forEach { items.remove(it.id) } }
    }

    // --- remove ---

    /** «Remove download» of an item or a single song: confirmed first. */
    fun askRemove(origin: DownloadOriginEntity) {
        val state = items.itemsNow().firstOrNull { it.id == origin.id && it.origin.account == origin.account } ?: return
        dismiss()
        counting = viewModelScope.launch { _ask.value = DownloadAsk.Remove(state, nameOf(origin), items.freedBytes(origin.id)) }
    }

    fun confirmRemove(ask: DownloadAsk.Remove) {
        if (_ask.value !== ask) return
        _ask.value = null
        viewModelScope.launch { items.remove(ask.item.id) }
    }

    private fun nameOf(origin: DownloadOriginEntity): String =
        if (origin.type == Downloads.LIKES || origin.type == Downloads.FAVOURITES) accountName(AccountId(origin.account)) else origin.title

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
