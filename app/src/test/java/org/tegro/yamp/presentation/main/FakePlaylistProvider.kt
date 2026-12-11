package org.tegro.yamp.presentation.main

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.Catalog
import org.tegro.yamp.domain.provider.Library
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.PlaylistEdit
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.ResolvedStream
import org.tegro.yamp.domain.provider.StreamPrefs
import org.tegro.yamp.domain.provider.StreamResolver
import org.tegro.yamp.domain.provider.gated
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef

/**
 * A provider whose playlists live in memory: reads and the [PlaylistEdit] contract of docs/playlist-editing.md
 * (supports gate, slots checked against the current list, private create, `changes` ticking after a write). Every call
 * that got past the gate is in [calls]; [failNext] makes the next write fail with that error.
 */
class FakePlaylistProvider(
    override val account: AccountId,
    override val supports: Set<PlaylistOp> = PlaylistOp.entries.toSet()
) : MusicProvider, PlaylistEdit, Library, Catalog {

    /** The provider part of this account's refs: `jellyfin@srv` for `jellyfin:srv/user`, else the service key. */
    private val providerKey: String = when (account.provider) {
        Provider.JELLYFIN -> "jellyfin@" + account.id.substringBefore('/')
        else -> account.provider!!.key
    }

    private val lists = linkedMapOf<MediaRef, MutableList<Track>>()
    private val titles = mutableMapOf<MediaRef, String>()
    private val publics = mutableMapOf<MediaRef, Boolean>()
    private var nextId = 1
    private val tick = MutableStateFlow(0)

    val calls = mutableListOf<String>()

    /** Playlists of another user that the account only liked (Yandex): readable, not editable ([PlaylistEdit.canEdit]). */
    val readOnly = mutableSetOf<MediaRef>()
    override fun canEdit(playlist: MediaRef): Boolean = playlist !in readOnly

    /** Why [supports] is empty, when a test says so. */
    override var unavailableReason: org.tegro.yamp.domain.provider.PlaylistUnavailableReason? = null
    var failNext: ProviderError? = null

    override val streams: StreamResolver = object : StreamResolver {
        override fun cached(track: TrackRef): ResolvedStream? = null
        override suspend fun resolve(track: TrackRef, prefs: StreamPrefs): Outcome<ResolvedStream> = Outcome.Err(ProviderError.NotFound)
        override fun invalidate(track: TrackRef) = Unit
    }
    override val library: Library get() = this
    override val catalog: Catalog get() = this
    override val playlistEdit: PlaylistEdit get() = this
    override val changes: StateFlow<Int> get() = tick

    fun track(id: String): Track = Track(
        ref = TrackRef.of(providerKey, id), title = "T$id", artists = emptyList(), album = null,
        durationMs = null, cover = null, explicit = false
    )

    fun tracksOf(playlist: MediaRef): List<Track> = lists[playlist].orEmpty().toList()
    fun idsOf(playlist: MediaRef): List<String> = tracksOf(playlist).map { it.ref.id }
    fun titleOf(playlist: MediaRef): String? = titles[playlist]
    fun isPublic(playlist: MediaRef): Boolean? = publics[playlist]
    fun refs(): List<MediaRef> = lists.keys.toList()

    /** A playlist as if it were on the service already (no `changes` tick: nobody was told). */
    fun seed(title: String, vararg ids: String): Playlist {
        val ref = MediaRef(providerKey, "playlist", "p${nextId++}")
        lists[ref] = ids.map(::track).toMutableList()
        titles[ref] = title
        publics[ref] = false
        return playlistOf(ref)
    }

    /** Changes a list behind the VM's back, as another device would; [notify] false: nobody gets the `changes` tick. */
    fun changeElsewhere(playlist: MediaRef, ids: List<String>, notify: Boolean = true) {
        lists.getValue(playlist).apply { clear(); addAll(ids.map(::track)) }
        if (notify) tick.value++
    }

    private fun playlistOf(ref: MediaRef) = Playlist(ref, titles.getValue(ref), lists.getValue(ref).size, cover = null, isPublic = publics.getValue(ref))

    override suspend fun likedTracks(): Outcome<List<Track>> = Outcome.Ok(emptyList())
    override suspend fun playlists(): Outcome<List<Playlist>> = Outcome.Ok(lists.keys.map(::playlistOf))
    override suspend fun playlistTracks(playlist: MediaRef): Outcome<List<Track>> =
        lists[playlist]?.let { Outcome.Ok(it.toList()) } ?: Outcome.Err(ProviderError.NotFound)

    override suspend fun playlist(playlist: MediaRef): Outcome<Playlist> =
        if (playlist in lists) Outcome.Ok(playlistOf(playlist)) else Outcome.Err(ProviderError.NotFound)

    override suspend fun album(album: MediaRef) = Outcome.Err(ProviderError.NotFound)
    override suspend fun artist(artist: MediaRef) = Outcome.Err(ProviderError.NotFound)

    private inline fun <T> write(op: PlaylistOp, call: () -> Outcome<T>): Outcome<T> = gated(op) {
        failNext?.let { failNext = null; return@gated Outcome.Err(it) }
        call().also { if (it is Outcome.Ok) tick.value++ }
    }

    override suspend fun create(title: String, tracks: List<Track>): Outcome<Playlist> = write(PlaylistOp.CREATE) {
        val made = seed(title, *tracks.map { it.ref.id }.distinct().toTypedArray())
        calls += "create:${made.ref}:${idsOf(made.ref)}"
        Outcome.Ok(made)
    }

    override suspend fun add(playlist: MediaRef, tracks: List<Track>): Outcome<Int> = write(PlaylistOp.ADD) {
        val list = lists[playlist] ?: return@write Outcome.Err(ProviderError.NotFound)
        calls += "add:$playlist:${tracks.map { it.ref.id }}"
        val present = list.map { it.ref }.toMutableSet()
        val wanted = tracks.filter { it.ref.provider == providerKey && present.add(it.ref) }
        list += wanted
        Outcome.Ok(wanted.size)
    }

    override suspend fun remove(playlist: MediaRef, at: List<PlaylistSlot>): Outcome<Unit> = write(PlaylistOp.REMOVE) {
        val list = lists[playlist] ?: return@write Outcome.Err(ProviderError.NotFound)
        if (at.any { !matches(list, it) }) return@write Outcome.Err(ProviderError.Conflict)
        calls += "remove:$playlist:${at.map { it.index }}"
        at.map { it.index }.distinct().sortedDescending().forEach { list.removeAt(it) }
        Outcome.Ok(Unit)
    }

    override suspend fun move(playlist: MediaRef, from: PlaylistSlot, to: Int): Outcome<Unit> = write(PlaylistOp.MOVE) {
        val list = lists[playlist] ?: return@write Outcome.Err(ProviderError.NotFound)
        if (!matches(list, from) || to !in list.indices) return@write Outcome.Err(ProviderError.Conflict)
        calls += "move:$playlist:${from.index}->$to"
        list.add(to, list.removeAt(from.index))
        Outcome.Ok(Unit)
    }

    override suspend fun rename(playlist: MediaRef, title: String): Outcome<Unit> = write(PlaylistOp.RENAME) {
        if (playlist !in lists) return@write Outcome.Err(ProviderError.NotFound)
        calls += "rename:$playlist:${title.trim()}"
        titles[playlist] = title.trim()
        Outcome.Ok(Unit)
    }

    override suspend fun setPublic(playlist: MediaRef, public: Boolean): Outcome<Unit> = write(PlaylistOp.SET_PUBLIC) {
        if (playlist !in lists) return@write Outcome.Err(ProviderError.NotFound)
        calls += "setPublic:$playlist:$public"
        publics[playlist] = public
        Outcome.Ok(Unit)
    }

    override suspend fun delete(playlist: MediaRef): Outcome<Unit> = write(PlaylistOp.DELETE) {
        if (lists.remove(playlist) == null) return@write Outcome.Err(ProviderError.NotFound)
        calls += "delete:$playlist"
        titles.remove(playlist)
        publics.remove(playlist)
        Outcome.Ok(Unit)
    }

    private fun matches(list: List<Track>, slot: PlaylistSlot) = list.getOrNull(slot.index)?.ref?.ref == slot.track
}
