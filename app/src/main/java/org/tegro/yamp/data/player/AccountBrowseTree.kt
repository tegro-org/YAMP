package org.tegro.yamp.data.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.tegro.yamp.data.folders.PinnedFolder
import org.tegro.yamp.data.download.AccountDownloads
import org.tegro.yamp.data.download.ordered
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.Provider
import org.tegro.yamp.domain.account.ProviderAccount
import org.tegro.yamp.domain.media.Cover
import org.tegro.yamp.domain.media.NaturalOrder
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.MusicProvider
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.Page
import org.tegro.yamp.domain.provider.getOrNull
import org.tegro.yamp.domain.queue.MediaRef
import org.tegro.yamp.domain.queue.TrackRef
import org.tegro.yamp.data.folders.folderRefOf

/** Where a pick in the car plays (the app's rules, D84). */
interface BrowsePlayer {
    /** [tracks] of [account] from [startIndex], including repeated tracks. */
    fun play(account: AccountId, tracks: List<Track>, startIndex: Int)

    /** Whether [account]'s My Wave can be started from the car. */
    fun hasWave(account: AccountId): Boolean

    fun playWave(account: AccountId)
}

/** The tree's own words, from resources. */
data class BrowseLabels(
    val wave: String,
    val waveSubtitle: String,
    /** My Wave's icon (a bundled image). */
    val waveArt: Uri?,
    val liked: String,
    val favourites: String,
    val playlists: String,
    val albums: String,
    val folders: String,
    val downloaded: String,
    val playAll: String,
    /** A local folder on a volume that is not connected (D96): listed, not playable. */
    val notConnected: String = "",
    /** The car's Downloaded node: the group of songs downloaded one by one. */
    val downloadedSongs: String = "Songs",
    /** The car's Downloaded node: the group header of an item, `type` a `Downloads` type, `name` its title ("Album ‘X’"). */
    val itemTitle: (type: String, name: String) -> String = { _, name -> name }
)

/**
 * The accounts' part of the Android Auto browse tree (gap (d)): every signed-in account, Yandex and Jellyfin — a
 * folder per account, or the only account's rows right at the root. Yandex: My Wave · Liked · Playlists · Albums ·
 * Downloaded; Jellyfin: Favourites · Playlists · Albums · Folders (the Phase 4b tree, a folder playable as a whole) ·
 * Downloaded; "This device": Favourites · Playlists (once it has one) · Albums · Folders (its volumes at the root). Everything comes through the account's [MusicProvider] and plays through [player] in that account
 * (the app's rule, D84). Covers go through [artwork] (Android Auto loads `content://` art only, and never sends
 * the Jellyfin header).
 *
 * Ids: a node is `n|<kind>|<account>|<arg>` (arg: a [MediaRef] value, a search text, or empty); a track is its
 * node followed by an occurrence, list revision and ref. Old ref-only picks must be unambiguous.
 */
class AccountBrowseTree(
    accounts: () -> List<ProviderAccount>,
    private val providers: (AccountId) -> MusicProvider?,
    private val pins: (AccountId) -> List<PinnedFolder>,
    private val isDownloaded: (TrackRef) -> Boolean,
    private val artwork: (String?, AccountId?) -> Uri?,
    private val labels: BrowseLabels,
    private val player: BrowsePlayer,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** What [account] downloaded, from the index (no network): the Downloaded node's songs and item groups. */
    private val downloads: suspend (AccountId) -> AccountDownloads = { AccountDownloads.Empty }
) {
    /** Short memory of track lists, so the paging of one list and the pick that follows don't ask again. */
    private val memo = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Track>>>()
    private var membership = emptySet<AccountId>()
    private val directory = accounts
    private fun accounts(): List<ProviderAccount> =
        directory().also { all ->
            val ids = all.map { it.id }.toSet()
            synchronized(memo) {
                if (ids != membership) memo.clear()
                membership = ids
            }
        }
    private fun available(id: AccountId) = accounts().any { it.id == id } && providers(id) != null

    /** The root's account part: a folder per account, or the only account's rows; nothing when nobody is signed in. */
    suspend fun top(): List<MediaItem> {
        val all = accounts()
        return when (all.size) {
            0 -> emptyList()
            1 -> rowsOf(all.single())
            else -> all.map { account ->
                folder(node(ACCOUNT, account.id), account.displayName, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, subtitle = serviceName(account.provider))
            }
        }
    }

    /** Whether [mediaId] belongs to this part of the tree. */
    fun owns(mediaId: String): Boolean = mediaId.startsWith(NODE + SEP) || mediaId.startsWith(ENCODED + SEP)

    /** Children of an account node; null for an unknown node or an account that is not signed in. */
    suspend fun children(parentId: String): List<MediaItem>? {
        val id = parse(parentId) ?: return null
        if (id.trackRef != null) return null
        val account = accounts().firstOrNull { it.id == id.account } ?: return null
        val provider = providers(account.id) ?: return null
        return when (id.kind) {
            ACCOUNT -> rowsOf(account)
            PLAYLISTS -> provider.library?.playlists()?.getOrNull()?.sortedWith(compareBy(NaturalOrder) { it.title })?.map {
                folder(node(PLAYLIST, account.id, it.ref.value), it.title, MediaMetadata.MEDIA_TYPE_PLAYLIST, cover = it.cover)
            }
            ALBUMS -> allPages { provider.browse?.albums(it) }?.sortedWith(compareBy(NaturalOrder) { it.title })?.map { album ->
                folder(
                    node(ALBUM, account.id, album.ref.value), album.title, MediaMetadata.MEDIA_TYPE_ALBUM,
                    subtitle = album.artists.joinToString(", ") { it.name }, cover = album.cover
                )
            }
            FOLDERS, FOLDER -> folderLevel(account.id, provider, id.arg.takeIf { id.kind == FOLDER }?.let(MediaRef::parse))
            DOWNLOADED -> downloadedGroups(account.id, provider, account.provider).flatMap { group ->
                val groupNode = node(DOWNLOADED, account.id, group.arg)
                trackItems(groupNode, group.tracks, group = group.title)
            }
            else -> tracksOf(id, provider)?.let { trackItems(parentId, it) }
        }
    }

    /** One group of the Downloaded node: [arg] is in its tracks' ids, so a pick plays this group. */
    private class DownloadedGroupList(val arg: String, val title: String, val tracks: List<Track>)

    /**
     * The Downloaded node as a flat list with group headers (docs/downloads.md, "Car media browser"): Liked / Favourites (the liked
     * songs that have a file, in the likes list's own order), Songs (those downloaded one by one and not under Liked), then one group
     * per album, artist, playlist and folder, by type and then by name, each complete. Empty groups are left out.
     */
    private suspend fun downloadedGroups(account: AccountId, provider: MusicProvider, service: Provider): List<DownloadedGroupList> {
        val likes = provider.library?.likedTracks()?.getOrNull()?.filter { isDownloaded(it.ref) }.orEmpty()
        val mine = downloads(account)
        val liked = likes.mapTo(HashSet()) { it.ref.value }
        val songs = mine.songs.filter { it.ref.value !in liked }
        return listOfNotNull(
            likes.takeIf { it.isNotEmpty() }?.let { DownloadedGroupList("", if (service == Provider.JELLYFIN) labels.favourites else labels.liked, it) },
            songs.takeIf { it.isNotEmpty() }?.let { DownloadedGroupList(SONGS_ARG, labels.downloadedSongs, it) }
        ) + mine.groups.ordered(AccountDownloads.CAR_ORDER).filter { it.tracks.isNotEmpty() }.map {
            DownloadedGroupList(it.key, labels.itemTitle(it.origin.type, it.origin.title), it.tracks)
        }
    }

    /** A single item: a track of a known list, or a node of an account (found among its parent's children). */
    suspend fun item(mediaId: String): MediaItem? {
        val id = parse(mediaId) ?: return null
        if (!available(id.account)) return null
        if (id.trackRef != null) {
            val provider = providers(id.account) ?: return null
            val tracks = tracksOf(id, provider) ?: return null
            val index = id.indexIn(tracks) ?: return null
            return trackItem(mediaId, tracks[index])
        }
        val parent = when (id.kind) {
            ACCOUNT -> return top().firstOrNull { it.mediaId == mediaId }
            PLAYLIST -> node(PLAYLISTS, id.account)
            ALBUM -> node(ALBUMS, id.account)
            // A folder's parent is not in its id: the item is rebuilt plainly
            FOLDER -> return folder(mediaId, labels.folders, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, playable = true)
            PLAY_FOLDER -> return playable(mediaId, labels.playAll, "", null, MediaMetadata.MEDIA_TYPE_PLAYLIST)
            else -> node(ACCOUNT, id.account)
        }
        return children(parent)?.firstOrNull { it.mediaId == mediaId }
    }

    /**
     * What a pick starts: a track plays its list from it, a list or a folder plays whole, My Wave starts the wave —
     * all in the item's account. Null for an unknown id, an account that is not signed in or an empty list.
     */
    suspend fun startAction(mediaId: String): (() -> Unit)? {
        val id = parse(mediaId) ?: return null
        val account = accounts().firstOrNull { it.id == id.account }?.id ?: return null
        val provider = providers(account) ?: return null
        if (id.kind == WAVE) return if (player.hasWave(account)) ({ if (available(account)) player.playWave(account) }) else null
        val tracks = tracksOf(id, provider)?.takeIf { it.isNotEmpty() } ?: return null
        val index = id.indexIn(tracks) ?: return null
        return {
            // A second browse can refresh the list between resolution and dispatch.
            val latest = memo[node(id.kind, account, id.arg)]?.second
            val samePick = id.trackRef == null || latest == null || id.indexIn(latest) == index
            if (samePick && available(account)) {
                player.play(account, tracks, index)
            }
        }
    }

    /** Search results for the car's search: each account's tracks, then its albums, in the accounts' order. */
    suspend fun search(query: String): List<MediaItem> {
        val text = query.replace(SEP, ' ').trim()
        if (text.isEmpty()) return emptyList()
        val all = accounts()
        return all.flatMap { account ->
            val found = providers(account.id)?.search?.search(text)?.getOrNull() ?: return@flatMap emptyList()
            if (!available(account.id)) return@flatMap emptyList()
            val searchNode = node(SEARCH, account.id, text)
            remember(searchNode, found.tracks)
            val who = account.displayName.takeIf { all.size > 1 }
            trackItems(searchNode, found.tracks, who) +
                found.albums.map { album ->
                    folder(
                        node(ALBUM, account.id, album.ref.value), album.title, MediaMetadata.MEDIA_TYPE_ALBUM,
                        subtitle = listOfNotNull(who, album.artists.joinToString(", ") { it.name }.ifBlank { null }).joinToString(" · "),
                        cover = album.cover
                    )
                }
        }
    }

    /**
     * A voice "play <text>": the first account whose search finds tracks, with those tracks. An account [playable] says
     * no to (one without Plus, D101) only answers when no other account has a hit, so the car says why instead of
     * staying silent.
     */
    suspend fun voiceHit(query: String, playable: (AccountId) -> Boolean = { true }): Pair<AccountId, List<Track>>? {
        val text = query.replace(SEP, ' ').trim()
        if (text.isEmpty()) return null
        var refused: Pair<AccountId, List<Track>>? = null
        for (account in accounts()) {
            val tracks = providers(account.id)?.search?.search(text)?.getOrNull()?.tracks.orEmpty()
            if (tracks.isEmpty() || !available(account.id)) continue
            if (playable(account.id)) return account.id to tracks
            if (refused == null) refused = account.id to tracks
        }
        return refused
    }

    /** [voiceHit] as the action that plays it. */
    suspend fun voiceSearch(query: String): (() -> Unit)? =
        voiceHit(query)?.let { (account, tracks) -> { playHit(account, tracks) } }

    /** Plays [tracks] of [account] from the top: what a [voiceHit] starts. */
    fun playHit(account: AccountId, tracks: List<Track>) {
        if (available(account)) player.play(account, tracks, 0)
    }

    private suspend fun rowsOf(account: ProviderAccount): List<MediaItem> {
        val id = account.id
        // "This device" (D92): as Jellyfin, with Playlists only once it has one (the node would be an empty folder in the
        // car) and without Downloaded (everything is on the device)
        if (account.provider == Provider.LOCAL) {
            val hasPlaylists = providers(id)?.library?.playlists()?.getOrNull()?.isNotEmpty() == true
            return listOfNotNull(
                folder(node(LIKED, id), labels.favourites, MediaMetadata.MEDIA_TYPE_PLAYLIST),
                folder(node(PLAYLISTS, id), labels.playlists, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS).takeIf { hasPlaylists },
                folder(node(ALBUMS, id), labels.albums, MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
                folder(node(FOLDERS, id), labels.folders, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            )
        }
        return if (account.provider == Provider.JELLYFIN) {
            listOf(
                folder(node(LIKED, id), labels.favourites, MediaMetadata.MEDIA_TYPE_PLAYLIST),
                folder(node(PLAYLISTS, id), labels.playlists, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                folder(node(ALBUMS, id), labels.albums, MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
                folder(node(FOLDERS, id), labels.folders, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                folder(node(DOWNLOADED, id), labels.downloaded, MediaMetadata.MEDIA_TYPE_PLAYLIST)
            )
        } else {
            listOfNotNull(
                playable(node(WAVE, id), labels.wave, labels.waveSubtitle, labels.waveArt, MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .takeIf { player.hasWave(id) },
                folder(node(LIKED, id), labels.liked, MediaMetadata.MEDIA_TYPE_PLAYLIST),
                folder(node(PLAYLISTS, id), labels.playlists, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                folder(node(ALBUMS, id), labels.albums, MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
                folder(node(DOWNLOADED, id), labels.downloaded, MediaMetadata.MEDIA_TYPE_PLAYLIST)
            )
        }
    }

    /**
     * A folder level as the phone shows it: "Play all" first (inside a folder), pinned folders, the other folders,
     * then the loose tracks. At the root the pins come from the pin list (a pin may sit deeper in the tree).
     */
    private suspend fun folderLevel(account: AccountId, provider: MusicProvider, folderRef: MediaRef?): List<MediaItem>? {
        val folders = provider.folders ?: return null
        val level = (if (folderRef == null) folders.root() else folders.level(folderRef)).getOrNull() ?: return null
        val pinned = pins(account)
        val pinnedIds = pinned.map { it.id }.toSet()
        val top = if (folderRef == null) {
            pinned.map { pin ->
                level.folders.firstOrNull { it.ref.id == pin.id }?.let { it.ref to it.title }
                    ?: (folderRefOf(account, pin.id) to pin.title)
            }
        } else {
            level.folders.filter { it.ref.id in pinnedIds }.map { it.ref to it.title }
        }
        val coverOf = level.folders.associate { it.ref.id to it.cover }
        val availableOf = level.folders.associate { it.ref.id to it.available }
        val pinCovers = pinned.associate { it.id to it.cover }
        val levelNode = if (folderRef == null) node(FOLDERS, account) else node(FOLDER, account, folderRef.value)
        remember(levelNode, level.tracks)
        return listOfNotNull(
            folderRef?.let { playable(node(PLAY_FOLDER, account, it.value), labels.playAll, "", null, MediaMetadata.MEDIA_TYPE_PLAYLIST) }
        ) +
            top.map { (ref, title) ->
                folderItem(account, ref, title, coverOf[ref.id]?.url(ART_PX) ?: pinCovers[ref.id]?.replace(SIZE, ART_PX.toString()), availableOf[ref.id] ?: true)
            } +
            level.folders.filter { it.ref.id !in pinnedIds }.map { folderItem(account, it.ref, it.title, it.cover?.url(ART_PX), it.available) } +
            trackItems(levelNode, level.tracks)
    }

    /**
     * A folder: opens (browsable) and plays whole (playable) — Android Auto shows it as a folder, a voice pick plays it.
     * One on a volume that is not connected (D96) opens but does not play, and says why.
     */
    private fun folderItem(account: AccountId, ref: MediaRef, title: String, coverUrl: String?, available: Boolean = true): MediaItem =
        folder(
            node(FOLDER, account, ref.value), title, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            subtitle = labels.notConnected.takeIf { !available && it.isNotEmpty() }, playable = available, coverUrl = coverUrl
        )

    /** The tracks a list node plays (a track id plays its node's list); null where the node has none. */
    private suspend fun tracksOf(id: NodeId, provider: MusicProvider): List<Track>? {
        val key = node(id.kind, id.account, id.arg)
        val ref = MediaRef.parse(id.arg)
        val wholeFolder = id.kind == PLAY_FOLDER || (id.kind == FOLDER && id.trackRef == null)
        val memoKey = if (wholeFolder) node(PLAY_FOLDER, id.account, id.arg) else key
        memo[memoKey]?.takeIf { nowMs() - it.first < MEMO_MS }?.let { return it.second }
        val tracks = when {
            id.kind == LIKED -> provider.library?.likedTracks()?.getOrNull()
            id.kind == DOWNLOADED -> downloadedGroups(id.account, provider, id.account.provider ?: return null)
                .firstOrNull { it.arg == id.arg }?.tracks
            id.kind == PLAYLIST && ref != null -> provider.library?.playlistTracks(ref)?.getOrNull()
            id.kind == ALBUM && ref != null -> provider.catalog?.album(ref)?.getOrNull()?.tracks
            wholeFolder && ref != null -> provider.folders?.tracks(ref)?.getOrNull()
            // A loose track of a level: the level's tracks
            id.kind == FOLDER && ref != null -> provider.folders?.level(ref)?.getOrNull()?.tracks
            id.kind == FOLDERS -> provider.folders?.root()?.getOrNull()?.tracks
            id.kind == SEARCH -> provider.search?.search(id.arg)?.getOrNull()?.tracks
            else -> null
        } ?: return null
        if (!available(id.account)) return null
        remember(memoKey, tracks)
        return tracks
    }

    private fun remember(key: String, tracks: List<Track>) {
        if (memo.size > MEMO_MAX) memo.clear()
        memo[key] = nowMs() to tracks
    }

    private fun trackItems(parent: String, tracks: List<Track>, lead: String? = null, group: String? = null): List<MediaItem> {
        val revision = revisionOf(tracks)
        return tracks.mapIndexed { index, track ->
            trackItem("$parent|@$index.$revision|${track.ref.value}", track, lead, group)
        }
    }

    private fun trackItem(nodeId: String, track: Track, lead: String? = null, group: String? = null): MediaItem = playable(
        nodeId,
        track.title,
        listOfNotNull(lead, track.artists.joinToString(", ") { it.name }.ifBlank { null }).joinToString(" · "),
        artwork(track.cover?.url(ART_PX), accountOf(nodeId)),
        MediaMetadata.MEDIA_TYPE_MUSIC,
        group
    )

    private fun folder(
        id: String,
        title: String,
        mediaType: Int,
        subtitle: String? = null,
        cover: Cover? = null,
        playable: Boolean = false,
        coverUrl: String? = cover?.url(ART_PX)
    ): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(subtitle)
                .setArtworkUri(artwork(coverUrl, accountOf(id)))
                .setIsBrowsable(true)
                .setIsPlayable(playable)
                .setMediaType(mediaType)
                .build()
        )
        .build()

    private fun playable(id: String, title: String, subtitle: String, art: Uri?, mediaType: Int, group: String? = null): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(subtitle)
                .setArtworkUri(art)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(mediaType)
                .apply {
                    // A browser that shows group titles (Android Auto) heads each run of items with it; one that does not shows the same list
                    if (group != null) setExtras(android.os.Bundle().apply { putString(GROUP_TITLE_HINT, group) })
                }
                .build()
        )
        .build()

    private fun serviceName(provider: Provider): String? = when (provider) {
        Provider.JELLYFIN -> "Jellyfin"
        Provider.YANDEX -> "Yandex"
        // "This device" says it all
        Provider.LOCAL -> null
    }

    /** Every page of a paged list (up to [MAX_PAGES]); null when the first fails. */
    private suspend fun <T> allPages(call: suspend (Page.Cursor?) -> Outcome<Page<T>>?): List<T>? {
        val all = mutableListOf<T>()
        var cursor: Page.Cursor? = null
        repeat(MAX_PAGES) {
            when (val page = call(cursor)) {
                null -> return null
                is Outcome.Err -> return if (all.isEmpty()) null else all
                is Outcome.Ok -> {
                    all += page.value.items
                    cursor = page.value.next ?: return all
                }
            }
        }
        return all
    }

    /** The account an item of this tree belongs to (its folder's or the pick's); null for an id that is not ours. */
    fun accountOf(mediaId: String): AccountId? = parse(mediaId)?.account

    /** A parsed id: [trackRef] is set for a track item. */
    private data class NodeId(
        val kind: String, val account: AccountId, val arg: String, val trackRef: String?,
        val slot: Int? = null, val revision: String? = null
    ) {
        fun indexIn(tracks: List<Track>): Int? {
            if (trackRef == null) return 0
            if (slot == null) return tracks.indices.singleOrNull { tracks[it].ref.value == trackRef }
            return slot.takeIf { tracks.getOrNull(it)?.ref?.value == trackRef && revisionOf(tracks) == revision }
        }
    }

    private fun parse(mediaId: String): NodeId? {
        val parts = mediaId.split(SEP, limit = 5)
        if (parts.size < 4 || !owns(mediaId) || parts[2].isEmpty()) return null
        fun field(index: Int) = if (parts[0] == ENCODED) Uri.decode(parts[index]) else parts[index]
        val node = NodeId(parts[1], AccountId(field(2)), field(3), null)
        val pick = parts.getOrNull(4) ?: return node
        if (!pick.startsWith('@')) return node.copy(trackRef = TrackRef.parse(pick)?.value ?: return null)
        val position = pick.substringBefore(SEP)
        val slot = position.substringAfter('@').substringBefore('.').toIntOrNull() ?: return null
        val ref = TrackRef.parse(pick.substringAfter(SEP, "")) ?: return null
        return node.copy(trackRef = ref.value, slot = slot, revision = position.substringAfter('.', ""))
    }

    companion object {
        private const val NODE = "n"
        private const val ENCODED = "n2"

        // Length prefixes distinguish ids with embedded delimiters. Metadata changes leave a pick valid.
        private fun revisionOf(tracks: List<Track>): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            tracks.forEach { track ->
                val ref = track.ref.value
                digest.update("${ref.length}:$ref".toByteArray())
            }
            return android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
        }
        private const val SEP = '|'
        const val ACCOUNT = "acc"
        const val WAVE = "wave"
        const val LIKED = "liked"
        const val DOWNLOADED = "dl"
        const val PLAYLISTS = "pls"
        const val PLAYLIST = "pl"
        const val ALBUMS = "albs"
        const val ALBUM = "alb"
        const val FOLDERS = "fds"
        const val FOLDER = "fd"
        const val PLAY_FOLDER = "fdall"
        const val SEARCH = "srch"

        /** The Downloaded node's group of songs downloaded one by one (the Liked group has an empty arg, as before). */
        const val SONGS_ARG = "songs"
        private const val GROUP_TITLE_HINT = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"

        /** A node's id: `n|<kind>|<account>|<arg>`. */
        fun node(kind: String, account: AccountId, arg: String = ""): String =
            if (SEP in account.value || SEP in arg) "$ENCODED|$kind|${Uri.encode(account.value)}|${Uri.encode(arg)}"
            else "$NODE|$kind|${account.value}|$arg"

        /** Covers at the car's list size (the Medium cover tier). */
        private const val ART_PX = 400
        private const val SIZE = "{px}"
        private const val MAX_PAGES = 20
        private const val MEMO_MS = 60_000L
        private const val MEMO_MAX = 64
    }
}
