package org.tegro.yamp.presentation

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasScrollAction
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.account.toProviderAccount
import org.tegro.yamp.domain.model.UserAccount
import org.tegro.yamp.presentation.account.accountEntries
import org.tegro.yamp.presentation.account.AddAccountChooser
import org.tegro.yamp.presentation.account.JellyfinAccountRow
import org.tegro.yamp.presentation.account.JellyfinSignInActions
import org.tegro.yamp.presentation.account.JellyfinSignInSheet
import org.tegro.yamp.presentation.account.JellyfinSignInUiState
import org.tegro.yamp.presentation.account.JellyfinSignInUiState.AddressCheck
import org.tegro.yamp.presentation.account.providerAccountTags
import org.tegro.yamp.presentation.hifi.ArtworkTint
import org.tegro.yamp.presentation.main.components.SettingsPage
import org.tegro.yamp.presentation.main.components.SettingsUiState
import org.tegro.yamp.presentation.hifi.HiFiBackdrop
import org.tegro.yamp.presentation.hifi.LocalArtworkTint
import org.tegro.yamp.provider.jellyfin.ServerCheck
import org.tegro.yamp.ui.theme.YandexMusicTheme

/** Phase 4 step 21: the Jellyfin sign-in and accounts, per the step-20 canvas (section 9). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7, application = Application::class)
class JellyfinScreenshotsTest {

    @get:Rule
    val compose = createComposeRule()

    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))

    private val options = RoborazziOptions(
        recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5),
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f)
    )

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            YandexMusicTheme {
                CompositionLocalProvider(LocalArtworkTint provides tint) {
                    Box(Modifier.fillMaxSize()) {
                        HiFiBackdrop(tint = tint)
                        content()
                    }
                }
            }
        }
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun snap(name: String) = captureScreenRoboImage("src/test/screenshots/$name.png", options)

    private val found = AddressCheck.Found("Home Media", "10.10.3", quickConnect = true)

    private fun signIn(state: JellyfinSignInUiState) = show { JellyfinSignInSheet(state, JellyfinSignInActions(), onDismiss = {}) }

    @Test
    fun addAccountChooser() {
        show { AddAccountChooser(onYandex = {}, onJellyfin = {}, onDismiss = {}, onLocal = {}) }
        snap("jellyfin_add_chooser")
    }

    @Test
    fun addressChecking() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = AddressCheck.Checking))
        snap("jellyfin_address_checking")
    }

    @Test
    fun addressFoundWithQuickConnect() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = found, way = JellyfinSignInUiState.Way.QUICK_CONNECT))
        snap("jellyfin_address_found")
    }

    @Test
    fun addressUnreachable() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = AddressCheck.Unreachable))
        snap("jellyfin_address_unreachable")
    }

    @Test
    fun addressNotJellyfin() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = AddressCheck.NotJellyfin))
        snap("jellyfin_address_not_jellyfin")
    }

    @Test
    fun addressPlainHttpRefused() {
        signIn(JellyfinSignInUiState(address = "http://music.example.org", check = AddressCheck.Bad(ServerCheck.BadAddress.Reason.NOT_HTTPS)))
        snap("jellyfin_address_http")
    }

    @Test
    fun quickConnectCodeWaiting() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = found, way = JellyfinSignInUiState.Way.QUICK_CONNECT, code = "482915"))
        snap("jellyfin_quick_connect_code")
    }

    @Test
    fun quickConnectApproved() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = found, way = JellyfinSignInUiState.Way.QUICK_CONNECT, code = "482915", approved = true, busy = true))
        snap("jellyfin_quick_connect_approved")
    }

    @Test
    fun passwordWithAWrongPassword() {
        signIn(
            JellyfinSignInUiState(
                address = "https://music.example.org", check = found, way = JellyfinSignInUiState.Way.PASSWORD,
                user = "alex", password = "secret", error = JellyfinSignInUiState.Failure.WRONG_CREDENTIALS
            )
        )
        snap("jellyfin_password_wrong")
    }

    @Test
    fun duplicateRefused() {
        signIn(JellyfinSignInUiState(address = "https://music.example.org", check = found, user = "alex", duplicate = "alex · Home Media"))
        snap("jellyfin_duplicate")
    }

    // Settings → Accounts (D117): a page of the settings, one list of every provider's accounts
    @Composable
    private fun AccountsPageOf(
        entries: List<org.tegro.yamp.presentation.account.AccountEntry>,
        wheelLeft: Boolean = true,
        debug: org.tegro.yamp.presentation.account.AccountDebugActions? = null
    ) = SettingsAt(
        SettingsPage.ACCOUNT,
        accountsUi(entries, quality = noQualityChoices(), debugActions = debug),
        SettingsUiState(steeringWheelOnLeft = wheelLeft)
    )

    private val me = UserAccount(uid = "1", login = "me", displayName = "Тестовый Аккаунт", token = "t")
    private val car = UserAccount(uid = "2", login = "car", displayName = "Машина", token = "t")
    private val alex = testJellyfinRow()

    @Test
    fun accountsWithJellyfin() {
        show { AccountsPageOf(accountEntries(listOf(me, car), listOf(alex), emptyList())) }
        snap("jellyfin_accounts")
    }

    /**
     * A head unit (1760×720 px, ≈ 1173×480 dp) with 2 Yandex + 1 Jellyfin accounts and the debug rows on: the page
     * is one scroll, so "Add account" under the list is reachable (Group queues moved to Interface).
     */
    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun accountsOnTheHeadUnitScrolledToTheBottom() {
        // A saved order with Jellyfin last: the bottom of the list is where it is checked
        val order = listOf(AccountId.yandex("1").value, AccountId.yandex("2").value, alex.tag.key)
        show {
            AccountsPageOf(
                accountEntries(listOf(me, car), listOf(alex), order),
                debug = org.tegro.yamp.presentation.account.AccountDebugActions(emptyList(), {}, {})
            )
        }
        // To the very end, as a finger would (the right pane is the second scroll); the paused clock needs the frames by hand
        val pane = compose.onAllNodes(hasScrollAction(), useUnmergedTree = true)[1].fetchSemanticsNode()
        compose.runOnUiThread { pane.config[SemanticsActions.ScrollBy].action?.invoke(0f, 10_000f) }
        repeat(5) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        compose.onNodeWithText(context.getString(org.tegro.yamp.R.string.add_account_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(org.tegro.yamp.R.string.settings_group_queues)).assertDoesNotExist()
        snap("jellyfin_accounts_head_unit_bottom")
    }

    // ── Account order (D90, canvas `ac-order*`): one flat list, a Y / J badge on every row, ≡ and ⋮ ──────────
    private val anna = UserAccount(uid = "1", login = "anna", displayName = "Anna", token = "t")
    private val rock = UserAccount(uid = "2", login = "rock", displayName = "Rock", token = "t")
    private val homeRow = testJellyfinRow("dev · Home Media", "Jellyfin 10.10.3 · 10.0.2.2:8096")

    @Composable
    private fun OrderedAccounts(wheelLeft: Boolean = true, one: Boolean = false) = AccountsPageOf(
        accountEntries(
            if (one) listOf(anna) else listOf(anna, rock),
            if (one) emptyList() else listOf(homeRow),
            // A mixed order: Anna · Home Media · Rock
            listOf(AccountId.yandex("1").value, homeRow.tag.key, AccountId.yandex("2").value)
        ),
        wheelLeft = wheelLeft
    )

    @Test
    fun accountOrderPhone() {
        show { OrderedAccounts() }
        snap("accounts_order")
    }

    @Test
    fun accountOrderOneAccount() {
        show { OrderedAccounts(one = true) }
        snap("accounts_order_one")
    }

    @Test
    fun accountOrderMenuOnTheFirstRow() {
        show { OrderedAccounts() }
        val more = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>().getString(org.tegro.yamp.R.string.cd_account_menu)
        compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(more))[0].performClick()
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        snap("accounts_order_menu")
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun accountOrderHeadUnitLeftHandMenuOnTheLastRow() {
        show { OrderedAccounts(wheelLeft = true) }
        snap("accounts_order_head_left")
        val more = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>().getString(org.tegro.yamp.R.string.cd_account_menu)
        compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(more))[2].performClick()
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        snap("accounts_order_head_left_menu")
    }

    @Test
    @Config(qualifiers = "w1173dp-h480dp-land-hdpi")
    fun accountOrderHeadUnitRightHand() {
        show { OrderedAccounts(wheelLeft = false) }
        snap("accounts_order_head_right")
    }

    @Test
    fun mergedSearchWithBadges() {
        // Step 24 (canvas `sr-results`): one list per type from both services, a provider badge on every row
        fun t(provider: String, id: String, title: String, artist: String) = org.tegro.yamp.domain.media.Track(
            ref = org.tegro.yamp.domain.queue.TrackRef.of(provider, id), title = title,
            artists = listOf(org.tegro.yamp.domain.media.ArtistBrief(null, artist)), album = null, durationMs = 200_000L,
            cover = null, explicit = false
        )
        val results = listOf(
            t("yandex", "1", "Группа крови", "Кино"),
            t("jellyfin@srv1", "j1", "Группа крови", "Кино"),
            t("yandex", "2", "Звезда по имени Солнце", "Кино"),
            t("jellyfin@srv1", "j2", "Кукушка", "Кино")
        )
        val artists = listOf(
            org.tegro.yamp.domain.media.Artist(org.tegro.yamp.domain.queue.MediaRef("yandex", "artist", "7"), "Кино", null),
            org.tegro.yamp.domain.media.Artist(org.tegro.yamp.domain.queue.MediaRef("jellyfin@srv1", "artist", "a1"), "Кино", null)
        )
        // The rows show provider badges, not accounts: one account stands for every result here
        val found = org.tegro.yamp.domain.account.AccountId.yandex("1001")
        show {
            org.tegro.yamp.presentation.main.SearchScreen(
                query = "кино", onQueryChange = {}, results = results.foundBy(found), weeklyHits = emptyList(), trendTracks = emptyList(),
                isSearching = false, currentTrackId = null, isPlaying = false,
                onResultClick = { _, _, _ -> }, onChartClick = { _, _ -> }, onChartPlay = { _, _, _ -> }, onPlayResults = { _, _ -> }, onToggleLike = { _, _ -> }, artists = artists.foundBy(found), badges = true,
                onArtistClick = { _, _ -> }, onAlbumClick = { _, _ -> }, likedIdsByAccount = emptyMap()
            )
        }
        snap("jellyfin_search_merged")
    }
}
