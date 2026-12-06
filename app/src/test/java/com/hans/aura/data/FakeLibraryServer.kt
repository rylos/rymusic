package com.hans.aura.data

import java.time.Instant
import okhttp3.Headers
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response

/** A small Jellyfin library with the query rules the index depends on (server 12.4). */
class FakeLibraryServer : JellyfinApi by FakeJellyfinApi() {
    class Row(var item: JellyfinItem, val library: String?, var savedAt: Long)
    data class Call(
        val parentId: String?, val types: String, val filters: String?, val since: String?, val ids: String?,
        val startIndex: Int, val limit: Int
    )

    val rows = LinkedHashMap<String, Row>()
    val playlists = LinkedHashMap<String, MutableList<String>>()
    val calls = mutableListOf<Call>()
    val playlistCalls = mutableListOf<String>()
    val browseCalls = mutableListOf<String?>()
    var clock = Instant.parse("2026-12-01T10:00:00Z").toEpochMilli()
    var failWhen: (Call) -> Boolean = { false }
    var onPage: suspend (Call) -> Unit = {}

    fun put(item: JellyfinItem, library: String? = "music") {
        rows[item.id] = Row(item, library, clock)
    }

    fun track(
        id: String, name: String = id, sortName: String = "0001 - 0001 - $name", album: String? = "Album",
        artist: String = "Artist", genres: List<String> = emptyList(), year: Int? = null, playCount: Int = 0,
        lastPlayed: Long? = null, favorite: Boolean = false, added: Long = clock, ticks: Long = 10_000_000,
        atmos: Boolean = false, library: String = "music"
    ) = put(JellyfinItem(
        id = id, name = name, type = "Audio", sortName = sortName, album = album, albumId = album?.let { "al-$it" },
        albumArtist = artist, artists = listOf(artist), artistItems = listOf(NameId("ar-$artist", artist)),
        albumArtists = listOf(NameId("ar-$artist", artist)), genres = genres, year = year, runTimeTicks = ticks,
        dateCreated = Instant.ofEpochMilli(added).toString(),
        mediaSources = listOf(MediaSource(id = id, container = "mp3", path = "/secret/$id", mediaStreams = listOf(
            if (atmos) MediaStream("eac3", "Dolby Digital Plus + Dolby Atmos") else MediaStream("mp3")
        ))),
        userData = UserData(0, playCount, lastPlayed?.let { Instant.ofEpochMilli(it).toString() }, favorite)
    ), library)

    fun other(
        id: String, type: String, name: String = id, sortName: String = LibraryIndex.sortShape(name),
        library: String? = "music", genres: List<String> = emptyList()
    ) = put(JellyfinItem(id = id, name = name, type = type, sortName = sortName, genres = genres,
        dateCreated = Instant.ofEpochMilli(clock).toString(), userData = UserData(isFavorite = false)), library)

    fun playlist(id: String, vararg tracks: String) {
        other(id, "Playlist", library = null)
        playlists[id] = tracks.toMutableList()
    }

    fun userData(id: String, change: (UserData) -> UserData) {
        // Does not touch DateLastSaved, as on the real server.
        val row = rows.getValue(id)
        row.item = row.item.copy(userData = change(row.item.userData ?: UserData()))
    }

    override suspend fun getIndexItems(
        userId: String, includeItemTypes: String, parentId: String?, ids: String?, filters: String?,
        minDateLastSaved: String?, fields: String?, sortBy: String, sortOrder: String, limit: Int, startIndex: Int,
        recursive: Boolean, enableUserData: Boolean, imageTypeLimit: Int
    ): Response<ItemsResponse> {
        val call = Call(parentId, includeItemTypes, filters, minDateLastSaved, ids, startIndex, limit)
        synchronized(calls) { calls += call }
        val types = includeItemTypes.split(',')
        val wanted = ids?.split(',')?.toSet()
        val since = minDateLastSaved?.let { Instant.parse(it).toEpochMilli() }
        val found = rows.values.filter {
            it.item.type in types && (parentId == null || it.library == parentId) &&
                (wanted == null || it.item.id in wanted) && (since == null || it.savedAt >= since) &&
                (filters != "IsFavorite" || it.item.userData?.isFavorite == true) &&
                (filters != "IsPlayed" || (it.item.userData?.playCount ?: 0) > 0)
        }.map { it.item }
        val sorted = if (sortBy == "DatePlayed") found.sortedByDescending { it.userData?.lastPlayedDate.orEmpty() }
            else found.sortedWith(compareBy({ it.sortName }, { it.name }))
        val page = sorted.drop(startIndex).take(limit)
            .map { if (fields == null) it.copy(sortName = null, genres = null, mediaSources = null, dateCreated = null) else it }
        // The answer is fixed here; whatever the test does next is newer than this page.
        onPage(call)
        if (failWhen(call)) return Response.error(404, "".toResponseBody())
        val headers = Headers.Builder().add("Date", java.util.Date(clock)).build()
        return Response.success(ItemsResponse(page, found.size, startIndex), headers)
    }

    override suspend fun getAlbumArtists(
        userId: String, sortBy: String, sortOrder: String, limit: Int, startIndex: Int, fields: String,
        imageTypeLimit: Int, parentId: String?, nameStartsWithOrGreater: String?
    ): ItemsResponse {
        val names = rows.values.filter { it.item.type == "Audio" && (parentId == null || it.library == parentId) }
            .mapNotNull { it.item.albumArtist }.distinct().sorted()
        return ItemsResponse(names.drop(startIndex).take(limit).map {
            JellyfinItem(id = "ar-$it", name = it, type = "MusicArtist", sortName = LibraryIndex.sortShape(it))
        }, names.size, startIndex)
    }

    override suspend fun getPlaylistItems(playlistId: String, userId: String): ItemsResponse {
        playlistCalls += playlistId
        val items = playlists[playlistId].orEmpty().mapIndexedNotNull { i, id ->
            rows[id]?.item?.copy(playlistItemId = "$playlistId-$i")
        }
        return ItemsResponse(items, items.size)
    }

    /** The path used when the index does not answer. */
    override suspend fun getItems(
        userId: String, includeItemTypes: String?, excludeItemTypes: String?, genres: String?, filters: String?,
        enableUserData: Boolean, recursive: Boolean, parentId: String?, artistIds: String?, albumArtistIds: String?,
        searchTerm: String?, ids: String?, sortBy: String, sortOrder: String, limit: Int, startIndex: Int,
        fields: String, imageTypeLimit: Int, nameStartsWithOrGreater: String?
    ): ItemsResponse {
        browseCalls += includeItemTypes
        return ItemsResponse(listOf(JellyfinItem(id = "from-server", name = "Server", type = "Audio")), 1)
    }
}
