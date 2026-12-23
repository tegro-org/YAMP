package org.tegro.yamp.presentation.account

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.tegro.yamp.data.account.AccountSessionManager
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.domain.repository.AuthRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** The signed-in directory, its order and each account's own settings. */
@HiltViewModel
class AccountViewModel @Inject constructor(
    authRepository: AuthRepository,
    private val session: AccountSessionManager,
    private val accountContext: org.tegro.yamp.data.account.AccountContext,
    jellyfinStore: org.tegro.yamp.data.provider.jellyfin.JellyfinAccountStore,
    private val jellyfinSession: org.tegro.yamp.data.provider.jellyfin.JellyfinAccountSession,
    private val signedInAccounts: org.tegro.yamp.data.account.SignedInAccounts,
    private val qualityStore: org.tegro.yamp.data.player.AccountQualityStore,
    private val soundMode: org.tegro.yamp.data.player.SoundMode,
    private val playbackController: org.tegro.yamp.data.player.PlaybackController,
    private val settings: org.tegro.yamp.domain.repository.SettingsRepository,
    private val downloadTriggers: org.tegro.yamp.data.download.DownloadTriggers,
    localOverview: org.tegro.yamp.data.provider.local.LocalOverviewModel,
    plusGate: org.tegro.yamp.data.account.PlusGate
) : ViewModel() {

    /** The Yandex accounts without Plus (D101) and the developer option that lifts the rule. */
    val plusBlocked: StateFlow<Set<String>> = plusGate.blocked
    val allowWithoutPlus: StateFlow<Boolean> =
        settings.allowYandexWithoutPlus.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val storageErrors = session.storageErrors
    val directory = signedInAccounts.accounts

    /** This device's sources, tracks and scan, for the card's lines. */
    val localOverview: StateFlow<org.tegro.yamp.data.provider.local.LocalOverview> = localOverview.overview

    /** The volumes that are not connected (id → name): what lists dim (D96). */
    val absentVolumes: StateFlow<Map<String, String>> = localOverview.overview
        .map { o -> o.sources.filter { it.state == org.tegro.yamp.data.provider.local.SourceState.ABSENT }.associate { it.volumeId to it.volumeName } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Auto-download per account; an account without its own choice keeps the former global switch. */
    val autoDownloads: StateFlow<Map<String, Boolean>> =
        settings.accountAutoDownloads.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val globalAutoDownload: StateFlow<Boolean> =
        settings.autoDownloadLikedTracks.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Saves [account]'s auto-download; turned on, its liked tracks not on the device yet start downloading. */
    fun setAutoDownload(account: String, enabled: Boolean) {
        viewModelScope.launch {
            if (!signedInAccounts.isSignedIn(account)) return@launch
            settings.setAccountAutoDownload(account, enabled)
            if (enabled && signedInAccounts.isSignedIn(account)) downloadTriggers.switchTurnedOn(AccountId(account))
        }
    }

    /** Quality per account (canvas `qa-*`): every stored choice; an account without one follows [globalCompatible]. */
    val qualityChoices: StateFlow<Map<String, Boolean>> = qualityStore.choices
    val globalCompatible: StateFlow<Boolean> = soundMode.compatible

    /** The network in use is metered: the "metered" choices apply now. */
    val nowMetered: StateFlow<Boolean> = qualityStore.metered

    /**
     * Saves [account]'s choice for [metered] networks. When it changes what the playing account gets now, the
     * playback follows as with the old global switch (links dropped; a lossless track playing in "compatible"
     * restarts from its position).
     */
    fun setQuality(account: String, metered: Boolean, choice: SoundChoice) {
        val compatible = choice != SoundChoice.BEST
        val economy = choice == SoundChoice.ECONOMY
        viewModelScope.launch {
            if (!signedInAccounts.isSignedIn(account)) return@launch
            qualityStore.set(account, metered, compatible, economy)
            val key = org.tegro.yamp.domain.repository.SettingsRepository.accountQualityKey(account, metered)
            val economyKey = org.tegro.yamp.domain.repository.SettingsRepository.accountEconomyKey(account, metered)
            kotlinx.coroutines.withTimeoutOrNull(QUALITY_SAVE_WAIT_MS) {
                qualityStore.choices.first { it[key] == compatible && (it[economyKey] == true) == economy }
            }
            val playing = playbackController.nowPlayingItem.value?.account
            if (playing?.value == account && accountContext.queueOwner() == playing && nowMetered.value == metered) {
                playbackController.onSoundModeChanged(soundMode.compatibleFor(playing))
            }
        }
    }

    /** The Jellyfin accounts for Settings → Accounts, with the markers they have among all accounts (D78). */
    val jellyfinRows: StateFlow<List<JellyfinAccountRow>> =
        kotlinx.coroutines.flow.combine(jellyfinStore.accounts, directory, ::buildJellyfinRows)
            .stateIn(viewModelScope, SharingStarted.Eagerly, buildJellyfinRows(jellyfinStore.accounts.value, directory.value))

    private fun buildJellyfinRows(
        jellyfin: List<org.tegro.yamp.data.provider.jellyfin.JellyfinAccount>,
        accounts: List<org.tegro.yamp.domain.account.ProviderAccount>
    ): List<JellyfinAccountRow> {
        val tags = providerAccountTags(accounts).associateBy { it.key }
        return jellyfin.mapNotNull { account ->
            val tag = tags[account.id.value] ?: return@mapNotNull null
            val service = "Jellyfin ${account.serverVersion}".trimEnd()
            JellyfinAccountRow(tag, "$service · ${account.serverUrl.substringAfter("://")}")
        }
    }

    /** A drop after a drag, or «Выше» / «Ниже»: [key] to [index] of the list. */
    fun moveAccount(key: String, index: Int) = signedInAccounts.move(key, index)

    val allAccounts: StateFlow<List<UserAccount>> = authRepository.allAccounts

    fun logoutAllYandex(expectedUids: Set<String>) {
        session.launch { logoutAll(expectedUids) }
    }

    fun removeAccount(id: AccountId) {
        when (id.provider) {
            Provider.YANDEX -> session.launch { removeAccount(id.id) }
            Provider.JELLYFIN -> session.launch { if (!jellyfinSession.signOut(id)) storageFailed() }
            else -> Unit // This device leaves with its last folder in Sources.
        }
    }

    // Debug: test sign-out without losing credentials
    val hiddenAccounts: StateFlow<List<UserAccount>> = authRepository.hiddenAccounts

    fun hideAccount(uid: String) {
        session.launch { hideAccount(uid) }
    }

    fun unhideAccount(uid: String) {
        session.launch { unhideAccount(uid) }
    }

    private companion object {
        const val QUALITY_SAVE_WAIT_MS = 2_000L
    }
}
