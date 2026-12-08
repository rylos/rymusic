package com.hans.aura.remote

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.data.CacheDatabase
import com.hans.aura.data.FakeLibraryServer
import com.hans.aura.data.Favorites
import com.hans.aura.data.LibraryIndex
import com.hans.aura.data.MusicSources
import com.hans.aura.data.Prefs
import com.hans.aura.data.Session
import com.hans.aura.data.SmartPlaylists
import com.hans.aura.data.jellyfinJson
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmartPlaylistFeedTest {
    private lateinit var db: CacheDatabase
    private lateinit var index: LibraryIndex
    private lateinit var feed: SmartPlaylistFeed
    private val server = FakeLibraryServer()
    private val session = Session("http://server", "anna", "Anna", "token", "device")

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        Prefs.init(context)
        Prefs.hiddenLibraries = emptySet()
        Prefs.libraryIndex = true
        Favorites.clear()
        MusicSources.reset()
        db = Room.inMemoryDatabaseBuilder(context, CacheDatabase::class.java).build()
        index = LibraryIndex(db.libraryIndexDao(), { server }, { session }, { true }, { server.clock })
        val store = SmartPlaylists({ session }) { SmartPlaylists.readyMade("Fav \"1\"", "Never", "Forgotten", "Recent") }
        feed = SmartPlaylistFeed(store, index)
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

    private fun JsonObject.names(key: String, field: String) =
        getValue(key).jsonArray.map { it.jsonObject.getValue(field).jsonPrimitive.content }

    @Test
    fun `lists the playlists and the tracks of one`() = runBlocking {
        server.track("liked", "Liked", artist = "Air", favorite = true)
        server.track("other", "Other", artist = "Air")
        index.refresh()
        withTimeout(20_000) { index.running!!.join() }

        val list = feed.list()
        assertEquals(listOf("Fav \"1\"", "Never", "Forgotten", "Recent"), list.names("playlists", "name"))
        val (code, body) = feed.tracks(list.names("playlists", "id").first())
        assertEquals(200, code)
        val playlist = jellyfinJson.parseToJsonElement(body).jsonObject
        assertEquals("Fav \"1\"", playlist.getValue("name").jsonPrimitive.content)
        assertEquals(listOf("liked"), playlist.names("tracks", "id"))
        assertEquals(listOf("Liked"), playlist.names("tracks", "title"))
        assertEquals(listOf("Air"), playlist.names("tracks", "artist"))
    }

    @Test
    fun `tells an unknown playlist from an index that cannot answer`() = runBlocking {
        assertEquals(404, feed.tracks("smart:gone").first)
        assertEquals(503, feed.tracks("smart:favorites").first)
        Prefs.libraryIndex = false
        assertEquals(emptyList<String>(), feed.list().names("playlists", "id"))
        assertEquals(503, feed.tracks("smart:favorites").first)
    }
}
