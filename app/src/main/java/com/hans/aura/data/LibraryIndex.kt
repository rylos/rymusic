package com.hans.aura.data

import androidx.sqlite.db.SimpleSQLiteQuery
import com.hans.aura.model.Artwork
import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag
import java.text.Normalizer
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * Opt-in local copy of the music library ([Prefs.libraryIndex]).
 *
 * Sits behind [MediaRepository]: every read answers in the same wire shape the
 * server would, or null, and null always means "ask the server". That covers the
 * switch being off, a first sync still running, a query shape the index does not
 * know and a database error, so no screen has a special case.
 *
 * Only visible libraries are read in, so one scope is one server + user + library
 * selection; changing any of them starts over while the server path answers.
 * All writes go through one background thread, which is also what orders a
 * session reset after the last write of the session it ends.
 */
class LibraryIndex(
    internal val dao: LibraryIndexDao,
    private val api: () -> JellyfinApi,
    private val session: () -> Session?,
    private val enabled: () -> Boolean = { Prefs.libraryIndex },
    internal val now: () -> Long = System::currentTimeMillis,
    private val writer: CoroutineDispatcher = backgroundWriter()
) {
    sealed interface Status {
        data object Idle : Status
        /** [firstSync]: nothing is served from the index yet. */
        data class Syncing(val firstSync: Boolean, val done: Int, val total: Int) : Status
        data class Ready(val tracks: Int, val refreshedAtMs: Long) : Status
        data class Failed(val ready: Boolean) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status = _status.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    /** Bumped when a sync, or switching the index off, changed what the lists show. */
    val revision = _revision.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + writer)
    internal var running: Job? = null
        private set
    private var runningKey: String? = null
    private var runningForced = false
    /** A manual refresh asked for while an ordinary one was running. */
    private var forcePending = false

    /** Bumped by every local playlist edit, so an older server read cannot undo it. */
    private val playlistEdits = ConcurrentHashMap<String, Int>()

    /** Edited playlists whose new rows have not arrived yet; the server answers for them. */
    private val dirtyPlaylists = ConcurrentHashMap.newKeySet<String>()

    /**
     * Keeps every Random browse stable while it is paged, also across syncs. Rows keep their
     * key, and a deleted one only leaves a gap: closing it would move the offsets behind it.
     */
    private val randomOrders = ConcurrentHashMap<String, List<Long>>()

    /** Bumped after every stored like, so a page read before it is not kept. */
    @Volatile
    internal var favoriteWrites = 0
        private set

    // ---- Lifecycle ------------------------------------------------------------

    /**
     * Brings the index up to date in the background; cheap to call on every resume.
     * [force] (manual refresh) ignores the interval and reads every item again.
     */
    @Synchronized
    fun refresh(force: Boolean = false) {
        if (!enabled()) return
        val session = session() ?: return
        val key = scopeKey(session)
        if (running?.isActive == true && runningKey == key) {
            if (force && !runningForced) forcePending = true
            return
        }
        running?.cancel()
        runningKey = key
        runningForced = force
        forcePending = false
        running = scope.launch {
            sync(session, key, force)
            if (forceAgain(coroutineContext[Job])) sync(session, key, force = true)
        }
    }

    /** Takes over a manual refresh that arrived during [job]; from here on a new one starts its own run. */
    @Synchronized
    private fun forceAgain(job: Job?): Boolean {
        if (job !== running) return false
        val again = forcePending
        forcePending = false
        runningForced = again
        if (!again) runningKey = null
        return again
    }

    private suspend fun sync(session: Session, key: String, force: Boolean) {
        val ready = runCatching { dao.scope(key)?.ready == true }.getOrDefault(false)
        val sync = LibraryIndexSync(this, api(), session.userId, key)
        try {
            val result = sync.run(force)
            if (result.changed) publishChange(sync.removed)
            _status.value = Status.Ready(result.tracks, result.refreshedAtMs)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // Before the first full sync the server path keeps answering; after it, the
            // last good copy does. Either way the next launch or resume tries again.
            AuraLog.w(AuraTag.INDEX, "library index sync failed", e)
            // What was stored before the failure is no change any more for the next run.
            if (ready && sync.changes > 0) publishChange(sync.removed)
            _status.value = Status.Failed(ready)
        }
    }

    /** Session end, profile switch or switch off: stops the sync and drops every row. */
    @Synchronized
    fun reset() {
        running?.cancel()
        running = null
        runningKey = null
        forcePending = false
        randomOrders.clear()
        playlistEdits.clear()
        dirtyPlaylists.clear()
        _status.value = Status.Idle
        scope.launch {
            runCatching { dao.deleteAllScopes() }
                .onFailure { AuraLog.w(AuraTag.INDEX, "library index clear failed: ${it.message}") }
        }
    }

    /**
     * The setting was turned off. Lists already shown go too: their next page comes from the
     * server, whose offsets need not match. Random ones cannot be continued there at all.
     */
    fun switchedOff() {
        reset()
        _revision.update { it + 1 }
        PagedLibrary.evictWhere { it.startsWith("lib_") }
    }

    internal fun isOn(): Boolean = enabled()

    /** True when the lists are answered locally right now. */
    suspend fun isReady(): Boolean = read { true } == true

    internal fun progress(firstSync: Boolean, done: Int, total: Int) {
        _status.value = Status.Syncing(firstSync, done, total)
    }

    internal fun isCurrent(key: String): Boolean = enabled() && session()?.let(::scopeKey) == key

    /** Random pages stay, or the list would be drawn again under the user; they only lose [removed]. */
    private fun publishChange(removed: Set<String>) {
        if (removed.isNotEmpty()) PagedLibrary.removeItems(removed)
        _revision.update { it + 1 }
        PagedLibrary.evictWhere { it.startsWith("lib_") && ":Random:" !in it }
        LibraryCache.evictWhere { key -> STALE_AFTER_SYNC.any(key::startsWith) }
    }

    private fun scopeKey(session: Session): String = listOf(
        session.serverUrl.trimEnd('/'), session.userId,
        LibraryFilter.musicParents().joinToString(",") { it ?: "*" }
    ).joinToString("|")

    // ---- Reads ----------------------------------------------------------------

    /** One page of a library tab. [letter] pins title order, as the server path does. */
    suspend fun libraryPage(
        kind: String,
        sortBy: String,
        desc: Boolean,
        likedOnly: Boolean,
        atmos: Boolean,
        letter: String?,
        startIndex: Int,
        limit: Int
    ): ItemsResponse? {
        val type = when {
            atmos -> if (kind == "Tracks") IndexKind.TRACK else IndexKind.ALBUM
            likedOnly || kind == "Tracks" -> IndexKind.TRACK
            kind == "Artists" -> IndexKind.ALBUM_ARTIST
            kind == "Albums" -> IndexKind.ALBUM
            kind == "Playlists" -> IndexKind.PLAYLIST
            else -> return null
        }
        val byLetter = letter != null && !atmos && !likedOnly
        return page(type, if (byLetter) "SortName" else sortBy, desc && !byLetter, startIndex, limit,
            favoritesFirst = type == IndexKind.PLAYLIST) {
            if (likedOnly) and("favorite = 1")
            if (atmos && type == IndexKind.TRACK) and("atmos = 1")
            if (atmos && type == IndexKind.ALBUM) {
                and("id IN (SELECT albumId FROM index_items WHERE scopeId = ? AND kind = 'Audio' AND atmos = 1)", scopeId)
            }
            if (byLetter) and("lower(sortName) >= ?", letter!!.lowercase())
        }
    }

    /** Search and genre browses; any other query shape is left to the server. */
    suspend fun browse(query: LibraryFilter.ItemsQuery): ItemsResponse? {
        val plain = LibraryFilter.ItemsQuery(
            includeItemTypes = query.includeItemTypes, genres = query.genres, searchTerm = query.searchTerm,
            sortBy = query.sortBy, sortOrder = query.sortOrder, limit = query.limit,
            startIndex = query.startIndex, fields = query.fields
        )
        if (query != plain) return null
        val kinds = query.includeItemTypes?.split(',').orEmpty()
        if (kinds.isEmpty() || kinds.any { it !in SERVED_TYPES }) return null
        val term = query.searchTerm
        if (term != null) return if (query.genres == null && query.startIndex == 0) search(term, kinds, query.limit) else null
        val genres = query.genres?.split('|')?.map(::cleanValue)?.filter { it.isNotEmpty() }.orEmpty()
        if (genres.isEmpty() || kinds.size != 1) return null
        return page(
            kinds.single(), query.sortBy, query.sortOrder.equals("Descending", true), query.startIndex, query.limit
        ) {
            and("pk IN (SELECT itemPk FROM index_genres WHERE cleanName IN (${genres.joinToString { "?" }}))",
                *genres.toTypedArray())
        }
    }

    /** Same tiers as the server's SqlSearchProvider: exact, prefix, word, anywhere. */
    private suspend fun search(term: String, kinds: List<String>, limit: Int): ItemsResponse? {
        val clean = cleanValue(term)
        if (clean.isEmpty()) return null
        return read { scope ->
            val filter = Filter(scope.id)
            filter.sql.append("scopeId = ? AND kind IN (${kinds.joinToString { "?" }}) AND (instr(cleanName, ?) > 0")
            filter.args.add(scope.id)
            filter.args.addAll(kinds)
            filter.args.add(clean)
            val sortShape = sortShape(term)
            if (sortShape.isNotEmpty()) {
                filter.sql.append(" OR instr(lower(sortName), ?) > 0")
                filter.args.add(sortShape)
            }
            filter.sql.append(")")
            filter.args.addAll(listOf(clean, clean, clean, "$clean ", limit))
            val pks = dao.selectPks(SimpleSQLiteQuery(
                "SELECT pk FROM index_items WHERE ${filter.sql} ORDER BY CASE WHEN cleanName = ? THEN 0 " +
                    "WHEN substr(cleanName, 1, length(?)) = ? THEN 1 WHEN instr(cleanName, ?) > 0 THEN 2 ELSE 3 END, " +
                    "sortName, name, pk LIMIT ?",
                filter.args.toTypedArray()
            ))
            val items = hydrate(pks)
            ItemsResponse(items = items, totalRecordCount = items.size)
        }
    }

    /** Genres carried by tracks, with the first track's cover, like [MediaRepository.rawGenres]. */
    suspend fun genres(): List<JellyfinItem>? = read { scope ->
        val genres = dao.trackGenres(scope.id)
        val art = hydrateByPk(genres.map { it.itemPk }.distinct())
        genres.sortedBy { it.name.lowercase() }.map { genre ->
            val track = art[genre.itemPk]
            val tag = track?.let { it.albumPrimaryImageTag ?: it.primaryImageTag }
            JellyfinItem(
                id = "genre:${genre.name}",
                name = genre.name,
                type = "MusicGenre",
                albumId = tag?.let { track.albumId ?: track.id },
                albumPrimaryImageTag = tag
            )
        }
    }

    /**
     * Playlist tracks in server order. Null when a row is not indexed (a track from a
     * hidden library still belongs to its playlist), so the server fills the gap.
     */
    suspend fun playlistItems(playlistId: String): List<JellyfinItem>? = read { scope ->
        val edit = playlistEdit(playlistId)
        if (playlistId in dirtyPlaylists) return@read null
        val entries = dao.entries(scope.id, playlistId).filter { it.audio }
        if (entries.isEmpty() || edit != playlistEdit(playlistId)) return@read null
        val tracks = entries.map { it.itemId }.distinct().chunked(LibraryIndexDao.MAX_ARGS)
            .flatMap { dao.loadTracks(scope.id, it) }.associate { it.item.id to it.toWire() }
        if (entries.any { it.itemId !in tracks }) return@read null
        IndexAnswer(entries.map { tracks.getValue(it.itemId).copy(playlistItemId = it.playlistItemId) })
    }

    /** Tracks a smart playlist selects now; Random is drawn anew on every call. */
    suspend fun smartTracks(rules: SmartRules): List<JellyfinItem>? = read { scope ->
        val (where, args) = rules.toSql(now())
        hydrate(dao.selectPks(SimpleSQLiteQuery(
            "SELECT pk FROM index_items WHERE scopeId = ? AND kind = 'Audio' AND ($where) " +
                "ORDER BY ${rules.sort.order} LIMIT ?",
            arrayOf(scope.id, *args.toTypedArray(), rules.limit)
        )))
    }

    /**
     * Up to four covers of different albums for the playlist's card. A random playlist
     * gets a fixed order here, or its card would change on every visit.
     */
    suspend fun smartCovers(playlist: SmartPlaylist): List<Artwork>? = read { scope ->
        val rules = playlist.rules
        val (where, args) = rules.toSql(now())
        val order = if (rules.sort == SmartSort.RANDOM) {
            "(pk * 7919 + ${playlist.id.hashCode().mod(10_007)}) % 10007, pk"
        } else rules.sort.order
        hydrate(dao.selectPks(SimpleSQLiteQuery(
            "SELECT pk FROM index_items WHERE scopeId = ? AND kind = 'Audio' AND ($where) ORDER BY $order LIMIT ?",
            arrayOf(scope.id, *args.toTypedArray(), rules.limit.coerceAtMost(100))
        ))).toTracks()
            .distinctBy { it.albumId ?: it.id }
            .mapNotNull { track -> track.albumArtwork?.takeIf { it.tag != null } }
            .distinctBy { it.tag }
            .take(4)
    }

    /** How many tracks match, before the playlist's own limit. */
    suspend fun smartMatches(rules: SmartRules): Int? = read { scope ->
        val (where, args) = rules.toSql(now())
        dao.selectCount(SimpleSQLiteQuery(
            "SELECT COUNT(*) FROM index_items WHERE scopeId = ? AND kind = 'Audio' AND ($where)",
            arrayOf(scope.id, *args.toTypedArray())
        ))
    }

    suspend fun genreNames(): List<String>? = read { scope ->
        dao.trackGenres(scope.id).map { it.name }.sortedBy(::cleanValue)
    }

    suspend fun artistNames(): List<String>? = read { scope -> dao.trackArtistNames(scope.id) }

    internal class Filter(val scopeId: Long) {
        val sql = StringBuilder()
        val args = mutableListOf<Any>()
        fun and(clause: String, vararg values: Any) {
            sql.append(" AND ").append(clause)
            args.addAll(values)
        }
    }

    private suspend fun page(
        kind: String,
        sortBy: String,
        desc: Boolean,
        startIndex: Int,
        limit: Int,
        favoritesFirst: Boolean = false,
        where: Filter.() -> Unit
    ): ItemsResponse? {
        val random = sortBy == "Random"
        val column = SORT_COLUMNS[sortBy]
        if (column == null && !random) return null
        return read { scope ->
            val filter = Filter(scope.id).apply {
                sql.append("FROM index_items WHERE scopeId = ? AND kind = ?")
                args.addAll(listOf(scope.id, kind))
                where()
            }
            val args = filter.args.toTypedArray()
            if (random) {
                val shape = "${filter.sql}${filter.args}"
                val order = randomOrders[shape]?.takeIf { startIndex > 0 }
                    ?: dao.selectPks(SimpleSQLiteQuery("SELECT pk ${filter.sql}", args)).shuffled()
                        .also { randomOrders[shape] = it }
                return@read ItemsResponse(hydrate(order.drop(startIndex).take(limit)), order.size, startIndex)
            }
            // The server ties SortName on Name in the same direction, every other field on
            // SortName ascending (OrderMapper). pk only makes paging over exact ties stable.
            val dir = if (desc) "DESC" else "ASC"
            val order = (if (favoritesFirst) "favorite DESC, " else "") +
                if (sortBy == "SortName") "sortName $dir, name $dir, pk $dir" else "$column $dir, sortName, pk"
            val pks = dao.selectPks(SimpleSQLiteQuery(
                "SELECT pk ${filter.sql} ORDER BY $order LIMIT ? OFFSET ?", arrayOf(*args, limit, startIndex)
            ))
            val total = dao.selectCount(SimpleSQLiteQuery("SELECT COUNT(*) ${filter.sql}", args))
            ItemsResponse(items = hydrate(pks), totalRecordCount = total, startIndex = startIndex)
        }
    }

    private suspend fun <T> read(block: (IndexScope) -> T?): T? {
        if (!enabled()) return null
        val key = scopeKey(session() ?: return null)
        return withContext(Dispatchers.IO) {
            try {
                dao.scope(key)?.takeIf { it.ready }?.let(block)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                AuraLog.w(AuraTag.INDEX, "library index read failed, using the server", e)
                null
            }
        }
    }

    private fun hydrateByPk(pks: List<Long>): Map<Long, JellyfinItem> =
        pks.chunked(LibraryIndexDao.MAX_ARGS).flatMap { dao.load(it) }.associate { it.item.pk to it.toWire() }

    private fun hydrate(pks: List<Long>): List<JellyfinItem> {
        val rows = hydrateByPk(pks)
        return IndexAnswer(pks.mapNotNull { rows[it] })
    }

    // ---- Local changes --------------------------------------------------------

    private suspend fun write(block: (IndexScope) -> Unit) {
        if (!enabled()) return
        val key = scopeKey(session() ?: return)
        withContext(writer) {
            try {
                dao.scope(key)?.let(block)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                AuraLog.w(AuraTag.INDEX, "library index update failed", e)
            }
        }
    }

    suspend fun setFavorite(itemId: String, favorite: Boolean) = write {
        dao.setFavorite(it.id, itemId, favorite)
        // Only the writer thread gets here.
        favoriteWrites += 1
    }

    /** The server counts a track as played when its playback starts; so does this. */
    suspend fun recordPlay(itemId: String) = write { dao.recordPlay(it.id, itemId, now()) }

    internal fun playlistEdit(playlistId: String): Int = playlistEdits[playlistId] ?: 0

    /** The rows as of [edit] are stored; after a newer edit the server keeps answering. */
    internal fun playlistStored(playlistId: String, edit: Int) = synchronized(playlistEdits) {
        if (edit == playlistEdit(playlistId)) dirtyPlaylists.remove(playlistId)
    }

    /**
     * Aura changed [playlistId]: from this call on its rows come from the server, until
     * the new state has been fetched in the background.
     */
    fun playlistChanged(playlistId: String) {
        if (!enabled()) return
        synchronized(playlistEdits) {
            dirtyPlaylists.add(playlistId)
            playlistEdits.merge(playlistId, 1, Int::plus)
        }
        refetchPlaylist(playlistId)
    }

    /** Lists a playlist Aura just created without waiting for a sync. */
    suspend fun playlistCreated(playlistId: String, name: String, trackIds: List<String>) {
        if (!enabled()) return
        playlistEdits.merge(playlistId, 1, Int::plus)
        write { scope ->
            val item = JellyfinItem(
                id = playlistId, name = name, type = IndexKind.PLAYLIST, sortName = sortShape(name),
                dateCreated = Instant.ofEpochMilli(now()).toString(), childCount = trackIds.size
            )
            dao.upsert(scope.id, listOf(item.toRecord(scope.id, IndexKind.PLAYLIST))) { _, new -> new }
        }
        refetchPlaylist(playlistId)
    }

    private fun refetchPlaylist(playlistId: String) {
        val session = session() ?: return
        val key = scopeKey(session)
        val client = api()
        // Not the sync job: an edit must land even while a long first sync is running.
        val job = scope.launch {
            try {
                LibraryIndexSync(this@LibraryIndex, client, session.userId, key).refetchPlaylist(playlistId)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                // The rows stay empty, so reads keep going to the server until the next refresh.
                AuraLog.w(AuraTag.INDEX, "playlist refetch failed id=$playlistId: ${e.message}")
            }
        }
        job.invokeOnCompletion { if (it == null) PagedLibrary.evictWhere { k -> k.startsWith("lib_playlists:") } }
    }

    companion object {
        private val SERVED_TYPES = setOf(IndexKind.TRACK, IndexKind.ALBUM, IndexKind.ARTIST, IndexKind.PLAYLIST)

        /** Lists in [LibraryCache] that repeat what the index holds. */
        private val STALE_AFTER_SYNC = listOf("lib_", "col:", "genre_albums:", "genre_tracks:", "genres:")

        private val SORT_COLUMNS = mapOf(
            "SortName" to "sortName", "Album" to "album", "AlbumArtist" to "albumArtist",
            "DateCreated" to "dateCreatedMs", "Runtime" to "runTimeTicks", "PlayCount" to "playCount"
        )

        private fun backgroundWriter(): CoroutineDispatcher = Executors.newSingleThreadExecutor { task ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            }, "aura-index").apply { isDaemon = true }
        }.asCoroutineDispatcher()

        private val MARKS = Regex("\\p{Mn}+")
        private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")
        private val DIGITS = Regex("\\d+")
        private val REMOVED = Regex("[,&\\-{}']")
        private val SPACED = Regex("[.+%]")
        /** Letters Unicode does not decompose but the server's diacritics table maps. */
        private val PLAIN_LETTERS = mapOf(
            'ø' to "o", 'ł' to "l", 'đ' to "d", 'ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ı' to "i"
        )

        private fun plain(value: String): String {
            val stripped = MARKS.replace(Normalizer.normalize(value.lowercase(java.util.Locale.ROOT), Normalizer.Form.NFD), "")
            return buildString { stripped.forEach { c -> PLAIN_LETTERS[c]?.let(::append) ?: append(c) } }
                .let { Normalizer.normalize(it, Normalizer.Form.NFC) }
        }

        /** The server's GetCleanValue: no accents, no case, punctuation as spaces. */
        fun cleanValue(value: String): String = NOT_WORD.replace(plain(value), " ").trim()

        /** The server's GetSortName with its default settings; only for terms and new playlists. */
        internal fun sortShape(value: String): String {
            var sortable = plain(value).trim()
            for (word in listOf("the", "a", "an")) {
                sortable = sortable.removePrefix("$word ").replace(" $word ", " ").removeSuffix(" $word")
            }
            sortable = SPACED.replace(REMOVED.replace(sortable, ""), " ")
            return DIGITS.replace(sortable) { it.value.padStart(10, '0') }.trim()
        }
    }
}

/** Marks a list read from the index: caching it for a day would only let it grow old. */
internal class IndexAnswer(items: List<JellyfinItem>) : ArrayList<JellyfinItem>(items)

/** Streams are kept only as far as the ATMOS badge and container label need them. */
private fun JellyfinItem.payload(): JellyfinItem = copy(
    userData = null, sortName = null, dateCreated = null, genres = null, overview = null, playlistItemId = null,
    backdropImageTags = null,
    mediaSources = mediaSources?.map { source ->
        MediaSource(
            container = source.container,
            mediaStreams = source.mediaStreams?.filter { it.codec.equals("eac3", ignoreCase = true) }
        )
    }
)

internal fun JellyfinItem.toRecord(scopeId: Long, kind: String): IndexRecord = IndexRecord(
    item = IndexItem(
        scopeId = scopeId,
        kind = kind,
        id = id,
        name = name,
        sortName = sortName ?: LibraryIndex.sortShape(name),
        cleanName = LibraryIndex.cleanValue(name),
        album = album,
        albumId = albumId,
        albumArtist = albumArtists.orEmpty().map { LibraryIndex.cleanValue(it.name) }
            .ifEmpty { listOfNotNull(albumArtist?.let(LibraryIndex::cleanValue)) }.minOrNull(),
        year = year,
        dateCreatedMs = parseServerDateMs(dateCreated),
        runTimeTicks = runTimeTicks,
        favorite = userData?.isFavorite == true,
        playCount = userData?.playCount ?: 0,
        lastPlayedMs = parseServerDateMs(userData?.lastPlayedDate),
        positionTicks = userData?.playbackPositionTicks,
        atmos = hasAtmosStream()
    ),
    json = jellyfinJson.encodeToString(payload()),
    genres = genres.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        .map { IndexGenre(0, it, LibraryIndex.cleanValue(it)) },
    artists = artistItems.orEmpty().map { it.toIndexArtist(albumArtist = false) } +
        albumArtists.orEmpty().map { it.toIndexArtist(albumArtist = true) }
)

private fun NameId.toIndexArtist(albumArtist: Boolean) =
    IndexArtist(0, id, name, LibraryIndex.cleanValue(name), albumArtist)

private fun IndexedItem.toWire(): JellyfinItem = jellyfinJson.decodeFromString<JellyfinItem>(json).copy(
    userData = UserData(
        playbackPositionTicks = item.positionTicks,
        playCount = item.playCount,
        lastPlayedDate = item.lastPlayedMs?.let { Instant.ofEpochMilli(it).toString() },
        isFavorite = item.favorite
    )
)
