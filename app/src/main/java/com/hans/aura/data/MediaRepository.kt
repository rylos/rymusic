package com.hans.aura.data

import com.hans.aura.model.Album
import com.hans.aura.model.Artist
import com.hans.aura.model.MediaItem
import com.hans.aura.model.MediaPage
import com.hans.aura.model.Playlist
import com.hans.aura.model.Track
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/**
 * Main-safe facade over the browse layer.
 *
 * Screens used to call `JellyfinApi` + [LibraryFilter] + [LibraryCache] +
 * [PagedLibrary] + [AtmosBrowse] directly, which meant every new screen had to
 * re-derive the caching/paging/filtering rules (and could forget one — the
 * "hidden library still shows albums" class of bug). ViewModels/state holders
 * now talk to this single object instead:
 *
 *  - server calls run on `Dispatchers.IO`, so callers never block the main
 *    thread on a server round-trip;
 *  - cached reads are memory-only and cheap ([cachedPage], [cachedGenres]);
 *  - browse queries still go through [LibraryFilter], so library selection and
 *    the Atmos preference keep their exact existing semantics.
 *
 * This is a facade, NOT a new cache: [LibraryCache] (24h TTL) and [PagedLibrary]
 * (session-scoped pages) remain the stores, and the key grammar is unchanged.
 */
class MediaRepository(
    private val jellyfin: JellyfinClient,
    private val sessionProvider: () -> Session? = { jellyfin.auth.session },
    /**
     * Per-playlist write gate. The container passes the single app-wide
     * instance so every caller (detail screen, add dialogs, context menus)
     * serializes against the same lock; the default keeps independent
     * constructions (tests, detached repositories) working.
     */
    private val playlistWrites: PlaylistWrites = PlaylistWrites(),
    /** Local copy of the library; null or not ready means every query goes to the server. */
    private val index: LibraryIndex? = null,
    private val smartPlaylists: SmartPlaylists? = null
) {
    private val _playlistRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    internal val playlistRevisions = _playlistRevisions.asStateFlow()

    /** Bumped when an index sync changed the library lists. */
    internal val libraryRevisions: StateFlow<Long> = index?.revision ?: MutableStateFlow(0L)

    private fun api(): JellyfinApi = jellyfin.api

    /** The index mirrors the Jellyfin library only; another backend never reads it. */
    private fun index(): LibraryIndex? = index?.takeIf { MusicSources.current?.let { it.id == "jellyfin" } ?: true }

    suspend fun removeFromPlaylist(playlistId: String, itemId: String, occurrence: Int) = withContext(Dispatchers.IO) {
        // The read and the write are one critical section: an add or a move
        // committing in between would be erased by the full-list rewrite.
        // Only Aura's writes are covered (see [PlaylistWrites]); the server
        // has no conditional update to guard against external clients.
        playlistWrites.withPlaylist(playlistId) {
            // Everything up to `write` is a read or a local check. If any of it
            // fails, no request that can change the server was sent, so the
            // visible list is still valid: classify it FAILED explicitly
            // instead of letting the UI guess from the exception type.
            val write: suspend () -> retrofit2.Response<Unit> = try {
                require(itemId.isNotBlank()) { "Missing playlist item id" }
                require(occurrence >= 0) { "Invalid playlist occurrence" }
                val items = api().getPlaylistItems(playlistId, checkNotNull(userId()) { "Not signed in" }).items
                checkShownOrder(playlistId, items)
                val matches = items.indices.filter { items[it].id == itemId }
                val index = matches.getOrNull(occurrence) ?: throw PlaylistEditRefused(
                    PlaylistEditRefused.Reason.ENTRY_GONE, "Playlist entry no longer exists"
                )
                if (matches.size == 1) {
                    val entryId = checkNotNull(items[index].playlistItemId?.takeIf { it.isNotBlank() }) {
                        "Missing playlist entry id"
                    }
                    suspend { api().removeFromPlaylist(playlistId, entryId) }
                } else {
                    if (api().getPlaylist(playlistId).itemIds.size > items.size) {
                        throw PlaylistEditRefused(
                            PlaylistEditRefused.Reason.HIDDEN_TRACKS,
                            "This playlist has tracks you can't see, so one copy can't be removed safely"
                        )
                    }
                    val ids = items.filterIndexed { i, _ -> i != index }.map { it.id }
                    suspend { api().updatePlaylist(playlistId, PlaylistItemsUpdate(ids = ids)) }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: PlaylistEditException) {
                throw e
            } catch (t: Throwable) {
                throw PlaylistEditException(PlaylistEditOutcome.FAILED, t)
            }
            // Once the write is attempted the outcome is no longer knowable
            // from an exception: a lost response may hide a committed edit.
            // Evict before rethrowing so the next read reconciles with the
            // server instead of serving the pre-edit list.
            val response = try {
                write()
            } catch (c: CancellationException) {
                evictPlaylistLists(playlistId)
                throw c
            } catch (t: Throwable) {
                evictPlaylistLists(playlistId)
                throw PlaylistEditException(PlaylistEditOutcome.UNKNOWN, t)
            }
            evictPlaylistLists(playlistId)
            if (!response.isSuccessful) {
                // A 4xx did not commit; a 5xx may have.
                val outcome = if (response.code() in 400..499) {
                    PlaylistEditOutcome.FAILED
                } else {
                    PlaylistEditOutcome.UNKNOWN
                }
                throw PlaylistEditException(outcome, HttpException(response))
            }
        }
    }

    /**
     * Row orders the index answered with. They can be older than the server's, and an edit
     * names its row by position: [checkShownOrder] keeps it from hitting another one.
     */
    private val indexedOrders = ConcurrentHashMap<String, List<String>>()

    /** Call inside the write gate with a fresh server read; a refused edit makes the screen read again. */
    private fun checkShownOrder(playlistId: String, items: List<JellyfinItem>) {
        val shown = indexedOrders[playlistId] ?: return
        if (shown == items.filter { it.type == "Audio" }.map { it.id }) return
        evictPlaylistLists(playlistId)
        // UNKNOWN although nothing was written: it is the outcome that reloads the list.
        throw PlaylistEditException(
            PlaylistEditOutcome.UNKNOWN, IllegalStateException("The playlist was changed elsewhere")
        )
    }

    private fun evictPlaylistLists(playlistId: String) {
        indexedOrders.remove(playlistId)
        LibraryCache.evict("col:$playlistId")
        LibraryCache.clearDiskLists()
        index()?.playlistChanged(playlistId)
    }

    private fun userId(): String? = sessionProvider()?.userId

    // ---- Browse ------------------------------------------------------------

    internal suspend fun rawRecentlyPlayed(limit: Int = 20): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext emptyList()
        if (limit <= 0) return@withContext emptyList()
        LibraryFilter.queryItems(api(), uid, LibraryFilter.ItemsQuery(
            includeItemTypes = "Audio", filters = "IsPlayed",
            sortBy = "DatePlayed", sortOrder = "Descending", limit = limit
        )).items
    }

    internal suspend fun rawRecentArtists(limit: Int = 20): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext emptyList()
        if (limit <= 0) return@withContext emptyList()
        val ids = rawRecentlyPlayed(maxOf(100, limit)).asSequence().flatMap { track ->
            track.artistItems.orEmpty().filter { it.id.isNotBlank() }
                .ifEmpty { track.albumArtists.orEmpty().filter { it.id.isNotBlank() } }
                .asSequence()
        }.map { it.id }.distinct().take(limit).toList()
        if (ids.isEmpty()) return@withContext emptyList()

        val artists = LibraryFilter.queryItems(api(), uid, LibraryFilter.ItemsQuery(
            includeItemTypes = "MusicArtist", ids = ids.joinToString(","), limit = limit
        )).items.associateBy { it.id }
        ids.mapNotNull { artists[it] }
    }

    /**
     * Last cached copy of [prefix] (null when absent or past the 24h TTL).
     *
     * [LibraryCache] / [PagedLibrary] append the library-selection suffix
     * themselves, so callers pass the plain, stable key ("home_recent:…").
     */
    internal suspend fun rawCached(prefix: String): List<JellyfinItem>? = LibraryCache.get(prefix)

    /** Stores a browse result under [prefix] (TTL + selection scoped). */
    internal fun rawCache(prefix: String, items: List<JellyfinItem>) {
        if (items !is IndexAnswer) LibraryCache.put(prefix, items)
    }

    /** Smart playlists exist only here: their ids must never reach the server. */
    private suspend fun smartTracks(id: String): List<JellyfinItem> {
        val playlist = smartPlaylists?.find(id) ?: throw SmartPlaylistUnavailableException("Smart playlist not found")
        return index()?.smartTracks(playlist.rules)
            ?: throw SmartPlaylistUnavailableException("The library index is not ready")
    }

    /**
     * Runs a browse query through [LibraryFilter] (hidden libraries excluded)
     * and caches it under [cachePrefix] when one is given.
     */
    internal suspend fun rawBrowse(
        query: LibraryFilter.ItemsQuery,
        cachePrefix: String? = null
    ): ItemsResponse = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.browse(query, cachePrefix) }
        val uid = userId() ?: return@withContext ItemsResponse()
        if (query.parentId != null && SmartPlaylists.isSmart(query.parentId)) {
            return@withContext smartTracks(query.parentId).let { ItemsResponse(it, it.size) }
        }
        val result = index()?.browse(query) ?: LibraryFilter.queryItems(api(), uid, query)
        if (cachePrefix != null && result.items.isNotEmpty()) {
            rawCache(cachePrefix, result.items)
        }
        result
    }

    /** Paged list store: accumulated page for a screen key, or null. */
    internal fun rawCachedPage(key: String): PagedLibrary.Page? = PagedLibrary.get(key)

    internal fun rawStorePage(key: String, items: List<JellyfinItem>, total: Int, requiresRefresh: Boolean = false) {
        PagedLibrary.put(key, items, total, requiresRefresh)
    }

    suspend fun createPlaylist(userId: String, name: String, trackIds: List<String>): Playlist {
        val created = withContext(Dispatchers.IO) {
            api().createPlaylist(
                name = name,
                ids = trackIds.joinToString(","),
                userId = userId,
                body = PlaylistRequest(name = name, ids = trackIds, userId = userId)
            )
        }
        if (userId == userId()) index()?.playlistCreated(created.id, name, trackIds)
        // Serialize invalidation with LibraryViewModel's page writes on Main.
        withContext(Dispatchers.Main.immediate) {
            LibraryCache.evict("home_playlists:$userId")
            val prefix = LibraryCache.tabKeyPrefix("Playlists", userId)
            LibraryCache.evictWhere { it.startsWith(prefix) }
            PagedLibrary.evictWhere { it.startsWith(prefix) }
            LibraryCache.clearDiskLists()
            _playlistRevisions.update { it + (userId to ((it[userId] ?: 0L) + 1)) }
        }
        return created.toDomainItem() as? Playlist
            ?: Playlist(id = created.id, name = created.name)
    }

    /** Item detail (never filtered: detail screens must open for any id). */
    internal suspend fun rawItem(itemId: String): JellyfinItem? = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.item(itemId) }
        val uid = userId() ?: return@withContext null
        if (SmartPlaylists.isSmart(itemId)) {
            return@withContext smartPlaylists?.find(itemId)?.let { JellyfinItem(id = it.id, name = it.name, type = "Playlist") }
        }
        runCatching { api().getItem(itemId = itemId, userId = uid) }.getOrNull()
    }

    // ---- Artist ------------------------------------------------------------

    /** Albums by an album artist, both FLAC and Atmos copies (no dedupe). */
    internal suspend fun rawArtistAlbums(artistId: String, limit: Int = 100): List<JellyfinItem> =
        withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.artistAlbums(artistId, limit) }
            val uid = userId() ?: return@withContext emptyList()
            runCatching {
                LibraryFilter.queryItems(
                    api(), uid,
                    LibraryFilter.ItemsQuery(
                        includeItemTypes = "MusicAlbum",
                        albumArtistIds = artistId,
                        recursive = true,
                        sortBy = "ProductionYear",
                        sortOrder = "Descending",
                        limit = limit
                    )
                ).items
            }.getOrDefault(emptyList())
        }

    /** Most-played tracks of an album artist. */
    internal suspend fun rawArtistTopTracks(artistId: String, limit: Int = 10): List<JellyfinItem> =
        withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.artistTopTracks(artistId, limit) }
            val uid = userId() ?: return@withContext emptyList()
            runCatching {
                LibraryFilter.queryItems(
                    api(), uid,
                    LibraryFilter.ItemsQuery(
                        includeItemTypes = "Audio",
                        albumArtistIds = artistId,
                        recursive = true,
                        sortBy = "PlayCount",
                        sortOrder = "Descending",
                        limit = limit
                    )
                ).items
            }.getOrDefault(emptyList())
        }

    internal suspend fun rawSimilarArtists(artistId: String, limit: Int = 20): List<JellyfinItem> =
        withContext(Dispatchers.IO) {
            val uid = userId() ?: return@withContext emptyList()
            runCatching { api().getSimilarArtists(artistId, uid, limit = limit).items }
                .getOrDefault(emptyList())
        }

    // ---- Search / genres ---------------------------------------------------

    /** One query across tracks, albums, artists and playlists (split by caller). */
    internal suspend fun rawSearch(term: String, limit: Int = 60): ItemsResponse = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.search(term, limit) }
        val uid = userId() ?: return@withContext ItemsResponse()
        val query = LibraryFilter.ItemsQuery(
            includeItemTypes = "Audio,MusicAlbum,MusicArtist,Playlist",
            recursive = true,
            searchTerm = term,
            sortBy = "SortName",
            sortOrder = "Ascending",
            limit = limit
        )
        index()?.browse(query) ?: runCatching { LibraryFilter.queryItems(api(), uid, query) }
            .getOrDefault(ItemsResponse())
    }

    /**
     * Genres actually carried by tracks — never the server's MusicGenre table
     * (it keeps every genre ever seen and most entries match nothing).
     * Cached under "genres:<userId>".
     */
    internal suspend fun rawGenres(): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext emptyList()
        index()?.genres()?.let { return@withContext it }
        LibraryCache.get("genres:$uid")?.let { return@withContext it }

        val genreArt = LinkedHashMap<String, Pair<String?, String?>>()
        var start = 0
        var total = Int.MAX_VALUE
        var pages = 0
        while (start < total && pages < 12) {
            val result = runCatching {
                LibraryFilter.queryItems(
                    api(), uid,
                    LibraryFilter.ItemsQuery(
                        includeItemTypes = "Audio",
                        recursive = true,
                        sortBy = "SortName",
                        sortOrder = "Ascending",
                        limit = 500,
                        startIndex = start,
                        fields = "Genres"
                    )
                )
            }.getOrNull() ?: break
            result.items.forEach { item ->
                val artPair = (item.albumId ?: item.id) to (item.albumPrimaryImageTag ?: item.primaryImageTag)
                item.genres.orEmpty().forEach { g ->
                    val clean = g.trim()
                    if (clean.isNotBlank() && !genreArt.containsKey(clean)) {
                        genreArt[clean] = if (artPair.second != null) artPair else (null to null)
                    }
                }
            }
            if (result.items.isEmpty()) break
            total = result.totalRecordCount
            start += result.items.size
            pages++
        }
        val items = genreArt.entries.sortedBy { it.key.lowercase() }.map { (name, art) ->
            JellyfinItem(
                id = "genre:$name",
                name = name,
                type = "MusicGenre",
                albumId = art.first,
                albumPrimaryImageTag = art.second
            )
        }
        LibraryCache.put("genres:$uid", items)
        com.hans.aura.util.AuraLog.i(
            com.hans.aura.util.AuraTag.GENRES,
            "scanned=$start distinct=${items.size} pages=$pages"
        )
        items
    }

    // ---- Atmos -------------------------------------------------------------

    internal suspend fun rawAtmosAlbums(
        sortBy: String = "SortName",
        desc: Boolean = false,
        favoritesOnly: Boolean = false,
        startIndex: Int = 0,
        limit: Int = 60
    ): ItemsResponse = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.atmosAlbums(sortBy, desc, favoritesOnly, startIndex, limit) }
        val uid = userId() ?: return@withContext ItemsResponse()
        AtmosBrowse.albums(api(), uid, sortBy, desc, favoritesOnly, startIndex, limit)
    }

    internal suspend fun rawAtmosTracks(
        sortBy: String = "SortName",
        desc: Boolean = false,
        favoritesOnly: Boolean = false,
        startIndex: Int = 0,
        limit: Int = 60
    ): ItemsResponse = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.atmosTracks(sortBy, desc, favoritesOnly, startIndex, limit) }
        val uid = userId() ?: return@withContext ItemsResponse()
        AtmosBrowse.tracks(api(), uid, sortBy, desc, favoritesOnly, startIndex, limit)
    }

    /** Album ids carrying an E-AC-3 JOC track (one scan per session). */
    suspend fun atmosAlbumIds(): Set<String> = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.atmosAlbumIds() }
        val uid = userId() ?: return@withContext emptySet()
        AtmosCatalog.albumIds(api(), uid)
    }

    suspend fun atmosCatalog(): AtmosCatalog.Catalog = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.atmosCatalog() }
        val uid = userId() ?: return@withContext AtmosCatalog.Catalog()
        runCatching { AtmosCatalog.catalog(api(), uid) }.getOrDefault(AtmosCatalog.Catalog())
    }


    // ---- Domain-facing browse -------------------------------------------------

    suspend fun recentlyPlayed(limit: Int = 20): List<MediaItem> = rawRecentlyPlayed(limit).toDomainItems()

    suspend fun recentArtists(limit: Int = 20): List<Artist> = rawRecentArtists(limit).toArtists()

    suspend fun cached(prefix: String): List<MediaItem>? = rawCached(prefix)?.toDomainItems()

    suspend fun browse(
        query: LibraryFilter.ItemsQuery,
        cachePrefix: String? = null
    ): MediaPage<MediaItem> = rawBrowse(query, cachePrefix).toDomainPage()

    fun cachedPage(key: String): MediaPage<MediaItem>? = rawCachedPage(key)?.let {
        MediaPage(items = it.items.toDomainItems(), total = it.total)
    }

    fun cachedPageRequiresRefresh(key: String): Boolean = rawCachedPage(key)?.requiresRefresh == true

    fun hasCachedPage(key: String): Boolean = rawCachedPage(key) != null

    suspend fun cachedLibraryPage(key: String, sortBy: String): MediaPage<MediaItem>? {
        cachedPage(key)?.let { return it }
        // Younger than any saved page, and as quick to read.
        if (index()?.isReady() == true) return null
        val cached = rawCached(key)
        if (cached.isNullOrEmpty()) return null
        val items = if (sortBy == "Random") cached.distinctBy { it.id } else cached
        rawStorePage(key, items, Int.MAX_VALUE, requiresRefresh = true)
        return MediaPage(items = items.toDomainItems(), total = Int.MAX_VALUE)
    }

    suspend fun libraryPage(
        key: String,
        kind: String,
        sortBy: String,
        desc: Boolean,
        likedOnly: Boolean,
        atmos: Boolean,
        letter: String?,
        startIndex: Int,
        limit: Int,
        replace: Boolean,
        valid: () -> Boolean = { true }
    ): MediaPage<MediaItem> = withContext(Dispatchers.IO) {
        val order = if (desc) "Descending" else "Ascending"
        val index = index()
        val revision = index?.revision?.value
        val favoriteWrites = index?.favoriteWrites
        var indexed = false
        // A like stored during the read, or the index being switched off, evicted this list
        // before it was put there.
        fun dropIfOutdated() {
            if (indexed && (favoriteWrites != index?.favoriteWrites || index?.isOn() == false)) PagedLibrary.evictWhere { it.startsWith(key) }
        }
        suspend fun fetchPage(offset: Int): ItemsResponse = index
            ?.libraryPage(kind, sortBy, desc, likedOnly, atmos, letter, offset, limit)
            .also { indexed = it != null } ?: when {
            atmos -> if (kind == "Tracks") {
                rawAtmosTracks(sortBy, desc, likedOnly, offset, limit)
            } else {
                rawAtmosAlbums(sortBy, desc, likedOnly, offset, limit)
            }
            likedOnly -> rawBrowseLiked(sortBy, order, offset, limit)
            letter != null -> rawLetterPage(kind, letter, offset, limit)
            kind == "Artists" -> MusicSources.current?.takeIf { it.id != "jellyfin" }
                ?.artists(sortBy, order, limit, offset)
                ?: rawArtists(sortBy, order, limit, offset)
            kind == "Albums" -> rawBrowse(LibraryFilter.ItemsQuery(
                includeItemTypes = "MusicAlbum", recursive = true,
                sortBy = sortBy, sortOrder = order, limit = limit, startIndex = offset
            ))
            kind == "Tracks" -> rawBrowse(LibraryFilter.ItemsQuery(
                includeItemTypes = "Audio", recursive = true,
                sortBy = sortBy, sortOrder = order, limit = limit, startIndex = offset
            ))
            // Favorites first, each group in the chosen order.
            kind == "Playlists" -> rawBrowse(LibraryFilter.ItemsQuery(
                includeItemTypes = "Playlist", recursive = true,
                sortBy = if (sortBy == "Random") sortBy else "IsFavoriteOrLiked,$sortBy",
                sortOrder = if (sortBy == "Random") order else "Descending,$order",
                limit = limit, startIndex = offset
            ))
            else -> throw IllegalArgumentException("Unknown kind $kind")
        }
        if (sortBy == "Random") {
            val previous = if (replace) null else rawCachedPage(key)
            val merged = previous?.items.orEmpty().toMutableList()
            val seen = merged.mapTo(HashSet()) { it.id }
            var nextStartIndex = previous?.nextStartIndex ?: startIndex
            var remaining: Int
            do {
                val result = fetchPage(nextStartIndex)
                if (!valid()) throw CancellationException("stale library page")
                nextStartIndex += result.items.size
                remaining = if (result.items.isEmpty()) 0
                    else (result.totalRecordCount - nextStartIndex).coerceAtLeast(0)
                val added = result.items.filter { seen.add(it.id) }
                merged.addAll(added)
                // The screen asks again on list growth, so skip pages that add no visible rows.
            } while (remaining > 0 && added.none { it.toDomainItem() != null })
            val items = merged.toDomainItems()
            val total = items.size + remaining
            PagedLibrary.put(key, merged, total, nextStartIndex = nextStartIndex)
            dropIfOutdated()
            if (!indexed) rawCache(key, merged.take(60))
            return@withContext MediaPage(items = items, total = total)
        }
        val result = fetchPage(startIndex)
        if (!valid()) throw CancellationException("stale library page")
        val previous = if (replace) emptyList() else rawCachedPage(key)?.items.orEmpty()
        val merged = if (replace) result.items else previous + result.items
        val total = if (letter != null && !indexed) {
            if (result.items.size < 60) startIndex + result.items.size else Int.MAX_VALUE
        } else {
            result.totalRecordCount
        }
        // A sync that landed during the read makes this page old already.
        rawStorePage(key, merged, total, requiresRefresh = indexed && revision != index?.revision?.value)
        dropIfOutdated()
        if (!indexed) rawCache(key, merged.take(60))
        MediaPage(items = merged.toDomainItems(), total = total)
    }

    internal suspend fun rawBrowseLiked(
        sortBy: String,
        sortOrder: String,
        startIndex: Int,
        limit: Int
    ): ItemsResponse {
        val uid = userId() ?: return ItemsResponse()
        return Favorites.browseLiked(api(), uid, sortBy, sortOrder, startIndex, limit)
    }

    internal suspend fun rawLetterPage(
        kind: String,
        letter: String,
        startIndex: Int,
        limit: Int
    ): ItemsResponse {
        val uid = userId() ?: return ItemsResponse()
        return if (kind == "Artists") {
            LibraryFilter.queryAlbumArtists(
                api(), uid, limit = limit, startIndex = startIndex, nameStartsWithOrGreater = letter
            )
        } else {
            rawBrowse(LibraryFilter.ItemsQuery(
                includeItemTypes = "MusicAlbum",
                limit = limit,
                startIndex = startIndex,
                nameStartsWithOrGreater = letter
            ))
        }
    }

    internal suspend fun rawArtists(
        sortBy: String,
        sortOrder: String,
        limit: Int,
        startIndex: Int
    ): ItemsResponse = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext ItemsResponse()
        LibraryFilter.queryAlbumArtists(api(), uid, sortBy, sortOrder, limit, startIndex)
    }

    suspend fun artists(
        sortBy: String = "SortName",
        sortOrder: String = "Ascending",
        limit: Int = 100,
        startIndex: Int = 0
    ): MediaPage<Artist> = withContext(Dispatchers.IO) {
        val raw = MusicSources.current?.takeIf { it.id != "jellyfin" }?.artists(sortBy, sortOrder, limit, startIndex)
            ?: rawArtists(sortBy, sortOrder, limit, startIndex)
        raw.toDomainPage().typed()
    }

    suspend fun item(itemId: String): MediaItem? = rawItem(itemId)?.toDomainItem()

    suspend fun artistAlbums(artistId: String, limit: Int = 100): List<Album> =
        rawArtistAlbums(artistId, limit).toAlbums()

    suspend fun artistTopTracks(artistId: String, limit: Int = 10): List<Track> =
        rawArtistTopTracks(artistId, limit).toTracks()

    suspend fun similarArtists(artistId: String, limit: Int = 20): List<Artist> =
        rawSimilarArtists(artistId, limit).toArtists()

    suspend fun search(term: String, limit: Int = 60): MediaPage<MediaItem> =
        rawSearch(term, limit).toDomainPage()

    suspend fun genres(): List<com.hans.aura.model.Genre> = rawGenres().toGenres()

    suspend fun atmosAlbums(
        sortBy: String = "SortName",
        desc: Boolean = false,
        favoritesOnly: Boolean = false,
        startIndex: Int = 0,
        limit: Int = 60
    ): MediaPage<Album> = rawAtmosAlbums(sortBy, desc, favoritesOnly, startIndex, limit).toDomainPage().typed()

    suspend fun atmosTracks(
        sortBy: String = "SortName",
        desc: Boolean = false,
        favoritesOnly: Boolean = false,
        startIndex: Int = 0,
        limit: Int = 60
    ): MediaPage<Track> = rawAtmosTracks(sortBy, desc, favoritesOnly, startIndex, limit).toDomainPage().typed()

    suspend fun browseLiked(
        sortBy: String = "SortName",
        sortOrder: String = "Ascending",
        startIndex: Int = 0,
        limit: Int = 60
    ): MediaPage<Track> = rawBrowseLiked(sortBy, sortOrder, startIndex, limit).toDomainPage().typed()

    internal suspend fun rawPlaylistItems(playlistId: String): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = checkNotNull(userId()) { "Not signed in" }
        if (SmartPlaylists.isSmart(playlistId)) return@withContext smartTracks(playlistId)
        index()?.playlistItems(playlistId)?.also { rows -> indexedOrders[playlistId] = rows.map { it.id } }
            ?: api().getPlaylistItems(playlistId, uid).items.also { indexedOrders.remove(playlistId) }
    }

    suspend fun playlistItems(playlistId: String): List<Track> = rawPlaylistItems(playlistId).toTracks()

    suspend fun addToPlaylist(playlistId: String, trackIds: List<String>) = withContext(Dispatchers.IO) {
        val uid = checkNotNull(userId()) { "Not signed in" }
        // Queued behind a duplicate removal's read-modify-write so the rewrite
        // cannot erase this add.
        playlistWrites.withPlaylist(playlistId) {
            val resp = api().addToPlaylist(playlistId, trackIds.joinToString(","), uid)
            if (!resp.isSuccessful) throw HttpException(resp)
            LibraryCache.evict("col:$playlistId")
            LibraryCache.evict("home_playlists:$uid")
            LibraryCache.evictWhere { it.startsWith("home_pinned:$uid:") }
            LibraryCache.clearDiskLists()
            index()?.playlistChanged(playlistId)
        }
    }

    /**
     * Moves [itemId] to [visibleIndex] in the playlist as the screen shows it
     * (Audio rows only).
     *
     * The destination is resolved against a fresh server read *inside* the
     * playlist write gate, not against the screen's list or the cache: a
     * duplicate removal queued before this call rewrites the whole playlist
     * and would otherwise leave the visible row pointing at a stale absolute
     * index. Jellyfin has no conditional move, so an external client can still
     * change the list between this read and the move; Aura's own writes are
     * serialized by [PlaylistWrites].
     *
     * @throws IllegalStateException when no Audio row exists at [visibleIndex]
     * (the playlist changed while the menu was open).
     * @throws HttpException when the server rejects the move.
     */
    suspend fun movePlaylistItemToVisibleIndex(
        playlistId: String,
        itemId: String,
        visibleIndex: Int
    ) = withContext(Dispatchers.IO) {
        playlistWrites.withPlaylist(playlistId) {
            require(itemId.isNotBlank()) { "Missing playlist item id" }
            require(visibleIndex >= 0) { "Invalid playlist row" }
            val items = api().getPlaylistItems(playlistId, checkNotNull(userId()) { "Not signed in" }).items
            checkShownOrder(playlistId, items)
            val serverIndex = checkNotNull(
                items.withIndex().filter { it.value.type == "Audio" }.getOrNull(visibleIndex)
            ) { "Playlist row no longer exists" }.index
            // Evict on every outcome: a 5xx or a lost response may hide a
            // committed move, and a 4xx cannot have changed the order.
            val response = try {
                api().movePlaylistItem(playlistId, itemId, serverIndex)
            } catch (t: Throwable) {
                evictPlaylistLists(playlistId)
                throw t
            }
            evictPlaylistLists(playlistId)
            if (!response.isSuccessful) throw HttpException(response)
        }
    }

    suspend fun toggleFavorite(item: MediaItem): Boolean? = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext null
        suspend fun store(favorite: Boolean) {
            if (uid == userId()) index()?.setFavorite(item.id, favorite)
        }
        Favorites.toggle(api(), uid, item, ::store).also {
            // A sync may have stored the optimistic value meanwhile.
            if (it == null) store(Favorites.isFavorite(item))
        }
    }

    suspend fun preferredLyrics(itemId: String): List<LyricLine> = withContext(Dispatchers.IO) {
        LyricsStore.fetchPreferred(api(), itemId)
    }

    internal suspend fun rawInstantMix(itemId: String, limit: Int): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext emptyList()
        api().instantMix(itemId, userId = uid, limit = limit).items
    }

    internal suspend fun rawArtistInstantMix(artistId: String, limit: Int): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext emptyList()
        api().artistInstantMix(artistId, userId = uid, limit = limit).items
    }

    internal suspend fun rawGenreInstantMix(name: String, limit: Int): List<JellyfinItem> = withContext(Dispatchers.IO) {
        val uid = userId() ?: return@withContext emptyList()
        api().genreInstantMix(name, userId = uid, limit = limit).items
    }

    private fun List<JellyfinItem>.mixTracks(): List<Track> =
        filter { it.type.isEmpty() || it.type == "Audio" }
            .map { if (it.type.isEmpty()) it.copy(type = "Audio") else it }
            .toTracks()

    suspend fun trackMix(track: Track, limit: Int): List<Track> = rawInstantMix(track.id, limit).mixTracks()

    suspend fun albumMix(album: Album, limit: Int): List<Track> = rawInstantMix(album.id, limit).mixTracks()

    suspend fun artistMix(artist: Artist, limit: Int): List<Track> = rawArtistInstantMix(artist.id, limit).mixTracks()

    suspend fun genreMix(name: String, limit: Int): List<Track> = rawGenreInstantMix(name, limit).mixTracks()

    // ---- Libraries / refresh ----------------------------------------------

    /** Re-reads /UserViews and remembers the list (Settings > Libraries). */
    suspend fun refreshLibraryList(): List<LibraryRef> = withContext(Dispatchers.IO) {
        MusicSources.current?.takeIf { it.id != "jellyfin" }?.let { return@withContext it.refreshLibraryList() }
        val uid = userId() ?: return@withContext emptyList()
        LibraryFilter.refreshLibraryList(api(), uid)
    }

    fun knownLibraries(): List<LibraryRef> = Prefs.knownLibraries

    /** Manual refresh: drops every cached list and stamps the refresh time. */
    suspend fun refreshAll() = withContext(Dispatchers.IO) {
        LibraryFilter.clearCaches()
        AtmosBrowse.clear()
        LibraryCache.markManualRefresh()
        index()?.refresh(force = true)
    }

    /** Library selection changed: the selection-scoped caches must go. */
    fun clearCaches() = LibraryFilter.clearCaches()
}
