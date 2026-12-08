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
    /** The account context's API; calls name their own account from Phase 2a step 4 on. */
    private val api: YandexMusicApi get() = clients.current()

    private val artists = lruMap<String, ArtistBriefDto>()
    private val albums = lruMap<String, AlbumDto>()

    /** [account]: whose API asks (a provider's own, step 10); null: the account context. */
    private fun apiFor(account: AccountId?): YandexMusicApi = account?.let(clients::api) ?: api

    /** The artist's page with every release, own and appearances. Throws on a network error. */
    suspend fun artist(id: String, account: AccountId? = null): ArtistBriefDto =
        synchronized(artists) { artists[id] } ?: loadArtist(id, apiFor(account))
            .also { synchronized(artists) { artists[id] = it } }

    private suspend fun loadArtist(id: String, api: YandexMusicApi): ArtistBriefDto {
        val brief = api.getArtistBriefInfo(id).result ?: error("Empty artist " + id)
        return brief.copy(popularTracks = brief.popularTracks.distinctBy { it.idString }).withAllReleases(
            direct = { page -> api.getArtistDirectAlbums(id, page, ARTIST_PAGE_SIZE).result ?: error("No albums of artist " + id) },
            also = { page -> api.getArtistAlsoAlbums(id, page, ARTIST_PAGE_SIZE).result ?: error("No appearances of artist " + id) }
        )
    }

    /** Throws on a network error. */
    suspend fun album(id: String, account: AccountId? = null): AlbumDto =
        synchronized(albums) { albums[id] } ?: (apiFor(account).getAlbumWithTracks(id).result ?: error("Empty album " + id))
            .also { synchronized(albums) { albums[id] = it } }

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
internal suspend fun allArtistAlbums(page: suspend (Int) -> ArtistAlbumsDto): List<AlbumDto> {
    val found = LinkedHashMap<String, AlbumDto>()
    for (index in 0 until ARTIST_MAX_PAGES) {
        val answer = page(index)
        val before = found.size
        answer.albums.forEach { album -> album.idString?.let { found.getOrPut(it) { album } } }
        val total = answer.pager?.total
        if (found.size == before || (total != null && found.size >= total)) break
    }
    return found.values.toList()
}
