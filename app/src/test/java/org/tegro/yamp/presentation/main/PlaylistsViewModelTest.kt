package org.tegro.yamp.presentation.main

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import org.tegro.yamp.R
import org.tegro.yamp.data.player.fakes.FakeAuthRepository
import org.tegro.yamp.data.player.fakes.FixedYandexClients
import org.tegro.yamp.data.provider.yandex.YandexPlaylists
import org.tegro.yamp.data.provider.yandex.cache.PlaylistCacheManager
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.data.provider.yandex.repository.LibraryRepository
import org.tegro.yamp.data.provider.yandex.repository.UserPlaylistsRepository
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistUnavailableReason
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.presentation.common.id

/**
 * Step 5 of docs/playlist-editing.md: every edit goes through the target account's `PlaylistEdit`, whichever provider
 * it is; the ViewModel never branches on the service. The accounts are in-memory [FakePlaylistProvider]s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaylistsViewModelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    private val contextYandex = FakePlaylistProvider(AccountId.yandex("101"))
    private val otherYandex = FakePlaylistProvider(AccountId.yandex("202"))
    private val jellyfin = FakePlaylistProvider(AccountId.jellyfin("srv", "u1"))
    private val device = FakePlaylistProvider(AccountId.local(), PlaylistOp.entries.toSet() - PlaylistOp.SET_PUBLIC)

    private val all = listOf(contextYandex, otherYandex, jellyfin, device)
    private var contextAccount = contextYandex.account
    private var signedIn: List<MusicProvider> = all

    private val accounts = object : PlaylistAccounts {
        override fun provider(account: AccountId) = signedIn.firstOrNull { it.account == account }
        override val rootAccount: kotlinx.coroutines.flow.Flow<AccountId?> = kotlinx.coroutines.flow.flowOf(contextAccount)
        override fun rootAccountNow(): AccountId? = contextAccount
    }

    private fun viewModel(): PlaylistsViewModel {
        val api = Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(OkHttpClient.Builder().addInterceptor(notFound).build())
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build().create(YandexMusicApi::class.java)
        val auth = FakeAuthRepository()
        val cache = PlaylistCacheManager(context, json)
        val repository = UserPlaylistsRepository(FixedYandexClients(api), LibraryRepository(FixedYandexClients(api), auth, cache), cache)
        return PlaylistsViewModel(context.resources, YandexPlaylists(repository), accounts)
    }

    private val notFound = Interceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("")
            .body("""{"error":{"name":"not-found"}}""".toResponseBody("application/json".toMediaType())).build()
    }

    @Before fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun resetDispatcher() = Dispatchers.resetMain()

    private fun str(res: Int, vararg args: Any) = context.getString(res, *args)

    /** Runs [body] with the ViewModel's messages collected into the list it gets. */
    private fun withViewModel(body: suspend (PlaylistsViewModel, MutableList<String>) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val vm = viewModel()
        val said = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.messages.collect { said += it } }
        body(vm, said)
    }

    // region Edits reach the account's own editor

    @Test
    fun anEditReachesOnlyTheEditorOfItsAccount() = withViewModel { vm, said ->
        for (provider in all) {
            val others = all - provider
            val list = provider.seed("Mine", "1", "2")
            val before = others.map { it.calls.size }

            vm.rename(list, " New ", provider.account)
            vm.addTracks(list, listOf(provider.track("3")), provider.account)
            vm.removeTrack(list, "1", account = provider.account)
            vm.delete(list, provider.account)

            assertEquals("${provider.account}: its own calls", 4, provider.calls.size)
            assertEquals("${provider.account}: nobody else's", before, others.map { it.calls.size })
        }
        assertEquals("rename, add, remove and delete said so, per account", 4 * all.size, said.size)
    }

    @Test
    fun aNonContextYandexAccountIsEditedThroughItsOwnEditor() = withViewModel { vm, _ ->
        val list = otherYandex.seed("Other", "1")

        vm.addTracks(list, listOf(otherYandex.track("2")), otherYandex.account)

        assertEquals(listOf("1", "2"), otherYandex.idsOf(list.ref))
        assertTrue(contextYandex.calls.isEmpty())
    }

    @Test
    fun createGoesToTheNamedAccountAndIsPrivate() = withViewModel { vm, said ->
        vm.createWith("From device", listOf(device.track("a"), device.track("b")), device.account)
        vm.createWith("On server", listOf(jellyfin.track("x")), jellyfin.account)
        vm.create("Empty", contextYandex.account)

        assertEquals(1, device.refs().size)
        assertEquals(listOf("a", "b"), device.idsOf(device.refs().single()))
        assertEquals(false, device.isPublic(device.refs().single()))
        assertEquals(1, jellyfin.refs().size)
        assertEquals("a playlist without tracks goes to the account named", 1, contextYandex.refs().size)
        assertEquals(
            listOf(
                context.resources.getQuantityString(R.plurals.playlist_msg_added_many, 2, 2, "From device"),
                str(R.string.playlist_msg_added, "On server"),
                str(R.string.playlist_msg_created, "Empty")
            ),
            said
        )
    }

    @Test
    fun aNewPlaylistOfOneOfTwoYandexAccountsIsThatAccountsOnly() = withViewModel { vm, _ ->
        vm.createWith("Second", listOf(otherYandex.track("1")), otherYandex.account)
        vm.createWith("First", listOf(otherYandex.track("2")), contextYandex.account)

        assertEquals(1, otherYandex.refs().size)
        assertEquals(1, contextYandex.refs().size)
    }

    @Test
    fun aPlaylistIsOpenedAndEditedThroughItsAccountAndReloadsAfterTheEdit() = withViewModel { vm, _ ->
        val list = jellyfin.seed("Server list", "1", "2", "3")

        vm.open(list, jellyfin.account)
        assertEquals(listOf("1", "2", "3"), vm.opened.value?.tracks?.map { it.id })
        assertFalse(vm.opened.value!!.isLoading)

        vm.rename(list, "Renamed", jellyfin.account)
        vm.addTracks(list, listOf(jellyfin.track("4")), jellyfin.account)

        assertEquals("Renamed", vm.opened.value?.playlist?.title)
        assertEquals(listOf("1", "2", "3", "4"), vm.opened.value?.tracks?.map { it.id })
        vm.close()
    }

    @Test
    fun aDeletedOpenedPlaylistCloses() = withViewModel { vm, _ ->
        val list = device.seed("Doomed", "1")
        vm.open(list, device.account)

        vm.delete(list, device.account)

        assertNull(vm.opened.value)
        assertTrue(device.refs().isEmpty())
    }

    @Test
    fun aWriteMadeElsewhereRefreshesTheOpenedPlaylist() = withViewModel { vm, _ ->
        val list = device.seed("Shared", "1", "2")
        vm.open(list, device.account)

        device.changeElsewhere(list.ref, listOf("2", "1", "9"))

        assertEquals(listOf("2", "1", "9"), vm.opened.value?.tracks?.map { it.id })
        vm.close()
    }

    // endregion

    // region Picker and capabilities

    @Test
    fun thePickerListsTheTargetAccountSPlaylistsAndFollowsItsChanges() = withViewModel { vm, _ ->
        device.seed("One", "1")
        vm.loadPickerFor(device.track("1"), device.account)
        assertEquals(listOf("One"), vm.pickerPlaylists.value?.map { it.title })

        vm.create("Two", device.account)
        vm.createWith("Three", listOf(device.track("2")), device.account)

        assertEquals(listOf("One", "Two", "Three"), vm.pickerPlaylists.value?.map { it.title })
    }

    @Test
    fun thePickerOfAnAccountThatIsNotSignedInIsEmpty() = withViewModel { vm, _ ->
        signedIn = listOf(contextYandex)

        vm.loadPickerFor(jellyfin.track("1"), jellyfin.account)

        assertEquals(emptyList<Playlist>(), vm.pickerPlaylists.value)
    }

    @Test
    fun canAddToPlaylistFollowsTheAccountsCapability() = withViewModel { vm, _ ->
        val readOnly = FakePlaylistProvider(AccountId.jellyfin("old", "u2"), emptySet())
        val addOnly = FakePlaylistProvider(AccountId.jellyfin("half", "u3"), setOf(PlaylistOp.ADD))
        signedIn = all + readOnly + addOnly

        assertTrue("This device", vm.canAddToPlaylist(device.track("1"), device.account))
        assertTrue("Yandex", vm.canAddToPlaylist(otherYandex.track("1"), otherYandex.account))
        assertTrue("Jellyfin", vm.canAddToPlaylist(jellyfin.track("1"), jellyfin.account))
        assertFalse("read-only", vm.canAddToPlaylist(readOnly.track("1"), readOnly.account))
        assertTrue("add without create", vm.canAddToPlaylist(addOnly.track("1"), addOnly.account))
        assertFalse("but no new playlist", vm.canCreatePlaylist(MediaRef.parse(addOnly.track("1").ref.value), addOnly.account))
        assertTrue(vm.canCreatePlaylist(MediaRef.parse(device.track("1").ref.value), device.account))
        signedIn = listOf(contextYandex)
        assertFalse("not signed in", vm.canAddToPlaylist(jellyfin.track("1"), jellyfin.account))
    }

    @Test
    fun anAccountThatCannotTakeTheTrackIsNeverReplacedByTheContextOrTheFirstOne() = withViewModel { vm, said ->
        val yandexTrack = contextYandex.track("1")
        contextYandex.seed("Context's", "9")

        vm.loadPickerFor(yandexTrack, jellyfin.account)
        assertEquals("no playlists of another account are offered", emptyList<Playlist>(), vm.pickerPlaylists.value)
        assertFalse(vm.canAddToPlaylist(yandexTrack, jellyfin.account))
        assertFalse(vm.canCreatePlaylist(MediaRef.parse(yandexTrack.ref.value), jellyfin.account))

        vm.createWith("New", listOf(yandexTrack), jellyfin.account)
        assertEquals(listOf(str(R.string.playlist_msg_failed)), said)
        assertEquals("nothing was created anywhere", listOf(1, 0, 0), listOf(contextYandex, otherYandex, jellyfin).map { it.refs().size })
    }

    @Test
    fun twoUsersOfOneServerEachGetTheirOwnPlaylists() = withViewModel { vm, _ ->
        val sam = FakePlaylistProvider(AccountId.jellyfin("srv", "u2"))
        signedIn = all + sam
        jellyfin.seed("Alex's", "1")
        sam.seed("Sam's", "2")

        vm.loadPickerFor(jellyfin.track("3"), sam.account)
        assertEquals(listOf("Sam's"), vm.pickerPlaylists.value?.map { it.title })
        vm.createWith("Also Sam's", listOf(jellyfin.track("3")), sam.account)

        assertEquals(2, sam.refs().size)
        assertEquals(1, jellyfin.refs().size)
    }

    // endregion

    // region Errors

    @Test
    fun everyErrorKindHasItsOwnMessage() {
        assertEquals(R.string.playlist_msg_changed_elsewhere, playlistErrorMessage(ProviderError.Conflict))
        assertEquals(R.string.playlist_msg_forbidden, playlistErrorMessage(ProviderError.Forbidden))
        assertEquals(R.string.playlist_msg_unsupported, playlistErrorMessage(ProviderError.Unsupported(PlaylistOp.RENAME)))
        // Yandex refuses an account without Plus (HTTP 451): not a connection problem
        assertEquals(R.string.playlist_msg_unavailable, playlistErrorMessage(ProviderError.Unavailable("refused by the service")))
        listOf(ProviderError.Network, ProviderError.Timeout, ProviderError.Unauthorized, ProviderError.NotFound, ProviderError.RateLimited,
            ProviderError.Server(500), ProviderError.Unknown("y")).forEach {
            assertEquals("$it", R.string.playlist_msg_failed, playlistErrorMessage(it))
        }
    }

    @Test
    fun theReadOnlyHintIsPickedByTheCapabilitysReason() {
        assertEquals(R.string.playlist_readonly_hint, org.tegro.yamp.presentation.common.playlistReadonlyHint(PlaylistUnavailableReason.SERVER_VERSION))
        assertEquals(R.string.playlist_readonly_no_plus, org.tegro.yamp.presentation.common.playlistReadonlyHint(PlaylistUnavailableReason.NO_SUBSCRIPTION))
        assertEquals("no particular reason: the general line", R.string.playlist_readonly_hint, org.tegro.yamp.presentation.common.playlistReadonlyHint(null))
    }

    @Test
    fun theEmptyNoteNeedsAPlusButton() {
        val show = { empty: Boolean, ops: Set<PlaylistOp> -> org.tegro.yamp.presentation.common.showsPlaylistsEmptyNote(empty, ops) }
        assertTrue("empty and can create", show(true, PlaylistOp.entries.toSet()))
        assertFalse("empty but read-only: the hint only", show(true, emptySet()))
        assertFalse("add without create", show(true, setOf(PlaylistOp.ADD)))
        assertFalse("not empty", show(false, PlaylistOp.entries.toSet()))
    }

    @Test
    fun aPlaylistTheAccountOnlyLikedIsOpenedAndReadButOffersNoEdit() = withViewModel { vm, said ->
        val liked = otherYandex.seed("Someone else's", "1", "2", "3")
        otherYandex.readOnly += liked.ref

        vm.open(liked, otherYandex.account)

        assertEquals("its tracks load", listOf("1", "2", "3"), vm.opened.value?.tracks?.map { it.id })
        assertTrue("no edit rows: the page's capability is empty for it", vm.supportsOf(otherYandex.account, liked.ref).isEmpty())
        assertFalse(vm.canEdit(otherYandex.account, liked.ref))
        val own = otherYandex.seed("Mine", "4")
        assertEquals("the account's own keep the capability", PlaylistOp.entries.toSet(), vm.supportsOf(otherYandex.account, own.ref))
        assertEquals("the account's «+» is the account's capability, whatever playlist is asked", PlaylistOp.entries.toSet(), vm.supports(otherYandex.account))
        assertTrue(said.isEmpty())
        vm.close()
    }

    @Test
    fun theViewModelPassesTheCapabilitysReasonOn() = withViewModel { vm, _ ->
        val noPlus = FakePlaylistProvider(AccountId.yandex("402"), emptySet()).apply { unavailableReason = PlaylistUnavailableReason.NO_SUBSCRIPTION }
        val old = FakePlaylistProvider(AccountId.jellyfin("old", "u2"), emptySet()).apply { unavailableReason = PlaylistUnavailableReason.SERVER_VERSION }
        signedIn = all + noPlus + old

        assertEquals(PlaylistUnavailableReason.NO_SUBSCRIPTION, vm.unavailableReason(noPlus.account))
        assertEquals(PlaylistUnavailableReason.SERVER_VERSION, vm.unavailableReason(old.account))
        assertNull("a full capability has none", vm.unavailableReason(jellyfin.account))
        assertNull("not signed in", vm.unavailableReason(AccountId.yandex("999")))
    }

    @Test
    fun aFailedEditSaysItsKind() = withViewModel { vm, said ->
        val list = jellyfin.seed("Not mine", "1")

        jellyfin.failNext = ProviderError.Forbidden
        vm.rename(list, "x", jellyfin.account)
        jellyfin.failNext = ProviderError.Unsupported(PlaylistOp.SET_PUBLIC)
        vm.setPublic(list, true, jellyfin.account)
        jellyfin.failNext = ProviderError.Network
        vm.delete(list, jellyfin.account)

        assertEquals(listOf(str(R.string.playlist_msg_forbidden), str(R.string.playlist_msg_unsupported), str(R.string.playlist_msg_failed)), said)
        assertEquals("nothing changed", "Not mine", jellyfin.titleOf(list.ref))
    }

    @Test
    fun aReadOnlyAccountSaysItDoesNotSupportTheAction() = withViewModel { vm, said ->
        val readOnly = FakePlaylistProvider(AccountId.jellyfin("old", "u2"), emptySet())
        signedIn = all + readOnly
        val list = readOnly.seed("Old server", "1")

        vm.rename(list, "x", readOnly.account)

        assertEquals(listOf(str(R.string.playlist_msg_unsupported)), said)
        assertTrue(readOnly.calls.isEmpty())
    }

    @Test
    fun aConflictSaysSoAndReloadsTheOpenedPlaylist() = withViewModel { vm, said ->
        val list = device.seed("Moved", "1", "2", "3")
        vm.open(list, device.account)
        val shown = vm.opened.value!!.tracks.map { it.id }
        // Another writer reorders it and the screen has not heard yet
        device.changeElsewhere(list.ref, listOf("2", "3", "1"), notify = false)

        vm.reorder(list, shown, listOf("2", "1", "3"), device.account)

        assertEquals(str(R.string.playlist_msg_changed_elsewhere), said.last())
        assertEquals(listOf("2", "3", "1"), vm.opened.value?.tracks?.map { it.id })
        assertFalse(vm.opened.value!!.isLoading)
        vm.close()
    }

    @Test
    fun aConflictOfARemoveReloadsToo() = withViewModel { vm, said ->
        val list = jellyfin.seed("Changed", "1", "2")
        vm.open(list, jellyfin.account)
        // The screen still shows [1, 2], the server has [2, 1]: the slot check fails and nothing is removed
        jellyfin.changeElsewhere(list.ref, listOf("2", "1"), notify = false)

        vm.removeTrack(list, "1", jellyfin.account, index = 0)

        assertEquals(listOf("2", "1"), jellyfin.idsOf(list.ref))
        assertEquals(listOf(str(R.string.playlist_msg_changed_elsewhere)), said)
        assertEquals(listOf("2", "1"), vm.opened.value?.tracks?.map { it.id })
        vm.close()
    }

    @Test
    fun aFailedEditOfAnOpenedPlaylistReloadsItInPlace() = withViewModel { vm, said ->
        val list = device.seed("Keep", "1", "2")
        vm.open(list, device.account)

        device.failNext = ProviderError.Network
        vm.rename(list, "x", device.account)

        assertEquals(str(R.string.playlist_msg_failed), said.single())
        assertEquals(listOf("1", "2"), vm.opened.value?.tracks?.map { it.id })
        assertFalse(vm.opened.value!!.isLoading)
        vm.close()
    }

    // endregion

    // region Reorder and remove by slots

    @Test
    fun aDragIsOneMove() = withViewModel { vm, said ->
        val list = jellyfin.seed("Drag", "1", "2", "3", "4")
        vm.open(list, jellyfin.account)

        vm.reorder(list, listOf("1", "2", "3", "4"), listOf("2", "3", "1", "4"), jellyfin.account)

        assertEquals(listOf("move:${list.ref}:0->2"), jellyfin.calls)
        assertEquals(listOf("2", "3", "1", "4"), vm.opened.value?.tracks?.map { it.id })
        assertEquals(str(R.string.playlist_msg_reordered, "Drag"), said.last())
        vm.close()
    }

    @Test
    fun aDragUpIsOneMoveToo() = withViewModel { vm, _ ->
        val list = device.seed("Up", "1", "2", "3", "4")
        vm.open(list, device.account)

        vm.reorder(list, listOf("1", "2", "3", "4"), listOf("1", "4", "2", "3"), device.account)

        assertEquals(listOf("move:${list.ref}:3->1"), device.calls)
        assertEquals(listOf("1", "4", "2", "3"), device.idsOf(list.ref))
        vm.close()
    }

    @Test
    fun aComplexReorderIsASequenceOfMovesThatEndsRight() = withViewModel { vm, _ ->
        val list = device.seed("Many", "1", "2", "3", "4", "5")
        vm.open(list, device.account)

        vm.reorder(list, listOf("1", "2", "3", "4", "5"), listOf("5", "3", "1", "2", "4"), device.account)

        assertTrue(device.calls.size > 1)
        assertEquals(listOf("5", "3", "1", "2", "4"), device.idsOf(list.ref))
        vm.close()
    }

    @Test
    fun aReorderOfADifferentListIsAConflictWithoutAWrite() = withViewModel { vm, said ->
        val list = device.seed("Stale", "1", "2", "3")
        vm.open(list, device.account)

        vm.reorder(list, listOf("1", "2", "9"), listOf("2", "1", "9"), device.account)

        assertTrue(device.calls.isEmpty())
        assertEquals(str(R.string.playlist_msg_changed_elsewhere), said.single())
        vm.close()
    }

    @Test
    fun removingARowNamesItsSlot() = withViewModel { vm, said ->
        val list = jellyfin.seed("Remove", "1", "2", "3")
        vm.open(list, jellyfin.account)

        vm.removeTrack(list, "2", jellyfin.account)

        assertEquals(listOf("remove:${list.ref}:[1]"), jellyfin.calls)
        assertEquals(listOf("1", "3"), vm.opened.value?.tracks?.map { it.id })
        assertEquals(str(R.string.playlist_msg_removed, "Remove"), said.single())
        vm.close()
    }

    @Test
    fun removingFromAListThatIsNotOpenReadsItsCurrentTracks() = withViewModel { vm, _ ->
        val list = device.seed("Closed", "1", "2")

        vm.removeTrack(list, "1", device.account)

        assertEquals(listOf("2"), device.idsOf(list.ref))
    }

    @Test
    fun aTrackListedTwiceIsRemovedByTheRowSIndexOrFromEveryRow() = withViewModel { vm, _ ->
        val list = device.seed("Twice", "1", "2", "1")
        vm.open(list, device.account)

        vm.removeTrack(list, "1", device.account, index = 2)
        assertEquals(listOf("1", "2"), device.idsOf(list.ref))

        device.changeElsewhere(list.ref, listOf("1", "2", "1"))
        vm.removeTrack(list, "1", device.account)
        assertEquals(listOf("2"), device.idsOf(list.ref))
        vm.close()
    }

    // endregion

    // region planMoves

    @Test
    fun planMovesFindsTheSingleDraggedRow() {
        assertEquals(emptyList<PlaylistMove>(), planMoves(listOf("a", "b"), listOf("a", "b")))
        assertEquals(listOf(PlaylistMove(0, 3)), planMoves(listOf("a", "b", "c", "d"), listOf("b", "c", "d", "a")))
        assertEquals(listOf(PlaylistMove(3, 0)), planMoves(listOf("a", "b", "c", "d"), listOf("d", "a", "b", "c")))
        assertEquals(listOf(PlaylistMove(1, 2)), planMoves(listOf("a", "b", "c"), listOf("a", "c", "b")))
    }

    @Test
    fun planMovesAppliesAnythingElseFrontToBack() {
        val shown = listOf("a", "b", "c", "d", "e")
        val new = listOf("e", "c", "a", "b", "d")
        val moves = planMoves(shown, new)!!
        val applied = shown.toMutableList().also { list -> moves.forEach { list.add(it.to, list.removeAt(it.from)) } }
        assertEquals(new, applied)
    }

    @Test
    fun planMovesRefusesAnotherSetOfTracks() {
        assertNull(planMoves(listOf("a", "b"), listOf("a", "c")))
        assertNull(planMoves(listOf("a", "b"), listOf("a")))
    }

    // endregion

    // region Save the queue as a playlist

    @Test
    fun saveQueueAsPlaylistSendsOnlyTheTracksThatFit() = withViewModel { vm, said ->
        val queue = listOf(device.track("1"), jellyfin.track("2"), device.track("3"), contextYandex.track("4"))

        val result = vm.saveQueueAsPlaylist(device.account, "Queue", queue)

        assertEquals(SaveAsPlaylistResult.Saved(2, 4), result)
        assertEquals(listOf("1", "3"), device.idsOf(device.refs().single()))
        assertTrue(jellyfin.calls.isEmpty() && contextYandex.calls.isEmpty())
        assertTrue("the caller says how many", said.isEmpty())
    }

    @Test
    fun saveQueueAsPlaylistCreatesNothingWhenTheAccountCannot() = withViewModel { vm, said ->
        val readOnly = FakePlaylistProvider(AccountId.jellyfin("old", "u2"), setOf(PlaylistOp.ADD))
        signedIn = all + readOnly

        val result = vm.saveQueueAsPlaylist(readOnly.account, "Queue", listOf(readOnly.track("1")))

        assertEquals(SaveAsPlaylistResult.NotSaved, result)
        assertTrue(readOnly.calls.isEmpty() && readOnly.refs().isEmpty())
        assertEquals(listOf(str(R.string.playlist_msg_unsupported)), said)
    }

    @Test
    fun saveQueueAsPlaylistCreatesNothingWhenNoTrackFits() = withViewModel { vm, _ ->
        val result = vm.saveQueueAsPlaylist(device.account, "Queue", listOf(jellyfin.track("1")))

        assertEquals(SaveAsPlaylistResult.Saved(0, 1), result)
        assertTrue(device.refs().isEmpty())
    }

    @Test
    fun saveQueueAsPlaylistReportsAFailure() = withViewModel { vm, said ->
        jellyfin.failNext = ProviderError.Forbidden

        val result = vm.saveQueueAsPlaylist(jellyfin.account, "Queue", listOf(jellyfin.track("1")))

        assertEquals(SaveAsPlaylistResult.NotSaved, result)
        assertEquals(listOf(str(R.string.playlist_msg_forbidden)), said)
    }

    // endregion
}
