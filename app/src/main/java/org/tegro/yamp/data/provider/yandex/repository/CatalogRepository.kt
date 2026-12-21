package org.tegro.yamp.data.provider.yandex.repository

import org.tegro.yamp.data.dto.AlbumDto
import org.tegro.yamp.data.dto.ArtistAlbumsDto
import org.tegro.yamp.data.dto.ArtistBriefDto
import org.tegro.yamp.data.network.YandexClients
import org.tegro.yamp.data.provider.yandex.network.YandexMusicApi
import org.tegro.yamp.domain.account.AccountId
import javax.inject.Inject
import javax.inject.Singleton

/** Artist and album pages. Kept in memory for the session, so going back and forth costs no requests. */
@Singleton
class CatalogRepository @Inject constructor(
    private val clients: YandexClients
) {
    /** Retrofit proxies have identity, not value equality. A replacement login gets a new API. */
    private class Key(val account: AccountId, val api: YandexMusicApi, val id: String) {
        override fun equals(other: Any?): Boolean =
            other is Key && account == other.account && id == other.id && api === other.api

        override fun hashCode() = 31 * (31 * account.hashCode() + id.hashCode()) + System.identityHashCode(api)
    }
    private val artists = lruMap<Key, ArtistBriefDto>()
    private val albums = lruMap<Key, AlbumDto>()

    /** The artist's page with every release, own and appearances. Throws on a network error. */
    suspend fun artist(id: String, account: AccountId): ArtistBriefDto {
        val key = Key(account, clients.api(account), id)
        return synchronized(artists) { artists[key] } ?: loadArtist(id, key.api)
            .also { synchronized(artists) { artists[key] = it } }
    }

    /**
     * The artist as the service has it now, for a download's refresh (docs/downloads.md, all-or-nothing): never from the session
     * copy, the release lists read to their end by paging, and whether they were: false when a list was cut short (the service
     * counts more releases than were listed, a page came back empty, the page cap was hit). Throws when any request fails.
     */
    suspend fun artistFresh(id: String, account: AccountId): Pair<ArtistBriefDto, Boolean> {
        val api = clients.api(account)
        val brief = api.getArtistBriefInfo(id).result ?: error("Empty artist " + id)
        val lists = brief.copy(popularTracks = brief.popularTracks.distinctBy { it.idString }).withAllReleasesStrict(
            direct = { page -> api.getArtistDirectAlbums(id, page, ARTIST_PAGE_SIZE).result ?: error("No albums of artist " + id) },
            also = { page -> api.getArtistAlsoAlbums(id, page, ARTIST_PAGE_SIZE).result ?: error("No appearances of artist " + id) }
        )
        return lists
    }

    private suspend fun loadArtist(id: String, api: YandexMusicApi): ArtistBriefDto {
        val brief = api.getArtistBriefInfo(id).result ?: error("Empty artist " + id)
        return brief.copy(popularTracks = brief.popularTracks.distinctBy { it.idString }).withAllReleases(
            direct = { page -> api.getArtistDirectAlbums(id, page, ARTIST_PAGE_SIZE).result ?: error("No albums of artist " + id) },
            also = { page -> api.getArtistAlsoAlbums(id, page, ARTIST_PAGE_SIZE).result ?: error("No appearances of artist " + id) }
        )
    }

    /** Throws on a network error. */
    suspend fun album(id: String, account: AccountId, fresh: Boolean = false): AlbumDto {
        val key = Key(account, clients.api(account), id)
        return synchronized(albums) { albums[key].takeUnless { fresh } } ?: (key.api.getAlbumWithTracks(id).result ?: error("Empty album " + id))
            .also { synchronized(albums) { albums[key] = it } }
    }

    private fun <K, V> lruMap(): MutableMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > CACHE_SIZE
    }

    private companion object {
        const val CACHE_SIZE = 20
    }
}

/** Releases asked per page, and the most pages asked: 1000 releases of one kind. */
internal const val ARTIST_PAGE_SIZE = 100
internal const val ARTIST_MAX_PAGES = 10

/**
 * `brief-info` lists only a few releases (9 of an artist's 56): where its counts say there are more — or say
 * nothing — the whole list is read page by page. An empty answer keeps what `brief-info` listed.
 */
internal suspend fun ArtistBriefDto.withAllReleases(
    direct: suspend (page: Int) -> ArtistAlbumsDto,
    also: suspend (page: Int) -> ArtistAlbumsDto
): ArtistBriefDto {
    suspend fun full(listed: List<AlbumDto>, count: Int?, page: suspend (Int) -> ArtistAlbumsDto): List<AlbumDto> =
        if (count != null && count <= listed.size) listed else allArtistAlbums(page).ifEmpty { listed }
    return copy(
        albums = full(albums, artist?.counts?.directAlbums, direct),
        alsoAlbums = full(alsoAlbums, artist?.counts?.alsoAlbums, also)
    )
}

/**
 * Every release of a paged list, once each (a list keyed by id must not hold one twice): until the pager's total
 * is reached, a page brings nothing new, or [ARTIST_MAX_PAGES] pages were read.
 */
internal suspend fun allArtistAlbums(page: suspend (Int) -> ArtistAlbumsDto): List<AlbumDto> = readArtistAlbums(page).albums

/** A paged list of releases and whether it was read to its end (not stopped by the page cap). */
internal class ReadReleases(val albums: List<AlbumDto>, val ended: Boolean)

internal suspend fun readArtistAlbums(page: suspend (Int) -> ArtistAlbumsDto): ReadReleases {
    val found = LinkedHashMap<String, AlbumDto>()
    var ended = false
    for (index in 0 until ARTIST_MAX_PAGES) {
        val answer = page(index)
        val before = found.size
        answer.albums.forEach { album -> album.idString?.let { found.getOrPut(it) { album } } }
        val total = answer.pager?.total
        if (found.size == before || (total != null && found.size >= total)) {
            ended = true
            break
        }
    }
    return ReadReleases(found.values.toList(), ended)
}

/**
 * [withAllReleases] for a refresh: the same lists, and whether they can be trusted to be whole. A list that the counts call short
 * is read page by page, and it is whole only when the paging ended by itself, brought something, and reached what the service
 * counts. An empty answer is not taken for "no more" (the listing of `brief-info` stays, and the lists are not whole). A failed
 * page throws: nothing is read half way.
 */
internal suspend fun ArtistBriefDto.withAllReleasesStrict(
    direct: suspend (page: Int) -> ArtistAlbumsDto,
    also: suspend (page: Int) -> ArtistAlbumsDto
): Pair<ArtistBriefDto, Boolean> {
    suspend fun full(listed: List<AlbumDto>, count: Int?, page: suspend (Int) -> ArtistAlbumsDto): Pair<List<AlbumDto>, Boolean> {
        if (count != null && count <= listed.size) return listed to true
        val read = readArtistAlbums(page)
        val whole = read.albums.isNotEmpty() && read.ended && (count == null || read.albums.size >= count)
        return (read.albums.ifEmpty { listed }) to whole
    }
    val (own, ownWhole) = full(albums, artist?.counts?.directAlbums, direct)
    val (extra, extraWhole) = full(alsoAlbums, artist?.counts?.alsoAlbums, also)
    return copy(albums = own, alsoAlbums = extra) to (ownWhole && extraWhole)
}
