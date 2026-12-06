package com.hans.aura.data

import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

interface JellyfinApi {

    @POST("Users/AuthenticateByName")
    suspend fun authenticateByName(@Body body: AuthRequest): AuthResponse

    // ---- Quick Connect (sign-in without typing a password on a TV) ----
    // All of these are called BEFORE there is a session, so the caller must
    // build the api for an explicit server URL (JellyfinClient.apiForServer).

    @GET("QuickConnect/Enabled")
    suspend fun quickConnectEnabled(): Boolean

    @POST("QuickConnect/Initiate")
    suspend fun quickConnectInitiate(): QuickConnectResult

    @GET("QuickConnect/Connect")
    suspend fun quickConnectConnect(@Query("secret") secret: String): QuickConnectResult

    @POST("Users/AuthenticateWithQuickConnect")
    suspend fun authenticateWithQuickConnect(@Body body: QuickConnectAuthRequest): AuthResponse


    // ---- Browse ----

    @GET("Items")
    suspend fun getItems(
        @Query("userId") userId: String,
        @Query("IncludeItemTypes") includeItemTypes: String? = null,
        @Query("ExcludeItemTypes") excludeItemTypes: String? = null,
        @Query("Genres") genres: String? = null,
        // ItemFilter enum (spec: IsFavorite, IsNotFavorite, IsPlayed, ...).
        // Used by the Liked browse tab.
        @Query("Filters") filters: String? = null,
        // Explicit: favourites arrive through UserData, not through Fields.
        @Query("EnableUserData") enableUserData: Boolean = true,
        @Query("Recursive") recursive: Boolean = true,
        @Query("ParentId") parentId: String? = null,
        @Query("ArtistIds") artistIds: String? = null,
        @Query("AlbumArtistIds") albumArtistIds: String? = null,
        @Query("SearchTerm") searchTerm: String? = null,
        // Hydrates a known set of ids (the Atmos browse path: ids come from the
        // whole-library Atmos scan, metadata is fetched in chunks of 100).
        @Query("Ids") ids: String? = null,
        @Query("SortBy") sortBy: String = "SortName",
        @Query("SortOrder") sortOrder: String = "Ascending",
        @Query("Limit") limit: Int = 100,
        @Query("StartIndex") startIndex: Int = 0,
        // UserData is requested because resume-where-you-left-off reads
        // UserData.PlaybackPositionTicks off the tapped item and smart shuffle
        // reads PlayCount/LastPlayedDate; Jellyfin only returns UserData when
        // it is asked for.
        @Query("Fields") fields: String =
            "PrimaryImageAspectRatio,MediaSources,ChildCount,Path,UserData",
        @Query("ImageTypeLimit") imageTypeLimit: Int = 1,
        // A-Z jump. Spec (12.4.0, GET /Items): `nameStartsWithOrGreater`, a string
        // compared against SortName, so it only makes sense with SortBy=SortName.
        @Query("nameStartsWithOrGreater") nameStartsWithOrGreater: String? = null
    ): ItemsResponse

    /**
     * Pages for the local library index. Returns the [retrofit2.Response] because the next
     * delta starts from the server's own clock (the Date header): no item field exposes
     * DateLastSaved. `minDateLastSaved` (spec 12.4.0) covers metadata and playlist edits only;
     * despite its name `minDateLastSavedForUser` filters the same column, so favourites and
     * plays have to be read separately.
     */
    @GET("Items")
    suspend fun getIndexItems(
        @Query("userId") userId: String,
        @Query("IncludeItemTypes") includeItemTypes: String,
        @Query("ParentId") parentId: String? = null,
        @Query("Ids") ids: String? = null,
        @Query("Filters") filters: String? = null,
        @Query("minDateLastSaved") minDateLastSaved: String? = null,
        @Query("Fields") fields: String? = null,
        @Query("SortBy") sortBy: String = "SortName",
        @Query("SortOrder") sortOrder: String = "Ascending",
        @Query("Limit") limit: Int,
        @Query("StartIndex") startIndex: Int = 0,
        @Query("Recursive") recursive: Boolean = true,
        @Query("EnableUserData") enableUserData: Boolean = true,
        @Query("ImageTypeLimit") imageTypeLimit: Int = 1
    ): retrofit2.Response<ItemsResponse>

    @GET("Items/{itemId}")
    suspend fun getItem(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("userId") userId: String
    ): JellyfinItem

    /** The user's libraries (Settings > Libraries shown in Aura, and the list the
     *  per-library query strategy filters). */
    @GET("UserViews")
    suspend fun getUserViews(
        @Query("userId") userId: String
    ): ItemsResponse

    @GET("Artists/AlbumArtists")
    suspend fun getAlbumArtists(
        @Query("userId") userId: String,
        @Query("SortBy") sortBy: String = "SortName",
        @Query("SortOrder") sortOrder: String = "Ascending",
        @Query("Limit") limit: Int = 200,
        @Query("StartIndex") startIndex: Int = 0,
        @Query("Fields") fields: String = "PrimaryImageAspectRatio",
        @Query("ImageTypeLimit") imageTypeLimit: Int = 1,
        // Per-library filtering for library selection (see data/LibraryFilter.kt).
        @Query("ParentId") parentId: String? = null,
        // A-Z jump on the Artists grid (same param as /Items).
        @Query("nameStartsWithOrGreater") nameStartsWithOrGreater: String? = null
    ): ItemsResponse

    // ---- Discovery (radio / similar / genres) ----
    // All verified against references/jellyfin-openapi-stable.json (12.4.0):
    //   GET /Items/{itemId}/InstantMix     - userId, limit, fields
    //   GET /Artists/{itemId}/InstantMix   - same query params
    //   GET /Songs/{itemId}/InstantMix     - same (songs are Items; /Items covers tracks)
    //   GET /MusicGenres/{name}/InstantMix - path is the genre NAME, not an id
    //   GET /Artists/{itemId}/Similar      - excludeArtistIds, userId, limit, fields
    // Responses are ItemsResponse (QueryResult<BaseItemDto>).

    @GET("Items/{itemId}/InstantMix")
    suspend fun instantMix(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("userId") userId: String,
        @Query("limit") limit: Int,
        @Query("Fields") fields: String = "PrimaryImageAspectRatio,MediaSources,ChildCount",
        @Query("enableUserData") enableUserData: Boolean? = null,
        @Query("ImageTypeLimit") imageTypeLimit: Int = 1
    ): ItemsResponse

    @GET("Artists/{itemId}/InstantMix")
    suspend fun artistInstantMix(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("userId") userId: String,
        @Query("limit") limit: Int = 50,
        @Query("Fields") fields: String = "PrimaryImageAspectRatio,MediaSources,ChildCount",
        @Query("ImageTypeLimit") imageTypeLimit: Int = 1
    ): ItemsResponse

    @GET("MusicGenres/{name}/InstantMix")
    suspend fun genreInstantMix(
        @retrofit2.http.Path("name") name: String,
        @Query("userId") userId: String,
        @Query("limit") limit: Int = 50,
        @Query("Fields") fields: String = "PrimaryImageAspectRatio,MediaSources,ChildCount",
        @Query("ImageTypeLimit") imageTypeLimit: Int = 1
    ): ItemsResponse

    @GET("Artists/{itemId}/Similar")
    suspend fun getSimilarArtists(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("userId") userId: String,
        @Query("limit") limit: Int = 20,
        @Query("Fields") fields: String = "PrimaryImageAspectRatio"
    ): ItemsResponse

    // ---- Playlists ----

    @GET("Playlists/{playlistId}")
    suspend fun getPlaylist(
        @retrofit2.http.Path("playlistId") playlistId: String
    ): PlaylistDetails

    @GET("Playlists/{playlistId}/Items")
    suspend fun getPlaylistItems(
        @retrofit2.http.Path("playlistId") playlistId: String,
        @Query("userId") userId: String
    ): ItemsResponse

    @POST("Playlists")
    suspend fun createPlaylist(
        @Query("Name") name: String,
        @Query("Ids") ids: String? = null,
        @Query("UserId") userId: String,
        @Body body: PlaylistRequest
    ): JellyfinItem

    @POST("Playlists/{playlistId}")
    suspend fun updatePlaylist(
        @retrofit2.http.Path("playlistId") playlistId: String,
        @Body body: PlaylistItemsUpdate
    ): retrofit2.Response<Unit>

    @POST("Playlists/{playlistId}/Items")
    suspend fun addToPlaylist(
        @retrofit2.http.Path("playlistId") playlistId: String,
        @Query("Ids") ids: String,
        // Passed explicitly: Jellyfin resolves playlist permissions from this,
        // and omitting it made some adds silently no-op.
        @Query("UserId") userId: String? = null
    ): retrofit2.Response<Unit>

    /**
     * Moves a playlist entry to [newIndex]. Verified against the bundled
     * OpenAPI spec (operationId MoveItem): POST, all three params in the path,
     * no query/body, 204 on success. Returns 4xx/5xx as a Response, never throws.
     */
    @POST("Playlists/{playlistId}/Items/{itemId}/Move/{newIndex}")
    suspend fun movePlaylistItem(
        @retrofit2.http.Path("playlistId") playlistId: String,
        @retrofit2.http.Path("itemId") itemId: String,
        @retrofit2.http.Path("newIndex") newIndex: Int
    ): retrofit2.Response<Unit>

    @DELETE("Playlists/{playlistId}/Items")
    suspend fun removeFromPlaylist(
        @retrofit2.http.Path("playlistId") playlistId: String,
        @Query("entryIds") entryIds: String
    ): retrofit2.Response<Unit>

    // ---- Favorites (verified against the bundled OpenAPI spec: operationId
    // MarkFavoriteItem / UnmarkFavoriteItem, POST/DELETE with itemId in the
    // path and userId as a query param; 200 returns the updated UserItemDataDto,
    // which is exactly our UserData). Retrofit returns 4xx/5xx as a Response,
    // never as a throw — callers must check isSuccessful.

    @POST("UserFavoriteItems/{itemId}")
    suspend fun markFavorite(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("userId") userId: String
    ): retrofit2.Response<UserData>

    @DELETE("UserFavoriteItems/{itemId}")
    suspend fun unmarkFavorite(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("userId") userId: String
    ): retrofit2.Response<UserData>

    // ---- Lyrics (Jellyfin >= 10.9) ----

    @GET("Audio/{itemId}/lyrics")
    suspend fun getLyrics(
        @retrofit2.http.Path("itemId") itemId: String
    ): LyricsResponse

    @GET("Audio/{itemId}/RemoteSearch/Lyrics")
    suspend fun searchRemoteLyrics(
        @retrofit2.http.Path("itemId") itemId: String
    ): List<RemoteLyricDto>

    @POST("Audio/{itemId}/RemoteSearch/Lyrics/{lyricId}")
    suspend fun downloadRemoteLyrics(
        @retrofit2.http.Path("itemId") itemId: String,
        @retrofit2.http.Path("lyricId") lyricId: String
    ): LyricsResponse

    @POST("Audio/{itemId}/Lyrics")
    suspend fun uploadLyrics(
        @retrofit2.http.Path("itemId") itemId: String,
        @Query("fileName") fileName: String,
        @Body lyrics: okhttp3.RequestBody
    ): LyricsResponse

    // ---- Playback reporting ----

    @POST("Sessions/Playing")
    suspend fun reportPlaybackStart(
        @Body body: PlaybackStartInfo
    ): retrofit2.Response<Unit>

    @POST("Sessions/Playing/Progress")
    suspend fun reportPlaybackProgress(
        @Body body: PlaybackProgressInfo
    ): retrofit2.Response<Unit>

    @POST("Sessions/Playing/Stopped")
    suspend fun reportPlaybackStopped(
        @Body body: PlaybackStopInfo
    ): retrofit2.Response<Unit>
}
