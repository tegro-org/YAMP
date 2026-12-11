package org.tegro.yamp.provider.jellyfin

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import org.tegro.yamp.domain.media.Album
import org.tegro.yamp.domain.media.Artist
import org.tegro.yamp.domain.media.FolderAlbum
import org.tegro.yamp.domain.media.FolderLevel
import org.tegro.yamp.domain.media.Genre
import org.tegro.yamp.domain.media.NaturalOrder
import org.tegro.yamp.domain.media.Playlist
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.domain.provider.ArtistPage
import org.tegro.yamp.domain.provider.BrowseCounts
import org.tegro.yamp.domain.provider.FavKind
import org.tegro.yamp.domain.provider.Outcome
import org.tegro.yamp.domain.provider.Page
import org.tegro.yamp.domain.provider.PlaylistOp
import org.tegro.yamp.domain.provider.PlaylistSlot
import org.tegro.yamp.domain.provider.ProviderError
import org.tegro.yamp.domain.provider.map
import org.tegro.yamp.domain.queue.MediaRef
import retrofit2.HttpException
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Where a library keeps the last answer of each list and page (docs/phase-3-providers.md D72): the account's own
 * database in the app. Values are this module's JSON; the app never reads them.
 */
interface JellyfinListCache {
    suspend fun get(key: String): String?
    suspend fun put(key: String, json: String)
}

/**
 * One user's music library on one server (step 22): the paged lists, the album / artist / playlist pages and the
 * liked tracks, mapped to the neutral models. Every answer is kept in [cache]; while the server cannot be reached
 * the last visit is served from it and [reachable] says so (the pages show the "not reachable" banner, canvas
 * `jf-unreachable`). Errors leave as [ProviderError] — nothing is thrown across the provider boundary (D73).
 */
class JellyfinLibrary(
    private val api: JellyfinApi,
    private val userId: String,
    private val mappers: JellyfinMappers,
    private val cache: JellyfinListCache,
    private val pageSize: Int = PAGE_SIZE
) {
    private val reachableState = MutableStateFlow(true)
    val reachable: StateFlow<Boolean> = reachableState.asStateFlow()

    private val changesState = MutableStateFlow(0)

    /** Ticks after every playlist or favourite write that reached the server (`MusicProvider.changes`). */
    val changes: StateFlow<Int> = changesState.asStateFlow()

    /** A favourite write or a flush of the offline queue went through (the app's sync says so): open pages reload. */
    fun favouritesChanged() {
        changesState.update { it + 1 }
    }

    suspend fun counts(): Outcome<BrowseCounts> = fetch("counts", CountsDto.serializer()) {
        CountsDto(
            albums = api.items(userId, includeItemTypes = ALBUM, recursive = true, limit = 0).totalRecordCount,
            artists = api.albumArtists(userId, limit = 0).totalRecordCount,
            genres = api.musicGenres(userId, limit = 0).totalRecordCount,
            playlists = api.items(userId, includeItemTypes = PLAYLIST, recursive = true, limit = 0).totalRecordCount
        )
    }.map { BrowseCounts(it.albums, it.artists, it.genres, it.playlists) }

    suspend fun albums(cursor: Page.Cursor?): Outcome<Page<Album>> = page("albums", cursor) { start ->
        api.items(userId, includeItemTypes = ALBUM, recursive = true, sortBy = BY_NAME, startIndex = start, limit = pageSize, fields = FIELDS, enableUserData = true)
    }.map { it.mapItems { item -> mappers.album(item) } }

    suspend fun artists(cursor: Page.Cursor?): Outcome<Page<Artist>> = page("artists", cursor) { start ->
        api.albumArtists(userId, sortBy = BY_NAME, startIndex = start, limit = pageSize, fields = FIELDS, enableUserData = true)
    }.map { it.mapItems(mappers::artist) }

    suspend fun genres(cursor: Page.Cursor?): Outcome<Page<Genre>> = page("genres", cursor) { start ->
        api.musicGenres(userId, sortBy = BY_NAME, startIndex = start, limit = pageSize)
    }.map { it.mapItems(mappers::genre) }

    suspend fun playlists(cursor: Page.Cursor?): Outcome<Page<Playlist>> = page("playlists", cursor) { start ->
        api.items(userId, includeItemTypes = PLAYLIST, recursive = true, sortBy = BY_NAME, startIndex = start, limit = pageSize, fields = FIELDS, enableUserData = true)
    }.map { it.mapItems { item -> mappers.playlist(item) } }

    suspend fun genreAlbums(genreId: String, cursor: Page.Cursor?): Outcome<Page<Album>> = page("genre:$genreId", cursor) { start ->
        api.items(
            userId, includeItemTypes = ALBUM, recursive = true, sortBy = BY_NAME, startIndex = start, limit = pageSize,
            fields = FIELDS, genreIds = genreId, enableUserData = true
        )
    }.map { it.mapItems { item -> mappers.album(item) } }

    /** The album with its tracks in disc and track order. */
    suspend fun album(itemId: String, fresh: Boolean = false): Outcome<Album> = fetch("album:$itemId", ItemWithItemsDto.serializer(), fresh) {
        ItemWithItemsDto(
            head = api.item(userId, itemId),
            items = api.items(userId, includeItemTypes = AUDIO, parentId = itemId, recursive = true, sortBy = BY_DISC_AND_TRACK).items
        )
    }.map { mappers.album(it.head, it.items) }

    /** The artist, their most played tracks and their albums, newest first. */
    suspend fun artist(itemId: String, fresh: Boolean = false): Outcome<ArtistPage> = fetch("artist:$itemId", ArtistDto.serializer(), fresh) {
        ArtistDto(
            head = api.item(userId, itemId),
            popular = api.items(
                userId, includeItemTypes = AUDIO, recursive = true, artistIds = itemId, sortBy = BY_PLAYS,
                sortOrder = DESCENDING, limit = POPULAR_TRACKS
            ).items,
            albums = api.items(
                userId, includeItemTypes = ALBUM, recursive = true, albumArtistIds = itemId, sortBy = BY_YEAR,
                sortOrder = DESCENDING, fields = FIELDS
            ).items
        )
    }.map { dto ->
        // Artist ids come from the tags: "all of the artist" also matches a credit by name
        ArtistPage(mappers.artist(dto.head), dto.popular.map(mappers::track), dto.albums.map { mappers.album(it) }, matchNames = true)
    }

    /** The playlist with its tracks in playlist order. */
    suspend fun playlist(itemId: String, fresh: Boolean = false): Outcome<Playlist> = fetch("playlist:$itemId", ItemWithItemsDto.serializer(), fresh) {
        ItemWithItemsDto(head = api.item(userId, itemId), items = api.playlistItems(itemId, userId).items)
    }.map { mappers.playlist(it.head, it.items) }

    /** The albums added last, newest first (Home's "Recently added", gap (e)). */
    suspend fun recentAlbums(limit: Int): Outcome<List<Album>> = fetch("recent@$limit", ListSerializer(BaseItemDto.serializer())) {
        api.items(
            userId, includeItemTypes = ALBUM, recursive = true, sortBy = BY_ADDED, sortOrder = DESCENDING, limit = limit, fields = FIELDS
        ).items
    }.map { items -> items.map { mappers.album(it) } }

    /**
     * The folder tree's top level (Phase 4b): the music library's own folders. With one music library its level is
     * skipped (the user's layout: one library of ~30 hand-named folders); with several, the libraries are the top.
     */
    suspend fun folderRoot(): Outcome<FolderLevel> = fetch("folders:root", ListSerializer(BaseItemDto.serializer())) {
        val music = api.userViews(userId).items.filter { it.collectionType == MUSIC }
        music.singleOrNull()?.let { levelItems(it.id) } ?: music
    }.map(::levelOf)

    /** One folder's subfolders and loose tracks, the whole level (paged from the server), sorted on the device. */
    suspend fun folderLevel(folderId: String): Outcome<FolderLevel> =
        fetch("folder:$folderId", ListSerializer(BaseItemDto.serializer())) { levelItems(folderId) }.map(::levelOf)

    /**
     * Every track under the folder (Play / Add on a folder): one recursive query, ordered by the file tree the way
     * the level pages show it — subfolders first in natural order, then the loose tracks, each album by disc / track.
     */
    suspend fun folderTracks(folderId: String, fresh: Boolean = false): Outcome<List<Track>> =
        fetch("folder-tracks:$folderId", ListSerializer(BaseItemDto.serializer()), fresh) {
            collect(TRACKS_PAGE) { start, limit ->
                api.items(userId, includeItemTypes = AUDIO, parentId = folderId, recursive = true, startIndex = start, limit = limit, fields = PATH)
            }
        }.map { items -> items.sortedWith(TREE_ORDER).map(mappers::track) }

    private suspend fun levelItems(parentId: String): List<BaseItemDto> = collect(pageSize) { start, limit ->
        api.items(userId, parentId = parentId, sortBy = FOLDERS_FIRST, startIndex = start, limit = limit, fields = FOLDER_FIELDS)
    }

    /** All pages of a list, up to [MAX_ITEMS] items. */
    private suspend fun collect(page: Int, call: suspend (start: Int, limit: Int) -> ItemsResultDto): List<BaseItemDto> {
        val all = mutableListOf<BaseItemDto>()
        while (all.size < MAX_ITEMS) {
            val result = call(all.size, page)
            all += result.items
            if (result.items.isEmpty() || all.size >= result.totalRecordCount) break
        }
        return all
    }

    private fun levelOf(items: List<BaseItemDto>): FolderLevel {
        val tracks = items.filter { it.isFolder != true && it.type == AUDIO }.sortedWith(DISC_ORDER)
        return FolderLevel(
            folders = items.filter { it.isFolder == true }.sortedWith(compareBy(NaturalOrder) { it.name.orEmpty() }).map(mappers::folder),
            tracks = tracks.map(mappers::track),
            album = albumOf(tracks)
        )
    }

    /**
     * The level's one album when every audio item names the same album id. Jellyfin returns the album's
     * [BaseItemDto.productionYear] with each audio item, so the head needs no second request. Ids missing from an
     * item (a loose file, an album the server did not recognise) or differing between items leave the level without a
     * summary.
     */
    private fun albumOf(tracks: List<BaseItemDto>): FolderAlbum? {
        if (tracks.isEmpty()) return null
        val ids = tracks.map { it.albumId }
        if (ids.any { it == null } || ids.distinct().size != 1) return null
        val title = tracks.firstNotNullOfOrNull { it.album?.takeIf(String::isNotBlank) } ?: return null
        return FolderAlbum(title.trim(), tracks.firstNotNullOfOrNull { it.productionYear })
    }

    /**
     * The user's favourite tracks, newest first (Jellyfin's "Liked"). With [fresh] only what the server says in this call, never the
     * copy kept for an unreachable server: what a mirror that decides whether a file is let go may be built from.
     */
    suspend fun likedTracks(fresh: Boolean = false): Outcome<List<Track>> =
        fetch("liked", ListSerializer(BaseItemDto.serializer()), fresh) {
            api.items(
                userId, includeItemTypes = AUDIO, recursive = true, filters = FAVORITES, sortBy = BY_ADDED, sortOrder = DESCENDING,
                enableUserData = true
            ).items
        }.map { items -> items.map(mappers::track) }

    /**
     * The user's favourites of [kind] as references, whole (a user's favourites are a short list; paged from the server up to
     * [MAX_ITEMS]): tracks newest first, the others by name. Always the server's answer of this call, never the kept copy, so that
     * an unreachable server is an error and not "no favourites". Reading works on every server version the provider supports.
     */
    suspend fun favouriteRefs(kind: FavKind): Outcome<List<MediaRef>> = when (kind) {
        FavKind.TRACK -> likedTracks(fresh = true).map { tracks -> tracks.map { it.ref.ref } }
        FavKind.ALBUM -> favouriteAlbumItems(fresh = true).map { items -> items.map { mappers.album(it).ref } }
        FavKind.PLAYLIST -> favouritePlaylistItems(fresh = true).map { items -> items.map { mappers.playlist(it).ref } }
        FavKind.ARTIST -> favouriteArtistItems(fresh = true).map { items -> items.map { mappers.artist(it).ref } }
    }

    /**
     * The favourite albums as cards, by name (5b: the Albums page's «Favourites» group). Not [favouriteRefs]: a page shows what the
     * server said, and while the server is away the copy kept by the last read — this page is allowed to be a visit old, a mirror
     * that releases files is not.
     */
    suspend fun favouriteAlbums(): Outcome<List<Album>> = favouriteAlbumItems(fresh = false).map { items -> items.map { mappers.album(it) } }

    /** The favourite album artists as cards, by name (the Artists page's «Favourites» group); the kept copy while the server is away. */
    suspend fun favouriteArtists(): Outcome<List<Artist>> = favouriteArtistItems(fresh = false).map { items -> items.map(mappers::artist) }

    /** The favourite playlists as cards, by name (the Playlists page's «Favourites» group); the kept copy while the server is away. */
    suspend fun favouritePlaylists(): Outcome<List<Playlist>> = favouritePlaylistItems(fresh = false).map { items -> items.map { mappers.playlist(it) } }

    private suspend fun favouriteAlbumItems(fresh: Boolean) = favouriteItems("fav:album", fresh) { start, limit ->
        api.items(
            userId, includeItemTypes = ALBUM, recursive = true, filters = FAVORITES, sortBy = BY_NAME, startIndex = start, limit = limit,
            fields = FIELDS, enableUserData = true
        )
    }

    private suspend fun favouritePlaylistItems(fresh: Boolean) = favouriteItems("fav:playlist", fresh) { start, limit ->
        api.items(
            userId, includeItemTypes = PLAYLIST, recursive = true, filters = FAVORITES, sortBy = BY_NAME, startIndex = start,
            limit = limit, fields = FIELDS, enableUserData = true
        )
    }

    private suspend fun favouriteArtistItems(fresh: Boolean) = favouriteItems("fav:artist", fresh) { start, limit ->
        api.albumArtists(
            userId, sortBy = BY_NAME, startIndex = start, limit = limit, fields = FIELDS, isFavorite = true, enableUserData = true
        )
    }

    private suspend fun favouriteItems(key: String, fresh: Boolean, call: suspend (start: Int, limit: Int) -> ItemsResultDto): Outcome<List<BaseItemDto>> =
        fetch(key, ListSerializer(BaseItemDto.serializer()), fresh = fresh) { collect(pageSize, call) }

    /**
     * Marks [itemId] as a favourite or takes the mark off, as the signed-in user. [legacyForm]: the only route a 10.8 server has
     * (`Users/{userId}/FavoriteItems/{itemId}`); every later one gets `UserFavoriteItems/{itemId}?userId=`. A failure is in the
     * terms of the favourites' queue ([favouriteErrorOf]): a lost connection is [ProviderError.Network] / [ProviderError.Timeout].
     * Does not tick [changes]: the caller's sync does after the write is settled ([favouritesChanged]).
     */
    suspend fun setFavourite(itemId: String, kind: FavKind, on: Boolean, legacyForm: Boolean): Outcome<Unit> = try {
        when {
            legacyForm && on -> api.markFavouriteLegacy(userId, itemId)
            legacyForm -> api.unmarkFavouriteLegacy(userId, itemId)
            on -> api.markFavourite(itemId, userId)
            else -> api.unmarkFavourite(itemId, userId)
        }
        reachableState.value = true
        Outcome.Ok(Unit)
    } catch (e: IOException) {
        Outcome.Err(errorOf(e))
    } catch (e: HttpException) {
        reachableState.value = true
        Outcome.Err(favouriteErrorOf(e, kind))
    } catch (e: SerializationException) {
        Outcome.Err(errorOf(e))
    }

    /**
     * Tracks, albums and album artists whose names match [text] (step 24, merged Search). Not cached: a search is
     * typed, not revisited, so a server that is away answers with its error and the other providers' results stay.
     */
    suspend fun search(text: String): Outcome<SearchFound> = try {
        val tracks = api.items(userId, includeItemTypes = AUDIO, recursive = true, searchTerm = text, limit = SEARCH_TRACKS).items
        val albums = api.items(userId, includeItemTypes = ALBUM, recursive = true, searchTerm = text, limit = SEARCH_OTHERS, fields = FIELDS).items
        val artists = api.albumArtists(userId, searchTerm = text, limit = SEARCH_OTHERS, fields = FIELDS).items
        reachableState.value = true
        Outcome.Ok(SearchFound(tracks.map(mappers::track), artists.map(mappers::artist), albums.map { mappers.album(it) }))
    } catch (e: IOException) {
        Outcome.Err(errorOf(e))
    } catch (e: HttpException) {
        Outcome.Err(errorOf(e))
    } catch (e: SerializationException) {
        Outcome.Err(errorOf(e))
    }

    /**
     * Appends [itemIds] to the playlist, skipping the ones already in it; how many were added. Playlist edits
     * need the server: nothing is queued while it is away.
     */
    suspend fun addToPlaylist(playlistId: String, itemIds: List<String>): Outcome<Int> = edit(PlaylistOp.ADD, wrote = { it > 0 }) {
        val present = api.playlistItems(playlistId, userId, limit = PLAYLIST_CHECK_LIMIT).items.map { it.id }.toSet()
        val wanted = itemIds.distinct().filter { it !in present }
        if (wanted.isNotEmpty()) api.addToPlaylist(playlistId, wanted.joinToString(","), userId)
        wanted.size
    }

    /**
     * A new playlist with [itemIds]; the playlist as the library shows it. [sendPrivate]: say `IsPublic = false`
     * (servers from 10.9, whose default is public; an older server does not know the field and must not get it).
     */
    suspend fun createPlaylist(name: String, itemIds: List<String>, sendPrivate: Boolean = false): Outcome<Playlist> {
        val body = CreatePlaylistDto(name.trim(), itemIds.distinct(), userId, AUDIO, isPublic = if (sendPrivate) false else null)
        val created = edit(PlaylistOp.CREATE) { api.createPlaylist(body).id }
        return when (created) {
            is Outcome.Ok -> playlist(created.value)
            is Outcome.Err -> created
        }
    }

    /**
     * Removes the entries at [slots]. Each slot is checked against the playlist as it is now (the entry at that
     * position must be that track), then its own entry id is sent: a stale view is a [ProviderError.Conflict].
     */
    suspend fun removeFromPlaylist(playlistId: String, slots: List<PlaylistSlot>): Outcome<Unit> {
        if (slots.isEmpty()) return Outcome.Ok(Unit)
        return edit(PlaylistOp.REMOVE) {
            val entries = entriesUpTo(playlistId, slots.maxOf { it.index })
            val ids = slots.distinctBy { it.index }.map { entryIdAt(entries, it, PlaylistOp.REMOVE) }
            api.removeFromPlaylist(playlistId, ids.joinToString(","))
        }
    }

    /** Moves the entry at [from] so that it ends at index [to] (the new list's index), after the same slot check. */
    suspend fun movePlaylistItem(playlistId: String, from: PlaylistSlot, to: Int): Outcome<Unit> {
        if (from.index == to) return Outcome.Ok(Unit)
        return edit(PlaylistOp.MOVE) {
            val entries = entriesUpTo(playlistId, maxOf(from.index, to))
            if (to < 0 || to >= entries.total) throw EditFailure(ProviderError.Conflict)
            moveEntry(playlistId, entryIdAt(entries, from, PlaylistOp.MOVE), to)
        }
    }

    /** The one place that knows what `Move` is addressed with: the entry id (checked on the 12.4 dev server). */
    private suspend fun moveEntry(playlistId: String, entryId: String, newIndex: Int) =
        api.movePlaylistItem(playlistId, entryId, newIndex)

    suspend fun renamePlaylist(playlistId: String, title: String): Outcome<Unit> =
        edit(PlaylistOp.RENAME) { api.updatePlaylist(playlistId, UpdatePlaylistDto(name = title.trim())) }

    suspend fun setPlaylistPublic(playlistId: String, public: Boolean): Outcome<Unit> =
        edit(PlaylistOp.SET_PUBLIC) { api.updatePlaylist(playlistId, UpdatePlaylistDto(isPublic = public)) }

    suspend fun deletePlaylist(playlistId: String): Outcome<Unit> =
        edit(PlaylistOp.DELETE) { api.deleteItem(playlistId) }

    /** The playlist's entries from the start up to and including index [last] (whole pages), with the list's size. */
    private suspend fun entriesUpTo(playlistId: String, last: Int): Entries {
        val all = mutableListOf<BaseItemDto>()
        var total = 0
        try {
            while (all.size <= last) {
                val result = api.playlistItems(playlistId, userId, startIndex = all.size, limit = ENTRIES_PAGE)
                total = result.totalRecordCount
                all += result.items
                if (result.items.isEmpty() || all.size >= total) break
            }
        } catch (e: HttpException) {
            // Here the playlist is what is missing, not the edit endpoint
            if (e.code() == NOT_FOUND) throw EditFailure(ProviderError.NotFound)
            throw e
        }
        return Entries(all, maxOf(total, all.size))
    }

    private fun entryIdAt(entries: Entries, slot: PlaylistSlot, op: PlaylistOp): String {
        val item = entries.items.getOrNull(slot.index)
        if (item == null || item.id != slot.track.id) throw EditFailure(ProviderError.Conflict)
        return item.playlistItemId ?: throw EditFailure(ProviderError.Unsupported(op))
    }

    private class Entries(val items: List<BaseItemDto>, val total: Int)

    /** An edit's own verdict, thrown from inside the call and answered as is. */
    private class EditFailure(val error: ProviderError) : Exception()

    /**
     * One write: the answer, [reachable] updated, [changes] ticked when it [wrote] something, and a failure in the
     * edit's terms (403 Forbidden, 405 and the missing endpoints of older servers Unsupported).
     */
    private suspend fun <T> edit(op: PlaylistOp, wrote: (T) -> Boolean = { true }, call: suspend () -> T): Outcome<T> = try {
        val value = call()
        reachableState.value = true
        if (wrote(value)) changesState.update { it + 1 }
        Outcome.Ok(value)
    } catch (e: EditFailure) {
        Outcome.Err(e.error)
    } catch (e: IOException) {
        Outcome.Err(errorOf(e))
    } catch (e: HttpException) {
        Outcome.Err(editErrorOf(e, op))
    } catch (e: SerializationException) {
        Outcome.Err(errorOf(e))
    }

    /** What a search found, in the neutral models. */
    data class SearchFound(val tracks: List<Track>, val artists: List<Artist>, val albums: List<Album>)

    private suspend fun page(list: String, cursor: Page.Cursor?, call: suspend (start: Int) -> ItemsResultDto): Outcome<ItemsPage> {
        val start = cursor?.value?.toIntOrNull() ?: 0
        return fetch("$list@$start", ItemsResultDto.serializer()) { call(start) }.map { result ->
            val end = start + result.items.size
            ItemsPage(
                result.items,
                next = if (result.items.isNotEmpty() && end < result.totalRecordCount) Page.Cursor(end.toString()) else null,
                total = result.totalRecordCount
            )
        }
    }

    /**
     * One call: kept in the cache when it answers, served from it while the server is away. With [fresh] never from the cache
     * (a download's refresh, docs/downloads.md "all-or-nothing"): an answer is the server's of this call, or an error.
     */
    private suspend fun <T> fetch(key: String, serializer: KSerializer<T>, fresh: Boolean = false, call: suspend () -> T): Outcome<T> {
        val error = try {
            val value = call()
            reachableState.value = true
            cache.put(CACHE_VERSION + key, JellyfinApiFactory.json.encodeToString(serializer, value))
            return Outcome.Ok(value)
        } catch (e: IOException) {
            errorOf(e)
        } catch (e: HttpException) {
            errorOf(e)
        } catch (e: SerializationException) {
            errorOf(e)
        }
        if (error == ProviderError.Network || error == ProviderError.Timeout) {
            reachableState.value = false
            val kept = if (fresh) null else saved(key, serializer)
            if (kept != null) return Outcome.Ok(kept)
        } else {
            // A refusal is still an answer: the server is there
            reachableState.value = true
        }
        return Outcome.Err(error)
    }

    /** The answer kept under [key], if there is one that still reads. */
    private suspend fun <T> saved(key: String, serializer: KSerializer<T>): T? = cache.get(CACHE_VERSION + key)?.let { json ->
        try {
            JellyfinApiFactory.json.decodeFromString(serializer, json)
        } catch (_: SerializationException) {
            null
        }
    }

    private class ItemsPage(val items: List<BaseItemDto>, val next: Page.Cursor?, val total: Int) {
        fun <T> mapItems(map: (BaseItemDto) -> T) = Page(items.map(map), next, total)
    }

    companion object {
        const val PAGE_SIZE = 100

        /**
         * The prefix of every key in the list cache. Raised (1 -> 2) when lists began to carry each item's `UserData`: an entry kept by
         * an older build has none, so it is not read any more rather than served as "no favourites".
         */
        const val CACHE_VERSION = "v2:"
        private const val PLAYLIST_CHECK_LIMIT = 5000
        private const val ENTRIES_PAGE = 500
        private const val POPULAR_TRACKS = 10
        private const val SEARCH_TRACKS = 30
        private const val SEARCH_OTHERS = 10
        private const val ALBUM = "MusicAlbum"
        private const val AUDIO = "Audio"
        private const val PLAYLIST = "Playlist"
        private const val FIELDS = "ChildCount"
        private const val BY_NAME = "SortName"
        private const val BY_DISC_AND_TRACK = "ParentIndexNumber,IndexNumber,SortName"
        private const val BY_PLAYS = "PlayCount,SortName"
        private const val BY_YEAR = "ProductionYear,SortName"
        private const val BY_ADDED = "DateCreated"
        private const val DESCENDING = "Descending"
        private const val MUSIC = "music"
        private const val FOLDERS_FIRST = "IsFolder,SortName"
        private const val FOLDER_FIELDS = "ChildCount,RecursiveItemCount"
        private const val PATH = "Path"
        private const val TRACKS_PAGE = 500
        private const val MAX_ITEMS = 10_000

        /** A level's loose tracks: disc, track number, then name. */
        private val DISC_ORDER: Comparator<BaseItemDto> = compareBy<BaseItemDto>({ it.parentIndexNumber ?: 1 }, { it.indexNumber ?: Int.MAX_VALUE })
            .thenBy(NaturalOrder) { it.name.orEmpty() }

        /**
         * Tracks of a whole folder by the tree: at every level the subfolders (natural order) before the loose files,
         * as the level pages list them; inside one folder, [DISC_ORDER] then the file name.
         */
        val TREE_ORDER: Comparator<BaseItemDto> = Comparator { a, b ->
            val da = dirsOf(a.path)
            val db = dirsOf(b.path)
            val common = minOf(da.size, db.size)
            for (k in 0 until common) {
                val c = NaturalOrder.compare(da[k], db[k])
                if (c != 0) return@Comparator c
            }
            when {
                // One lies deeper: its subfolder comes before the other's loose files
                da.size != db.size -> db.size.compareTo(da.size)
                else -> DISC_ORDER.thenBy(NaturalOrder) { it.path.orEmpty().substringAfterLast('/') }.compare(a, b)
            }
        }

        private fun dirsOf(path: String?): List<String> =
            path.orEmpty().replace('\\', '/').substringBeforeLast('/', "").split('/').filter { it.isNotEmpty() }
        private const val FAVORITES = "IsFavorite"
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private const val NOT_FOUND = 404
        private const val METHOD_NOT_ALLOWED = 405
        private const val TOO_MANY = 429

        /** Endpoints a server older than the feature does not have: its 404 means "cannot", not "no such playlist". */
        private val ENDPOINT_OPS = setOf(PlaylistOp.REMOVE, PlaylistOp.MOVE, PlaylistOp.RENAME, PlaylistOp.SET_PUBLIC)

        /** A failed playlist write in the terms the UI acts on: [errorOf] plus Forbidden and Unsupported. */
        fun editErrorOf(e: HttpException, op: PlaylistOp): ProviderError = when (e.code()) {
            FORBIDDEN -> ProviderError.Forbidden
            METHOD_NOT_ALLOWED -> ProviderError.Unsupported(op)
            NOT_FOUND -> if (op in ENDPOINT_OPS) ProviderError.Unsupported(op) else ProviderError.NotFound
            else -> errorOf(e)
        }

        /**
         * A failed favourite write in the terms of the queue: 403 is the user's own refusal (Forbidden), 404 / 405 the answer of a server
         * that has no such route although its version said so (Unsupported; on 10.9+ a 404 may also be an item the user cannot see, the
         * same refusal); everything else as [errorOf].
         */
        fun favouriteErrorOf(e: HttpException, kind: FavKind): ProviderError = when (e.code()) {
            FORBIDDEN -> ProviderError.Forbidden
            NOT_FOUND, METHOD_NOT_ALLOWED -> ProviderError.Unsupported(kind)
            else -> errorOf(e)
        }

        /** A failed call in the terms the UI acts on (D73). */
        fun errorOf(e: Throwable): ProviderError = when (e) {
            is HttpException -> when (e.code()) {
                UNAUTHORIZED, FORBIDDEN -> ProviderError.Unauthorized
                NOT_FOUND -> ProviderError.NotFound
                TOO_MANY -> ProviderError.RateLimited
                else -> ProviderError.Server(e.code())
            }
            is SocketTimeoutException -> ProviderError.Timeout
            is IOException -> ProviderError.Network
            else -> ProviderError.Unknown(e.message)
        }
    }
}

/** The cached form of the library's counts. */
@Serializable
internal data class CountsDto(
    @SerialName("albums") val albums: Int,
    @SerialName("artists") val artists: Int,
    @SerialName("genres") val genres: Int,
    @SerialName("playlists") val playlists: Int
)

/** A page's head item and its tracks, as cached. */
@Serializable
internal data class ItemWithItemsDto(
    @SerialName("head") val head: BaseItemDto,
    @SerialName("items") val items: List<BaseItemDto>
)

@Serializable
internal data class ArtistDto(
    @SerialName("head") val head: BaseItemDto,
    @SerialName("popular") val popular: List<BaseItemDto>,
    @SerialName("albums") val albums: List<BaseItemDto>
)
