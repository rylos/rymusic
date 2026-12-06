package com.hans.aura.data

import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import retrofit2.HttpException
import retrofit2.Response

/**
 * One background run that brings a [LibraryIndex] scope up to date.
 *
 * What the Jellyfin 12.4 API offers decides the shape:
 *  - `minDateLastSaved` returns new and edited items, playlist edits included;
 *  - nothing reports favourites and plays of other clients by date, so the liked
 *    ids and the most recent plays are read on every run;
 *  - nothing reports deletions, so a total that moved without explanation starts
 *    an id reconciliation;
 *  - `/Artists/AlbumArtists` has no date filter, so it is listed again whenever
 *    the music changed.
 * A full pass every [FULL_PASS_MS] corrects what none of these can see (a play
 * count reset or a replaced cover).
 *
 * Nothing is ever deleted on the strength of an incomplete listing. Any failed page
 * aborts the run before the comparison. An item deleted on the server between two
 * pages moves a live one across the page boundary, where no page returns it; so a
 * total that moves while listing, or a missing id the server still knows, means the
 * ids are listed again.
 */
internal class LibraryIndexSync(
    private val index: LibraryIndex,
    private val api: JellyfinApi,
    private val userId: String,
    private val key: String
) {
    class Result(val changed: Boolean, val tracks: Int, val refreshedAtMs: Long)

    /** [complete] is false when the total moved between pages, so rows may have been skipped. */
    private class Listing(val total: Int, val complete: Boolean)

    /** Playlists are no library content: never filtered by the library selection. */
    private class Source(val parentId: String?, val types: String)

    private val dao = index.dao
    private val startedAtMs = index.now()
    private val sources = LibraryFilter.musicParents().map { Source(it, MUSIC) } + Source(null, IndexKind.PLAYLIST)
    private var scopeId = 0L
    var changes = 0
        private set
    /** Ids this run deleted, also when it failed later on. */
    val removed = HashSet<String>()
    private var serverStartMs: Long? = null
    private val favoritesAtStart = Favorites.mark()
    /** Edits may sit in rows a listing skipped; the next refresh asks for the same period again. */
    private var missedEdits = false
    /** Left out by a complete listing although the server answers for the id. */
    private val absent = HashSet<String>()

    suspend fun run(force: Boolean): Result {
        val scope = dao.scope(key) ?: run {
            dao.deleteOtherScopes(key)
            IndexScope(key = key).let { it.copy(id = dao.insertScope(it)) }
        }
        scopeId = scope.id
        val age = startedAtMs - scope.refreshedAtMs
        if (scope.ready && !force && age in 0 until MIN_INTERVAL_MS) return Result(false, trackCount(), scope.refreshedAtMs)

        val full = force || !scope.ready || startedAtMs - scope.fullPassAtMs !in 0 until FULL_PASS_MS
        val drift = if (full) fullPass(scope.ready) else delta(scope)
        val finished = scope.copy(
            ready = true,
            // Without a Date header the device clock has to do, with a day of slack for its error.
            watermarkMs = if (missedEdits) scope.watermarkMs else serverStartMs ?: (startedAtMs - DAY_MS),
            refreshedAtMs = startedAtMs,
            fullPassAtMs = if (full) startedAtMs else scope.fullPassAtMs,
            itemDrift = drift
        )
        checkCurrent()
        if (dao.updateScope(finished) == 0) throw CancellationException("index scope was cleared")
        AuraLog.i(AuraTag.INDEX, "library index ${if (full) "full" else "delta"} sync done, changes=$changes")
        return Result(changes > 0 || !scope.ready, trackCount(), startedAtMs)
    }

    private fun trackCount() = dao.countKinds(scopeId, listOf(IndexKind.TRACK))

    // ---- Full pass ------------------------------------------------------------

    private suspend fun fullPass(wasReady: Boolean): Int {
        val before = playlistEdits()
        val seen = HashSet<String>()
        var serverTotal = 0
        var complete = true
        for (source in sources) {
            var done = 0
            val listing = listAll(source, FIELDS) { items, total ->
                save(items)
                items.mapTo(seen) { it.id }
                done += items.size
                if (source.types == MUSIC) index.progress(firstSync = !wasReady, done = done, total = total)
            }
            serverTotal += listing.total
            complete = complete && listing.complete
        }
        val drift = if (complete && removeMissing(seen, before)) {
            serverTotal - dao.countKinds(scopeId, ITEM_KINDS)
        } else {
            missedEdits = true
            reconcile(mutableSetOf())
        }
        albumArtists()
        dao.keys(scopeId, listOf(IndexKind.PLAYLIST)).forEach { playlistEntries(it.id) }
        return drift
    }

    // ---- Refresh --------------------------------------------------------------

    private suspend fun delta(scope: IndexScope): Int {
        val since = scope.watermarkMs - OVERLAP_MS
        val sinceDate = Instant.ofEpochMilli(since).toString()
        var musicChanged = false
        val playlists = LinkedHashSet<String>()
        for (source in sources) {
            val listing = listAll(source, FIELDS, minDateLastSaved = sinceDate) { items, _ ->
                val changed = save(items)
                if (source.types == MUSIC) musicChanged = musicChanged || changed > 0
                items.filter { it.type == IndexKind.PLAYLIST }.mapTo(playlists) { it.id }
            }
            if (!listing.complete) missedEdits = true
        }
        recentPlays(since)
        favorites()

        var serverTotal = 0
        for (source in sources) serverTotal += page(source, limit = 1).totalRecordCount
        var drift = serverTotal - dao.countKinds(scopeId, ITEM_KINDS)
        if (drift != scope.itemDrift) {
            drift = reconcile(playlists)
            musicChanged = true
        }
        if (musicChanged) albumArtists()
        dao.playlistsWithoutEntries(scopeId).mapTo(playlists) { it.id }
        playlists.forEach { playlistEntries(it) }
        return drift
    }

    /**
     * Compares ids both ways: drops what the server no longer lists, fetches what is missing
     * here. While the library keeps changing nothing is dropped, and the next refresh compares again.
     */
    private suspend fun reconcile(playlists: MutableSet<String>): Int {
        repeat(LISTING_ATTEMPTS) { attempt ->
            AuraLog.i(AuraTag.INDEX, "library index reconciling ids, attempt=${attempt + 1}")
            val before = playlistEdits()
            val seen = HashSet<String>()
            var serverTotal = 0
            var complete = true
            for (source in sources) {
                val listing = listAll(source, fields = null, userData = false) { items, _ -> items.mapTo(seen) { it.id } }
                serverTotal += listing.total
                complete = complete && listing.complete
            }
            val known = dao.keys(scopeId, ITEM_KINDS).mapTo(HashSet()) { it.id }
            for (ids in (seen - known).chunked(IDS_PER_REQUEST)) {
                val items = byId(ids, FIELDS)
                save(items)
                items.filter { it.type == IndexKind.PLAYLIST }.mapTo(playlists) { it.id }
            }
            if (complete && removeMissing(seen, before)) return serverTotal - dao.countKinds(scopeId, ITEM_KINDS)
        }
        return UNKNOWN_DRIFT
    }

    /**
     * Deletes what a complete listing left out, unless the server still answers for the id: then
     * the listing skipped it and the result is false. Left out twice, an item is gone from the
     * visible libraries even if its id still resolves.
     */
    private suspend fun removeMissing(seen: Set<String>, before: Map<String, Int>): Boolean {
        val missing = dao.keys(scopeId, ITEM_KINDS).filter { it.id !in seen && untouched(it, before) }
        val alive = HashSet<String>()
        for (ids in missing.map { it.id }.filter { it !in absent }.chunked(IDS_PER_REQUEST)) {
            byId(ids, fields = null).mapTo(alive) { it.id }
        }
        remove(missing.filter { it.id !in alive })
        absent += alive
        return alive.isEmpty()
    }

    private suspend fun byId(ids: List<String>, fields: String?): List<JellyfinItem> =
        page(Source(null, "$MUSIC,${IndexKind.PLAYLIST}"), IDS_PER_REQUEST, fields, ids = ids).items

    private suspend fun recentPlays(since: Long) {
        for (source in sources.filter { it.types == MUSIC }) {
            var start = 0
            while (true) {
                val items = page(
                    Source(source.parentId, IndexKind.TRACK), PLAYS_PAGE, filters = "IsPlayed",
                    sortBy = "DatePlayed", sortOrder = "Descending", startIndex = start
                ).items
                val recent = items.filter { (parseServerDateMs(it.userData?.lastPlayedDate) ?: 0L) >= since }
                saveUserData(recent)
                if (recent.size < items.size || items.size < PLAYS_PAGE) break
                start += PLAYS_PAGE
            }
        }
    }

    private suspend fun favorites() {
        val liked = HashSet<String>()
        var complete = true
        for (source in sources) {
            val listing = listAll(source, fields = null, filters = "IsFavorite") { items, _ ->
                saveUserData(items)
                items.mapTo(liked) { it.id }
            }
            complete = complete && listing.complete
        }
        checkCurrent()
        // Read again on every refresh, so a list that moved can wait for the next one.
        if (!complete) return
        val unliked = dao.favorites(scopeId, ITEM_KINDS)
            .filter { it.id !in liked && !Favorites.settle(it.id, false, favoritesAtStart) }
        unliked.forEach { dao.setFavorite(scopeId, it.id, false) }
        changes += unliked.size
    }

    // ---- Playlists and artists ------------------------------------------------

    suspend fun refetchPlaylist(playlistId: String) {
        val scope = dao.scope(key) ?: return
        scopeId = scope.id
        // Gone from disk first: if this read fails, the next refresh still knows to repeat it.
        dao.deleteEntries(scopeId, playlistId)
        val edit = index.playlistEdit(playlistId)
        val items = page(Source(null, IndexKind.PLAYLIST), limit = 1, fields = FIELDS, ids = listOf(playlistId)).items
        // A newer edit has its own refetch on the way.
        if (edit != index.playlistEdit(playlistId)) return
        save(items)
        playlistEntries(playlistId)
    }

    private suspend fun playlistEntries(playlistId: String) {
        val edit = index.playlistEdit(playlistId)
        val items = retrying { api.getPlaylistItems(playlistId, userId).items }
        checkCurrent()
        if (edit != index.playlistEdit(playlistId)) return
        val rows = items.mapIndexed { i, item ->
            IndexPlaylistEntry(scopeId, playlistId, i, item.id, item.type == IndexKind.TRACK, item.playlistItemId)
        }
        if (rows != dao.entries(scopeId, playlistId)) {
            dao.replaceEntries(scopeId, playlistId, rows)
            changes++
        }
        index.playlistStored(playlistId, edit)
        delay(PAGE_PAUSE_MS)
    }

    private suspend fun albumArtists() {
        val seen = HashSet<String>()
        var complete = true
        for (source in sources.filter { it.types == MUSIC }) {
            var start = 0
            var total: Int? = null
            do {
                val page = retrying {
                    api.getAlbumArtists(userId, limit = PAGE, startIndex = start, fields = "SortName,DateCreated",
                        parentId = source.parentId)
                }
                save(page.items, IndexKind.ALBUM_ARTIST)
                page.items.mapTo(seen) { it.id }
                complete = complete && (total ?: page.totalRecordCount) == page.totalRecordCount
                total = page.totalRecordCount
                start += PAGE
                delay(PAGE_PAUSE_MS)
            } while (start < page.totalRecordCount)
        }
        // The music changed while this was read: the next refresh sees that and lists them again.
        if (complete) remove(dao.keys(scopeId, listOf(IndexKind.ALBUM_ARTIST)).filter { it.id !in seen })
    }

    private fun playlistEdits(): Map<String, Int> =
        dao.keys(scopeId, listOf(IndexKind.PLAYLIST)).associate { it.id to index.playlistEdit(it.id) }

    /** False for a playlist Aura created or edited while the listing was being read. */
    private fun untouched(key: IndexKey, before: Map<String, Int>): Boolean =
        key.kind != IndexKind.PLAYLIST || index.playlistEdit(key.id) == (before[key.id] ?: 0)

    // ---- Writes ---------------------------------------------------------------

    private fun save(items: List<JellyfinItem>, kind: String? = null): Int {
        checkCurrent()
        val records = items.filter { it.id.isNotBlank() && (kind != null || it.type in ITEM_KINDS) }
            .map { it.toRecord(scopeId, kind ?: it.type) }
        val changed = dao.upsert(scopeId, records, ::mergeUserData).size
        changes += changed
        return changed
    }

    /** What the user did in Aura after the page was requested is newer than the page. */
    private fun mergeUserData(old: IndexItem?, new: IndexItem): IndexItem {
        // Album artists come without user data worth trusting.
        val favorite = if (new.kind == IndexKind.ALBUM_ARTIST) Favorites.overrideFor(new.id) ?: new.favorite
            else Favorites.settle(new.id, new.favorite, favoritesAtStart)
        val playedSince = old?.lastPlayedMs?.let { it >= startedAtMs } == true
        return if (old != null && playedSince) {
            new.copy(favorite = favorite, playCount = maxOf(old.playCount, new.playCount), lastPlayedMs = old.lastPlayedMs)
        } else new.copy(favorite = favorite)
    }

    private fun saveUserData(items: List<JellyfinItem>) {
        checkCurrent()
        if (items.isEmpty()) return
        val incoming = items.associateBy { it.id }
        val rows = incoming.keys.chunked(LibraryIndexDao.MAX_ARGS).flatMap { dao.userData(scopeId, it) }
            .mapNotNull { old ->
                val data = incoming.getValue(old.id).userData ?: return@mapNotNull null
                val playedSince = old.lastPlayedMs?.let { it >= startedAtMs } == true
                old.copy(
                    favorite = Favorites.settle(old.id, data.isFavorite == true, favoritesAtStart),
                    playCount = if (playedSince) maxOf(old.playCount, data.playCount ?: 0) else data.playCount ?: 0,
                    lastPlayedMs = if (playedSince) old.lastPlayedMs else parseServerDateMs(data.lastPlayedDate),
                    positionTicks = data.playbackPositionTicks
                ).takeIf { it != old }
            }
        dao.updateUserData(rows)
        changes += rows.size
    }

    private fun remove(keys: List<IndexKey>) {
        checkCurrent()
        if (keys.isEmpty()) return
        dao.delete(scopeId, keys)
        changes += keys.size
        keys.mapTo(removed) { it.id }
    }

    private fun checkCurrent() {
        if (!index.isCurrent(key)) throw CancellationException("library index scope changed")
    }

    // ---- Requests -------------------------------------------------------------

    /**
     * Reads every page. The offset moves by the page size, not by the
     * rows received: the server counts rows it then leaves out of the answer.
     */
    private suspend fun listAll(
        source: Source,
        fields: String?,
        filters: String? = null,
        minDateLastSaved: String? = null,
        userData: Boolean = true,
        onPage: suspend (items: List<JellyfinItem>, total: Int) -> Unit
    ): Listing {
        var start = 0
        var total: Int
        var firstTotal: Int? = null
        var complete = true
        do {
            val page = page(source, PAGE, fields, filters, minDateLastSaved, startIndex = start, userData = userData)
            checkCurrent()
            total = page.totalRecordCount
            complete = complete && total == (firstTotal ?: total)
            firstTotal = firstTotal ?: total
            onPage(page.items, total)
            start += PAGE
            // Low priority: leaves the connection to whatever the user is doing.
            if (start < total) delay(PAGE_PAUSE_MS)
        } while (start < total)
        return Listing(total, complete)
    }

    private suspend fun page(
        source: Source,
        limit: Int,
        fields: String? = null,
        filters: String? = null,
        minDateLastSaved: String? = null,
        sortBy: String = "SortName",
        sortOrder: String = "Ascending",
        startIndex: Int = 0,
        ids: List<String>? = null,
        userData: Boolean = true
    ): ItemsResponse = retrying {
        val response: Response<ItemsResponse> = api.getIndexItems(
            userId = userId, includeItemTypes = source.types, parentId = source.parentId,
            ids = ids?.joinToString(","), filters = filters, minDateLastSaved = minDateLastSaved, fields = fields,
            sortBy = sortBy, sortOrder = sortOrder, limit = limit, startIndex = startIndex, enableUserData = userData
        )
        if (!response.isSuccessful) throw HttpException(response)
        if (serverStartMs == null) serverStartMs = response.headers().getDate("Date")?.time
        response.body() ?: throw IOException("empty index page")
    }

    private suspend fun <T> retrying(request: suspend () -> T): T {
        for (wait in RETRY_WAITS_MS) {
            try {
                return request()
            } catch (e: IOException) {
                AuraLog.w(AuraTag.INDEX, "index request failed, retrying: ${e.message}")
            } catch (e: HttpException) {
                if (e.code() < 500) throw e
                AuraLog.w(AuraTag.INDEX, "index request failed, retrying: ${e.message}")
            }
            delay(wait)
        }
        return request()
    }

    companion object {
        const val PAGE = 300
        private const val PLAYS_PAGE = 100
        private const val IDS_PER_REQUEST = 100
        private const val LISTING_ATTEMPTS = 3
        /** Differs from every real drift, so the next refresh reconciles. */
        private const val UNKNOWN_DRIFT = Int.MIN_VALUE
        private const val PAGE_PAUSE_MS = 50L
        private val RETRY_WAITS_MS = longArrayOf(1_000, 4_000)
        private const val DAY_MS = 24L * 60 * 60 * 1000
        const val MIN_INTERVAL_MS = 5L * 60 * 1000
        const val FULL_PASS_MS = 7 * DAY_MS
        /** DateLastSaved is stamped before the row is committed. */
        private const val OVERLAP_MS = 2L * 60 * 1000
        private const val MUSIC = "${IndexKind.TRACK},${IndexKind.ALBUM},${IndexKind.ARTIST}"
        private val ITEM_KINDS = listOf(IndexKind.TRACK, IndexKind.ALBUM, IndexKind.ARTIST, IndexKind.PLAYLIST)
        private const val FIELDS = "SortName,DateCreated,Genres,MediaSources,ChildCount"
    }
}
