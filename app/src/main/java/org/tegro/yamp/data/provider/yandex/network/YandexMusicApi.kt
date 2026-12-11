package org.tegro.yamp.data.provider.yandex.network

import org.tegro.yamp.data.dto.ArtistDto

import org.tegro.yamp.data.dto.AccountStatusResponseDto
import org.tegro.yamp.data.dto.DownloadInfoResponseDto
import org.tegro.yamp.data.dto.ResponseWrapper
import org.tegro.yamp.data.dto.SearchResponseDto
import org.tegro.yamp.data.dto.TrackDetailsDto
import org.tegro.yamp.data.dto.TracksResponseDto
import retrofit2.http.GET
import retrofit2.http.Path
import org.tegro.yamp.data.network.LosslessSigner

interface YandexMusicApi {

    @GET("account/status")
    suspend fun getAccountStatus(): ResponseWrapper<AccountStatusResponseDto>

    @GET("https://login.yandex.ru/info?format=json")
    suspend fun getYandexLoginInfo(): org.tegro.yamp.data.dto.YandexLoginInfoDto

    @retrofit2.http.FormUrlEncoded
    @retrofit2.http.POST("tracks")
    suspend fun getTracksMetadata(
        @retrofit2.http.Field("track-ids") trackIds: List<String>
    ): ResponseWrapper<List<TrackDetailsDto>>

    @GET("tracks")
    suspend fun getTracksMetadataQuery(
        @retrofit2.http.Query("track-ids") trackIds: String
    ): ResponseWrapper<List<TrackDetailsDto>>

    @GET("users/{userId}/likes/tracks")
    suspend fun getLikedTracks(
        @Path("userId") userId: String,
        @retrofit2.http.Query("rich-tracks") richTracks: Boolean = true
    ): ResponseWrapper<TracksResponseDto>

    /** The albums the user liked, with the album in each entry (`rich`); newest first. */
    @GET("users/{userId}/likes/albums")
    suspend fun getLikedAlbums(
        @Path("userId") userId: String,
        @retrofit2.http.Query("rich") rich: Boolean = true
    ): ResponseWrapper<List<org.tegro.yamp.data.dto.LikedAlbumDto>>

    /**
     * Other users' playlists the account liked: each entry names the playlist (`uid` of its owner, `kind`, title, count; no tracks) and
     * when. The account's own playlists are not here (they are `playlists/list`).
     */
    @GET("users/{userId}/likes/playlists")
    suspend fun getLikedPlaylists(
        @Path("userId") userId: String
    ): ResponseWrapper<List<org.tegro.yamp.data.dto.LikedPlaylistDto>>

    /** The artists the user liked (without timestamps: the artists themselves). */
    @GET("users/{userId}/likes/artists")
    suspend fun getLikedArtists(
        @Path("userId") userId: String,
        @retrofit2.http.Query("with-timestamps") withTimestamps: Boolean = false
    ): ResponseWrapper<List<ArtistDto>>

    @GET("users/{userId}/likes/tracks")
    suspend fun getLikedTracksRaw(
        @Path("userId") userId: String,
        @retrofit2.http.Query("rich-tracks") richTracks: Boolean = false
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/{kind}")
    suspend fun getPlaylistRaw(
        @Path("userId") userId: String,
        @Path("kind") kind: String = "3"
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/list")
    suspend fun getPlaylistsListRaw(
        @Path("userId") userId: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/list")
    suspend fun getUserPlaylists(
        @Path("userId") userId: String
    ): ResponseWrapper<List<org.tegro.yamp.data.dto.UserPlaylistDto>>

    @GET("users/{userId}/playlists/{kind}")
    suspend fun getUserPlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String
    ): ResponseWrapper<org.tegro.yamp.data.dto.UserPlaylistDto>

    @retrofit2.http.POST("users/{userId}/playlists/create")
    @retrofit2.http.FormUrlEncoded
    suspend fun createPlaylist(
        @Path("userId") userId: String,
        @retrofit2.http.Field("title") title: String,
        @retrofit2.http.Field("visibility") visibility: String = "private"
    ): ResponseWrapper<org.tegro.yamp.data.dto.UserPlaylistDto>

    @retrofit2.http.POST("users/{userId}/playlists/{kind}/name")
    @retrofit2.http.FormUrlEncoded
    suspend fun renamePlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Field("value") title: String
    ): ResponseWrapper<org.tegro.yamp.data.dto.UserPlaylistDto>

    /** [value]: "public" or "private". */
    @retrofit2.http.POST("users/{userId}/playlists/{kind}/visibility")
    @retrofit2.http.FormUrlEncoded
    suspend fun setPlaylistVisibility(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Field("value") value: String
    ): ResponseWrapper<org.tegro.yamp.data.dto.UserPlaylistDto>

    @retrofit2.http.POST("users/{userId}/playlists/{kind}/delete")
    suspend fun deletePlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** [diff] is a JSON list of insert/delete operations against [revision] (see `PlaylistDiff`). */
    @retrofit2.http.POST("users/{userId}/playlists/{kind}/change-relative")
    @retrofit2.http.FormUrlEncoded
    suspend fun changePlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Field("diff") diff: String,
        @retrofit2.http.Field("revision") revision: Int
    ): ResponseWrapper<org.tegro.yamp.data.dto.UserPlaylistDto>

    @GET("tracks/{trackId}/download-info")
    suspend fun getTrackDownloadInfo(
        @Path("trackId") trackId: String
    ): ResponseWrapper<List<DownloadInfoResponseDto>>

    @GET("get-file-info")
    suspend fun getFileInfo(
        @retrofit2.http.Header("X-Yandex-Music-Client") clientHeader: String,
        @retrofit2.http.Header("User-Agent") userAgent: String,
        @retrofit2.http.Query("trackId") trackId: String,
        @retrofit2.http.Query("quality") quality: String = "lossless",
        @retrofit2.http.Query("codecs") codecs: String = LosslessSigner.DEFAULT_CODECS,
        @retrofit2.http.Query("transports") transports: String = "raw",
        @retrofit2.http.Query("ts") ts: Long,
        @retrofit2.http.Query("sign") sign: String
    ): org.tegro.yamp.data.dto.FileInfoResponseDto

    @GET
    suspend fun getRawUrl(@retrofit2.http.Url url: String): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("artists/{artistId}/brief-info")
    suspend fun getArtistBriefInfo(
        @Path("artistId") artistId: String
    ): ResponseWrapper<org.tegro.yamp.data.dto.ArtistBriefDto>

    /** The artist's own releases, all of them, newest first. */
    @GET("artists/{artistId}/direct-albums")
    suspend fun getArtistDirectAlbums(
        @Path("artistId") artistId: String,
        @retrofit2.http.Query("page") page: Int,
        @retrofit2.http.Query("page-size") pageSize: Int,
        @retrofit2.http.Query("sort-by") sortBy: String = "year"
    ): ResponseWrapper<org.tegro.yamp.data.dto.ArtistAlbumsDto>

    /** Other artists' releases the artist appears on. */
    @GET("artists/{artistId}/also-albums")
    suspend fun getArtistAlsoAlbums(
        @Path("artistId") artistId: String,
        @retrofit2.http.Query("page") page: Int,
        @retrofit2.http.Query("page-size") pageSize: Int
    ): ResponseWrapper<org.tegro.yamp.data.dto.ArtistAlbumsDto>

    @GET("albums/{albumId}/with-tracks")
    suspend fun getAlbumWithTracks(
        @Path("albumId") albumId: String
    ): ResponseWrapper<org.tegro.yamp.data.dto.AlbumDto>

    @GET("search")
    suspend fun search(
        @retrofit2.http.Query("text") text: String,
        @retrofit2.http.Query("type") type: String = "all",
        @retrofit2.http.Query("page") page: Int = 0
    ): ResponseWrapper<SearchResponseDto>

    @retrofit2.http.POST("users/{userId}/likes/tracks/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/tracks/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** Likes an album ([albumIds] one id); the form field of the service is `album-ids`. */
    @retrofit2.http.POST("users/{userId}/likes/albums/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likeAlbum(
        @Path("userId") userId: String,
        @retrofit2.http.Field("album-ids") albumIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/albums/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikeAlbum(
        @Path("userId") userId: String,
        @retrofit2.http.Field("album-ids") albumIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/artists/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likeArtist(
        @Path("userId") userId: String,
        @retrofit2.http.Field("artist-ids") artistIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/artists/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikeArtist(
        @Path("userId") userId: String,
        @retrofit2.http.Field("artist-ids") artistIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** Likes a playlist; [playlistIds] is one `owner:kind` (the owner's uid and the playlist's number). */
    @retrofit2.http.POST("users/{userId}/likes/playlists/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likePlaylist(
        @Path("userId") userId: String,
        @retrofit2.http.Field("playlist-ids") playlistIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/playlists/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikePlaylist(
        @Path("userId") userId: String,
        @retrofit2.http.Field("playlist-ids") playlistIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/dislikes/tracks/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun dislikeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/dislikes/tracks/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun removeDislikeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** Tracks of a rotor station: "user:onyourwave" (My Wave) or "track:<id>" (a wave by a track). */
    @GET("rotor/station/{station}/tracks")
    suspend fun getStationTracks(
        @Path("station", encoded = true) station: String,
        @retrofit2.http.Query("queue") queue: String? = null,
        /** The station's settings (character, mood, language) apply to what it offers. */
        @retrofit2.http.Query("settings2") settings2: Boolean = true
    ): ResponseWrapper<org.tegro.yamp.data.dto.RotorStationTracksResponseDto>

    /** What was heard: a JSON body (see RotorFeedbackBody), the batch the track came in as a parameter. */
    @retrofit2.http.POST("rotor/station/{station}/feedback")
    suspend fun sendStationFeedback(
        @Path("station", encoded = true) station: String,
        @retrofit2.http.Body feedback: kotlinx.serialization.json.JsonObject,
        @retrofit2.http.Query("batch-id") batchId: String? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** The station and the user's settings for it (character, mood, language). */
    @GET("rotor/station/{station}/info")
    suspend fun getStationInfo(
        @Path("station", encoded = true) station: String
    ): ResponseWrapper<List<org.tegro.yamp.data.dto.RotorStationInfoDto>>

    @retrofit2.http.POST("rotor/station/{station}/settings2")
    suspend fun setStationSettings(
        @Path("station", encoded = true) station: String,
        @retrofit2.http.Body settings: kotlinx.serialization.json.JsonObject
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>
}
