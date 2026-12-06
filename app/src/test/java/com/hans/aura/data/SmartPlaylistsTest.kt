package com.hans.aura.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.model.Playlist
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmartPlaylistsTest {
    private lateinit var context: Context
    private lateinit var db: CacheDatabase
    private lateinit var index: LibraryIndex
    private val server = FakeLibraryServer()
    private var session: Session? = Session("http://server", "anna", "Anna", "token", "device")
    private val now = server.clock
    private lateinit var store: SmartPlaylists

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Prefs.init(context)
        Prefs.hiddenLibraries = emptySet()
        Favorites.clear()
        MusicSources.reset()
        db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).build()
        index = LibraryIndex(db.libraryIndexDao(), { server }, { session }, { true }, { now })
        store = SmartPlaylists({ session }) { SmartPlaylists.readyMade("Fav", "Never", "Forgotten", "Recent") }
    }

    @After
    fun tearDown() {
        runBlocking {
            index.reset()
            index.setFavorite("drain", false)
        }
        db.close()
        MusicSources.reset()
    }

    private fun daysAgo(days: Long) = now - TimeUnit.DAYS.toMillis(days)

    private suspend fun sync() {
        index.refresh()
        withTimeout(20_000) { index.running!!.join() }
    }

    private suspend fun library() {
        server.track("old", "Old", artist = "Björk", genres = listOf("Pop", "Trip-Hop"), year = 1995, playCount = 9,
            lastPlayed = daysAgo(200), favorite = true, added = daysAgo(400))
        server.track("mid", "Mid", artist = "Air", genres = listOf("Pop"), year = 2004, playCount = 3,
            lastPlayed = daysAgo(10), added = daysAgo(100))
        server.track("new", "New", artist = "Air", genres = listOf("Rock"), year = 2025, added = daysAgo(2))
        server.track("bare", "Bare", artist = "Nobody", year = null, playCount = 1, lastPlayed = daysAgo(1),
            favorite = true, added = daysAgo(50))
        sync()
    }

    private suspend fun ids(
        vararg rules: SmartRule, all: Boolean = true, sort: SmartSort = SmartSort.TITLE, limit: Int = 100
    ) = index.smartTracks(SmartRules(rules.toList(), all, sort, limit))!!.map { it.id }

    private fun rule(field: SmartField, from: Int = 0, to: Int = 0, text: String = "") = SmartRule(field, text, from, to)

    @Test
    fun `every rule selects what it says`() = runBlocking {
        library()
        assertEquals(listOf("mid", "old"), ids(rule(SmartField.GENRE, text = "Pop")))
        assertEquals("like the server: no case, no punctuation", listOf("old"), ids(rule(SmartField.GENRE, text = "trip hop")))
        assertEquals(listOf("old"), ids(rule(SmartField.ARTIST, text = "Bjork")))
        assertEquals("both ends count, no year never matches", listOf("mid", "old"), ids(rule(SmartField.YEARS, 1995, 2004)))
        assertEquals(listOf("bare", "old"), ids(rule(SmartField.FAVORITE)))
        assertEquals(listOf("new"), ids(rule(SmartField.NEVER_PLAYED)))
        assertEquals("never played is longest ago", listOf("new", "old"), ids(rule(SmartField.NOT_PLAYED_FOR, 90)))
        assertEquals(listOf("mid", "old"), ids(rule(SmartField.PLAYED_AT_LEAST, 3)))
        assertEquals(listOf("bare", "new"), ids(rule(SmartField.PLAYED_AT_MOST, 1)))
        assertEquals(listOf("bare", "new"), ids(rule(SmartField.ADDED_WITHIN, 60)))
        assertEquals("no rule, every track", 4, ids().size)
    }

    @Test
    fun `all and any combine rules`() = runBlocking {
        library()
        val rules = arrayOf(rule(SmartField.FAVORITE), rule(SmartField.YEARS, 2000, 2030))
        assertEquals(emptyList<String>(), ids(*rules))
        assertEquals(listOf("bare", "mid", "new", "old"), ids(*rules, all = false))
        assertEquals(listOf("mid"), ids(rule(SmartField.ARTIST, text = "Air"), rule(SmartField.GENRE, text = "Pop")))
    }

    @Test
    fun `a missing genre or artist matches nothing and breaks nothing`() = runBlocking {
        library()
        val gone = rule(SmartField.GENRE, text = "No such genre'; DROP TABLE index_items")
        assertEquals(emptyList<String>(), ids(gone))
        assertEquals(emptyList<String>(), ids(rule(SmartField.ARTIST, text = "")))
        assertEquals("the other rules still work", listOf("bare", "old"), ids(gone, rule(SmartField.FAVORITE), all = false))
        assertEquals(0, index.smartMatches(SmartRules(listOf(gone))))
    }

    @Test
    fun `order and limit`() = runBlocking {
        library()
        assertEquals(listOf("new", "bare", "mid", "old"), ids(sort = SmartSort.RECENTLY_ADDED))
        assertEquals(listOf("old", "mid", "bare", "new"), ids(sort = SmartSort.MOST_PLAYED))
        assertEquals(listOf("new", "old", "mid", "bare"), ids(sort = SmartSort.LEAST_RECENTLY_PLAYED))
        assertEquals(listOf("new", "mid", "old", "bare"), ids(sort = SmartSort.YEAR))
        assertEquals(listOf("bare", "mid"), ids(limit = 2))
        assertEquals(2, ids(sort = SmartSort.RANDOM, limit = 2).distinct().size)
        assertEquals("the count ignores the limit", 4, index.smartMatches(SmartRules(limit = 2)))
    }

    @Test
    fun `a card shows covers of different albums and keeps them`() = runBlocking {
        for (n in 1..6) for (side in listOf("a", "b")) {
            server.track("$n$side", album = "Album $n", genres = listOf(if (n == 1) "Solo" else "Many"))
            server.put(server.rows.getValue("$n$side").item.copy(albumPrimaryImageTag = "tag$n"))
        }
        server.track("bare", album = "No cover", genres = listOf("Bare"))
        sync()
        suspend fun covers(genre: String) = index.smartCovers(
            SmartPlaylist("smart:x", "X", SmartRules(listOf(rule(SmartField.GENRE, text = genre)), sort = SmartSort.RANDOM))
        )!!
        val many = covers("Many")
        assertEquals(4, many.map { it.itemId }.toSet().size)
        assertTrue(many.none { it.tag == "tag1" })
        repeat(5) { assertEquals(many, covers("Many")) }
        assertEquals(listOf("tag1"), covers("Solo").map { it.tag })
        assertTrue(covers("Bare").isEmpty())
    }

    @Test
    fun `ready made playlists find their tracks`() = runBlocking {
        library()
        val found = store.all().associate { p -> p.name to index.smartTracks(p.rules)!!.map { it.id } }
        assertEquals(setOf("bare", "old"), found.getValue("Fav").toSet())
        assertEquals(listOf("new"), found["Never"])
        assertEquals("played once, but not lately", listOf("old"), found["Forgotten"])
        assertEquals(listOf("new"), found["Recent"])
    }

    @Test
    fun `lists to pick from are distinct and sorted without accents`() = runBlocking {
        library()
        assertEquals(listOf("Pop", "Rock", "Trip-Hop"), index.genreNames())
        assertEquals(listOf("Air", "Björk", "Nobody"), index.artistNames())
    }

    @Test
    fun `definitions belong to one server and user and survive a new store`() {
        val mine = SmartPlaylist(SmartPlaylists.newId(), "Mine", SmartRules(listOf(rule(SmartField.YEARS, 1990, 1999))))
        store.save(mine)
        assertEquals(5, store.all().size)
        val anna = session
        session = anna!!.copy(userId = "bert")
        assertNull(store.find(mine.id))
        session = anna.copy(serverUrl = "http://other")
        assertNull(store.find(mine.id))
        session = null
        assertTrue(store.all().isEmpty())
        session = anna
        assertEquals(mine, SmartPlaylists({ session }) { emptyList() }.find(mine.id))
    }

    @Test
    fun `edit duplicate and delete`() {
        val first = store.all().first()
        store.save(first.copy(name = "Renamed"))
        assertEquals("an edit keeps its place", "Renamed", store.all().first().name)
        val copy = store.duplicate(first.id, "Copy")!!
        assertEquals(listOf("Renamed", "Copy"), store.all().take(2).map { it.name })
        assertEquals(first.rules, copy.rules)
        store.all().forEach { store.delete(it.id) }
        assertEquals("deleted ready-made ones do not come back", emptyList<SmartPlaylist>(), store.all())
        assertNull(store.duplicate("smart:gone", "x"))
    }

    @Test
    fun `an unreadable entry does not hide the others`() {
        Prefs.setSmartPlaylists("http://server|anna",
            """[{"id":"smart:a","name":"A","rules":{"rules":[{"field":"FROM_THE_FUTURE"}]}},{"id":"smart:b","name":"B","rules":{}}]""")
        assertEquals(listOf("smart:b"), store.all().map { it.id })
        Prefs.setSmartPlaylists("http://server|anna", "broken")
        assertEquals(emptyList<SmartPlaylist>(), store.all())
    }

    @Test
    fun `saving keeps what this version cannot read`() {
        val future = """{"id":"smart:a","name":"A","rules":{"rules":[{"field":"FROM_THE_FUTURE","x":1}]}}"""
        val extended = """{"id":"smart:b","name":"B","rules":{},"color":"red"}"""
        val edited = """{"id":"smart:c","name":"C","rules":{}}"""
        Prefs.setSmartPlaylists("http://server|anna", "[$future,$extended,$edited]")
        store.save(store.find("smart:c")!!.copy(name = "Renamed"))
        store.duplicate("smart:c", "Copy")
        val stored = Prefs.smartPlaylists("http://server|anna")!!
        assertTrue(stored, future in stored)
        assertTrue("unknown fields of untouched ones too: $stored", extended in stored)
        assertEquals(listOf("B", "Renamed", "Copy"), store.all().map { it.name })

        store.delete("smart:b")
        assertFalse("a deletion is still one", "smart:b" in Prefs.smartPlaylists("http://server|anna")!!)
        assertTrue(future in Prefs.smartPlaylists("http://server|anna")!!)
    }

    @Test
    fun `damaged definitions are set aside before a new one replaces them`() {
        Prefs.setSmartPlaylists("http://server|anna", "[{broken")
        assertEquals(emptyList<SmartPlaylist>(), store.all())
        assertEquals("reading changes nothing", "[{broken", Prefs.smartPlaylists("http://server|anna"))
        store.save(SmartPlaylist("smart:new", "New", SmartRules()))
        assertEquals(listOf("New"), store.all().map { it.name })
        assertEquals("[{broken", Prefs.unreadableSmartPlaylists("http://server|anna"))
    }

    @Test
    fun `the repository answers for smart ids without the server`() = runBlocking {
        MockWebServer().use { web ->
            val client = JellyfinClient(context)
            client.auth.save(session!!.copy(serverUrl = web.url("/").toString()))
            val media = MediaRepository(client, { session }, index = index, smartPlaylists = store)
            val never = store.all().first { it.name == "Never" }

            assertThrows(SmartPlaylistUnavailableException::class.java) { runBlocking { media.playlistItems(never.id) } }
            library()
            assertEquals(listOf("new"), media.playlistItems(never.id).map { it.id })
            assertEquals("menus ask by parent", listOf("new"),
                media.browse(LibraryFilter.ItemsQuery(parentId = never.id, includeItemTypes = "Audio")).items.map { it.id })
            assertEquals(Playlist(id = never.id, name = "Never"), media.item(never.id))
            assertNull(media.item("smart:gone"))
            assertEquals(0, web.requestCount)
        }
        assertFalse(SmartPlaylists.isSmart("0123abcd"))
    }
}
