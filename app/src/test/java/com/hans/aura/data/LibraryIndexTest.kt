package com.hans.aura.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.model.Track
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LibraryIndexTest {
    private lateinit var context: Context
    private lateinit var db: CacheDatabase
    private lateinit var index: LibraryIndex
    private val server = FakeLibraryServer()
    private var session: Session? = session("anna")
    private var enabled = true
    private var now = server.clock

    private fun session(user: String, url: String = "http://server") = Session(url, user, user, "token", "device")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Prefs.init(context)
        resetGlobals()
        db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).build()
        index = newIndex(db.libraryIndexDao())
    }

    private fun newIndex(dao: LibraryIndexDao) = LibraryIndex(dao, { server }, { session }, { enabled }, { now })

    private fun resetGlobals() {
        Prefs.hiddenLibraries = emptySet()
        Prefs.knownLibraries = emptyList()
        Favorites.clear()
        PagedLibrary.clear()
        LibraryCache.install(null)
        MusicSources.reset()
    }

    @After
    fun tearDown() {
        runBlocking {
            index.reset()
            index.setFavorite("drain", false)
        }
        db.close()
        resetGlobals()
    }

    private suspend fun sync(force: Boolean = false) {
        index.refresh(force)
        withTimeout(20_000) { index.running!!.join() }
    }

    /** Moves both clocks far enough for a refresh that is neither throttled nor a full pass. */
    private fun later(minutes: Long = 60) {
        server.clock += TimeUnit.MINUTES.toMillis(minutes)
        now += TimeUnit.MINUTES.toMillis(minutes)
    }

    private suspend fun ids(
        kind: String = "Tracks", sortBy: String = "SortName", desc: Boolean = false, liked: Boolean = false,
        atmos: Boolean = false, letter: String? = null, start: Int = 0, limit: Int = 100
    ): List<String>? = index.libraryPage(kind, sortBy, desc, liked, atmos, letter, start, limit)?.items?.map { it.id }

    // ---- Sync -----------------------------------------------------------------

    @Test
    fun `nothing is served before the first sync has finished`() = runBlocking {
        repeat(LibraryIndexSync.PAGE + 5) { server.track("t%04d".format(it), sortName = "%04d".format(it)) }
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.onPage = { if (it.startIndex > 0) { reached.complete(Unit); release.await() } }

        index.refresh()
        withTimeout(10_000) { reached.await() }
        assertNull("half a library must not be served", ids())
        assertTrue(index.status.value is LibraryIndex.Status.Syncing)

        release.complete(Unit)
        withTimeout(20_000) { index.running!!.join() }
        assertEquals(LibraryIndexSync.PAGE + 5, index.libraryPage("Tracks", "SortName", false, false, false, null, 0, 60)!!.totalRecordCount)
        assertEquals(LibraryIndexSync.PAGE + 5, (index.status.value as LibraryIndex.Status.Ready).tracks)
    }

    @Test
    fun `a failed first sync leaves the server path and the next run completes it`() = runBlocking {
        server.track("a")
        server.failWhen = { it.types == "Playlist" }
        sync()
        assertEquals(LibraryIndex.Status.Failed(ready = false), index.status.value)
        assertNull(ids())

        server.failWhen = { false }
        sync()
        assertEquals(listOf("a"), ids())
    }

    @Test
    fun `refresh asks only for what changed and is throttled`() = runBlocking {
        server.track("a")
        sync()
        server.calls.clear()
        sync()
        assertEquals("inside the interval nothing is asked", 0, server.calls.size)

        later()
        server.track("b")
        server.put(server.rows.getValue("a").item.copy(name = "Renamed"))
        sync()
        assertEquals(listOf("a", "b"), ids()!!.sorted())
        assertEquals(listOf("a"), index.browse(search("renamed"))!!.items.map { it.id })
        assertTrue("no unfiltered listing on a refresh", server.calls.none {
            it.since == null && it.filters == null && it.limit > 1
        })
    }

    @Test
    fun `favourites and plays of other clients arrive although no date reports them`() = runBlocking {
        server.track("a", favorite = true)
        server.track("b")
        sync()
        later()
        server.userData("a") { it.copy(isFavorite = false) }
        server.userData("b") {
            it.copy(isFavorite = true, playCount = 3, lastPlayedDate = java.time.Instant.ofEpochMilli(server.clock).toString())
        }
        sync()
        assertEquals(listOf("b"), ids(liked = true))
        assertEquals("b", ids(sortBy = "PlayCount", desc = true)!!.first())
    }

    @Test
    fun `a deletion is found by its total and removes dependent rows`() = runBlocking {
        server.track("a", artist = "Gone", genres = listOf("Polka"))
        server.track("b", artist = "Stays", genres = listOf("Rock"))
        sync()
        later()
        server.rows.remove("a")
        sync()
        assertEquals(listOf("b"), ids())
        assertEquals(listOf("ar-Stays"), ids("Artists"))
        assertEquals(listOf("Rock"), index.genres()!!.map { it.name })
    }

    @Test
    fun `reconciliation also fetches items no date reported`() = runBlocking {
        server.track("a")
        sync()
        later()
        server.track("old")
        // A library made visible to this user keeps its old save dates.
        server.rows.getValue("old").savedAt = 0
        sync()
        assertEquals(listOf("a", "old"), ids()!!.sorted())
    }

    @Test
    fun `an incomplete listing never deletes`() = runBlocking {
        repeat(LibraryIndexSync.PAGE + 5) { server.track("t%04d".format(it), sortName = "%04d".format(it)) }
        sync()
        later()
        server.rows.remove("t0000")
        server.failWhen = { it.since == null && it.startIndex > 0 }
        sync()
        assertEquals(LibraryIndex.Status.Failed(ready = true), index.status.value)
        assertEquals("the last good copy stays", "t0000", ids()!!.first())

        server.failWhen = { false }
        sync()
        assertEquals("t0001", ids()!!.first())
    }

    @Test
    fun `manual refresh reads everything again`() = runBlocking {
        server.track("a", playCount = 5, lastPlayed = 1_000)
        server.track("b", playCount = 1, lastPlayed = 1_000)
        later()
        sync()
        later()
        server.userData("a") { it.copy(playCount = 0, lastPlayedDate = null) }
        sync()
        assertEquals("a reset play count is invisible to a refresh", "a", ids(sortBy = "PlayCount", desc = true)!!.first())
        sync(force = true)
        assertEquals("b", ids(sortBy = "PlayCount", desc = true)!!.first())
    }

    // ---- Local changes --------------------------------------------------------

    @Test
    fun `a like during a sync is not undone by the older page`() = runBlocking {
        server.track("a")
        sync()
        later()
        val track = server.rows.getValue("a").item.toDomainItem() as Track
        server.onPage = {
            if (it.types.startsWith("Audio,") && it.filters == null) {
                Favorites.adopt(track.id, true)
                index.setFavorite(track.id, true)
                index.recordPlay(track.id)
            }
        }
        sync(force = true)
        assertEquals(listOf("a"), ids(liked = true))
        assertEquals(1, index.libraryPage("Tracks", "SortName", false, false, false, null, 0, 10)!!.items.single().userData!!.playCount)
    }

    @Test
    fun `playlist rows keep order and repeats and an edit goes through the server`() = runBlocking {
        server.track("a"); server.track("b")
        server.playlist("p", "b", "a", "b")
        sync()
        assertEquals(listOf("b", "a", "b"), index.playlistItems("p")!!.map { it.id })
        assertEquals(listOf("p-0", "p-1", "p-2"), index.playlistItems("p")!!.map { it.playlistItemId })

        val fetching = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.onPage = { if (it.ids == "p") { fetching.complete(Unit); release.await() } }
        server.playlists["p"] = mutableListOf("a")
        index.playlistChanged("p")
        assertNull("rows of an edited playlist are never old", index.playlistItems("p"))
        withTimeout(5_000) { fetching.await() }
        release.complete(Unit)
        withTimeout(5_000) { while (index.playlistItems("p") == null) delay(10) }
        assertEquals(listOf("a"), index.playlistItems("p")!!.map { it.id })
    }

    @Test
    fun `a playlist edited elsewhere is read again on refresh`() = runBlocking {
        server.track("a"); server.track("b")
        server.playlist("p", "a", "b")
        server.playlist("q", "a")
        later()
        sync()
        later()
        server.playlist("p", "b", "a")
        server.playlistCalls.clear()
        sync()
        assertEquals(listOf("b", "a"), index.playlistItems("p")!!.map { it.id })
        assertEquals("untouched playlists are not read again", listOf("p"), server.playlistCalls)
    }

    @Test
    fun `a created playlist is listed at once and survives the running full pass`() = runBlocking {
        server.track("a")
        sync()
        server.onPage = { if (it.types == "Playlist" && it.ids == null) index.playlistCreated("new", "The New One", listOf("a")) }
        sync(force = true)
        assertEquals(listOf("new"), ids("Playlists"))
    }

    // ---- Scope ----------------------------------------------------------------

    @Test
    fun `another user or server never sees the rows`() = runBlocking {
        server.track("a")
        sync()
        session = session("bert")
        assertNull(ids())
        session = session("anna", "http://other")
        assertNull(ids())
        session = session("anna", "http://server/")
        assertEquals("a trailing slash is the same server", listOf("a"), ids())
        session = null
        assertNull(ids())
    }

    @Test
    fun `reset stops a running sync and nothing it still holds is written`() = runBlocking {
        server.track("a")
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.onPage = {
            if (reached.complete(Unit)) withContext(NonCancellable) { release.await() }
        }
        index.refresh()
        val old = index.running!!
        withTimeout(5_000) { reached.await() }
        index.reset()
        session = session("bert")
        release.complete(Unit)
        withTimeout(5_000) { old.join() }
        assertEquals(LibraryIndex.Status.Idle, index.status.value)
        assertNull(withContext(Dispatchers.IO) { db.libraryIndexDao().scope("http://server|anna|*") })

        server.onPage = {}
        sync()
        assertEquals(listOf("a"), ids())
        session = session("anna")
        assertNull(ids())
    }

    @Test
    fun `hidden libraries are neither read nor served`() = runBlocking {
        Prefs.knownLibraries = listOf(LibraryRef("music", "Music", "music"), LibraryRef("kids", "Kids", "music"))
        server.track("a", library = "music")
        server.track("k", library = "kids", artist = "Kid")
        server.playlist("p", "a", "k")
        sync()
        assertEquals(listOf("a", "k"), ids()!!.sorted())

        Prefs.hiddenLibraries = setOf("kids")
        assertNull("a new selection is not answered from the old one", ids())
        server.calls.clear()
        sync()
        assertEquals(listOf("a"), ids())
        assertEquals(listOf("ar-Artist"), ids("Artists"))
        assertTrue(index.browse(search("k"))!!.items.none { it.id == "k" })
        assertEquals(setOf("music"), server.calls.filter { it.types != "Playlist" }.map { it.parentId }.toSet())
        assertEquals("playlists are not library content", listOf("p"), ids("Playlists"))
        assertNull("their hidden tracks come from the server", index.playlistItems("p"))
    }

    // ---- Queries --------------------------------------------------------------

    @Test
    fun `ordering follows the server`() = runBlocking {
        server.track("2", "Zebra", "0001 - 0002 - Zebra", album = "beta", artist = "Émile", added = 3_000, ticks = 5, playCount = 2)
        server.track("1", "Apple", "0001 - 0001 - Apple", album = "Alpha", artist = "Zoe", added = 1_000, ticks = 9, playCount = 7)
        server.track("3", "Mango", "0001 - 0003 - Mango", album = null, artist = "adam", added = 3_000, ticks = 7)
        sync()
        assertEquals("disc and track number lead a track's SortName", listOf("1", "2", "3"), ids())
        assertEquals(listOf("3", "2", "1"), ids(desc = true))
        assertEquals("raw album, none first, capitals first", listOf("3", "1", "2"), ids(sortBy = "Album"))
        assertEquals("accents and case do not count", listOf("3", "2", "1"), ids(sortBy = "AlbumArtist"))
        assertEquals("ties stay in ascending title order", listOf("2", "3", "1"), ids(sortBy = "DateCreated", desc = true))
        assertEquals(listOf("1", "3", "2"), ids(sortBy = "Runtime", desc = true))
        assertEquals(listOf("1", "2", "3"), ids(sortBy = "PlayCount", desc = true))
        assertEquals(listOf("2"), ids(start = 1, limit = 1))
        assertNull("unknown sorts are the server's", ids(sortBy = "CommunityRating"))
    }

    @Test
    fun `articles are the server's business and letters jump by SortName`() = runBlocking {
        server.other("b", "MusicAlbum", "The Beatles", "beatles")
        server.other("a", "MusicAlbum", "Ágætis", "agaetis")
        server.other("z", "MusicAlbum", "Zed", "zed")
        sync()
        assertEquals(listOf("a", "b", "z"), ids("Albums"))
        assertEquals(listOf("b", "z"), ids("Albums", letter = "B"))
        assertEquals(listOf("a", "b", "z"), ids("Albums", letter = "#"))
    }

    @Test
    fun `random pages cover every track once`() = runBlocking {
        repeat(50) { server.track("t$it") }
        sync()
        val pages = (0 until 50 step 10).flatMap { ids(sortBy = "Random", start = it, limit = 10)!! }
        assertEquals(50, pages.toSet().size)
        assertNotEquals("a new browse draws again", pages, ids(sortBy = "Random"))
    }

    @Test
    fun `atmos only filters tracks and albums and nothing else`() = runBlocking {
        server.track("a", album = "One", atmos = true)
        server.track("b", album = "Two")
        server.other("al-One", "MusicAlbum", "One")
        server.other("al-Two", "MusicAlbum", "Two")
        sync()
        assertEquals(listOf("a"), ids(atmos = true))
        assertEquals(listOf("al-One"), ids("Albums", atmos = true))
        val track = index.libraryPage("Tracks", "SortName", false, false, true, null, 0, 10)!!.items.single()
        assertEquals(server.rows.getValue("a").item.toDomainItem(), track.toDomainItem())
        assertNull("server paths are not kept", track.mediaSources!!.single().path)
    }

    private fun search(term: String, limit: Int = 50) = LibraryFilter.ItemsQuery(
        includeItemTypes = "Audio,MusicAlbum,MusicArtist,Playlist", searchTerm = term, limit = limit
    )

    @Test
    fun `search ranks exact then prefix then contained and ignores accents`() = runBlocking {
        server.track("contains", "Amore mio")
        server.track("exact", "Möre")
        server.track("prefix", "More than words")
        server.other("album", "MusicAlbum", "No more, no less")
        server.other("jp", "MusicArtist", "宇多田", sortName = "yu duo tian")
        sync()
        val found = index.browse(search("more"))!!.items.map { it.id }
        assertEquals(listOf("exact", "prefix"), found.take(2))
        assertEquals(setOf("contains", "album"), found.drop(2).toSet())
        assertEquals(listOf("jp"), index.browse(search("duo"))!!.items.map { it.id })
        assertEquals("wildcards are text", emptyList<String>(), index.browse(search("more%s"))!!.items.map { it.id })
        assertNull("nothing searchable left", index.browse(search("%%")))
        assertEquals(1, index.browse(search("more", limit = 1))!!.items.size)
    }

    @Test
    fun `genres filter by name and unknown shapes are declined`() = runBlocking {
        server.track("a", genres = listOf("Hip-Hop"))
        server.track("b", genres = listOf("Rock"))
        sync()
        val genre = LibraryFilter.ItemsQuery(includeItemTypes = "Audio", genres = "hip hop")
        assertEquals(listOf("a"), index.browse(genre)!!.items.map { it.id })
        assertNull(index.browse(genre.copy(parentId = "x")))
        assertNull(index.browse(genre.copy(filters = "IsPlayed")))
        assertNull(index.browse(LibraryFilter.ItemsQuery(includeItemTypes = "Audio")))
        assertEquals(listOf("Hip-Hop", "Rock"), index.genres()!!.map { it.name })
    }

    // ---- Repository -----------------------------------------------------------

    private fun repository(web: MockWebServer, index: LibraryIndex): MediaRepository {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setBody("""{"Items":[{"Id":"from-server","Name":"S","Type":"Audio"}],"TotalRecordCount":1}""")
        }
        val client = JellyfinClient(context)
        client.auth.save(session!!.copy(serverUrl = web.url("/").toString()))
        return MediaRepository(client, { session }, index = index)
    }

    private suspend fun MediaRepository.tracks() =
        libraryPage("k", "Tracks", "SortName", false, false, false, null, 0, 60, true).items.map { it.id }

    @Test
    fun `the repository answers locally when ready and from the server otherwise`() = runBlocking {
        MockWebServer().use { web ->
            server.track("a", "Alpha")
            val media = repository(web, index)
            assertEquals(listOf("from-server"), media.tracks())
            sync()
            val requests = web.requestCount
            assertEquals(listOf("a"), media.tracks())
            assertEquals(listOf("a"), media.search("alpha").items.map { it.id })
            assertEquals(requests, web.requestCount)

            enabled = false
            assertEquals(listOf("from-server"), media.tracks())
            assertEquals(listOf("from-server"), media.search("alpha").items.map { it.id })
        }
    }

    @Test
    fun `a broken database falls back to the server`() = runBlocking {
        MockWebServer().use { web ->
            server.track("a")
            sync()
            val real = db.libraryIndexDao()
            val broken = newIndex(object : LibraryIndexDao by real {
                override fun load(pks: List<Long>): List<IndexedItem> = throw SQLiteException("disk I/O error")
            })
            assertEquals(listOf("from-server"), repository(web, broken).tracks())
        }
    }

    @Test
    fun `a saved page is not shown in place of a ready index`() = runBlocking {
        MockWebServer().use { web ->
            val media = repository(web, index)
            LibraryCache.put("k", listOf(Fixtures.item("stale")))
            server.track("a")
            sync()
            assertNull(media.cachedLibraryPage("k", "SortName"))
            enabled = false
            assertEquals(listOf("stale"), media.cachedLibraryPage("k", "SortName")!!.items.map { it.id })
        }
    }

    @Test
    fun `off means no request and no row`() = runBlocking {
        enabled = false
        index.refresh()
        index.setFavorite("a", true)
        index.playlistChanged("p")
        assertNull(index.running)
        assertFalse(index.isReady())
        assertEquals(0, server.calls.size)
        assertFalse("the setting starts off", Prefs.libraryIndex)
    }
}
