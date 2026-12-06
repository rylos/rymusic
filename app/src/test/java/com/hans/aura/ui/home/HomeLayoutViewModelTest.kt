package com.hans.aura.ui.home

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.HomeLayout
import com.hans.aura.data.HomeLayouts
import com.hans.aura.data.HomePins
import com.hans.aura.data.HomeSection
import com.hans.aura.data.ItemsResponse
import com.hans.aura.data.JellyfinItem
import com.hans.aura.data.LibraryCache
import com.hans.aura.data.LibraryFilter
import com.hans.aura.data.MusicSource
import com.hans.aura.data.MusicSources
import com.hans.aura.data.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/** HomeViewModel follows the Home layout and the profile's pins. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HomeLayoutViewModelTest {
    private val session = Session("http://localhost", "layout-user", "Test", "token", "device")
    private val store = ViewModelStore()

    /** Cache keys this profile's fetches were stored under, i.e. the shelves really requested. */
    private val requests = CopyOnWriteArrayList<String>()
    private val onServer = CopyOnWriteArrayList(listOf("p1", "p2", "p3"))
    private lateinit var app: AuraApp
    private lateinit var originalSource: MusicSource
    private lateinit var model: HomeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        app = ApplicationProvider.getApplicationContext()
        app.jellyfin.auth.installSession(session)
        LibraryCache.clear()
        HomeLayouts.reset()
        originalSource = MusicSources.current!!
        MusicSources.install(object : MusicSource by originalSource {
            override val hasPlayHistory = true
            override fun cache(prefix: String, items: List<JellyfinItem>) {
                if (":${session.userId}" in prefix) requests += prefix.replace(":${session.userId}", "")
                originalSource.cache(prefix, items)
            }
            override suspend fun recentlyPlayed(limit: Int) = answer("played", "Audio")
            override suspend fun recentArtists(limit: Int) = answer("recentArtists", "MusicArtist")
            override suspend fun atmosAlbumIds(): Set<String> = setOf("albums")
            override suspend fun artists(sortBy: String, sortOrder: String, limit: Int, startIndex: Int) =
                ItemsResponse(items = answer("artists", "MusicArtist"))

            override suspend fun browse(query: LibraryFilter.ItemsQuery, cachePrefix: String?): ItemsResponse {
                if (query.includeItemTypes != "Playlist") return ItemsResponse(items = answer("albums", "MusicAlbum"))
                val ids = query.ids?.split(",")
                // The server answers an id lookup in its own order and skips ids it no longer has.
                val found = if (ids == null) listOf("p1", "p2") else onServer.filter { it in ids }
                return ItemsResponse(items = found.map { JellyfinItem(id = it, name = it, type = "Playlist") })
            }
        })
    }

    private fun answer(name: String, type: String) = listOf(JellyfinItem(id = name, name = name, type = type))

    /** A cancelled load still returns from IO through Main: wait, so resetMain cannot race it. */
    private fun closeModels() {
        val loads = store.keys().mapNotNull { store[it]?.viewModelScope?.coroutineContext?.job }
        store.clear()
        runBlocking { withTimeout(5_000) { loads.joinAll() } }
    }

    private fun newModel(): HomeViewModel {
        closeModels()
        val factory = viewModelFactory { initializer { HomeViewModel(app) } }
        return ViewModelProvider.create(store, factory)[HomeViewModel::class]
    }

    @After
    fun tearDown() {
        closeModels()
        HomeLayouts.reset()
        MusicSources.install(originalSource)
        LibraryCache.clear()
        app.jellyfin.auth.clear()
        Dispatchers.resetMain()
    }

    private suspend fun settled(): HomeUiState =
        withTimeout(5_000) { model.state.first { !it.loading && it.fullyCached } }

    private fun hideAllBut(vararg shown: HomeSection) =
        HomeLayouts.update(HomeLayout(hidden = HomeSection.entries.toSet() - shown.toSet()))

    @Test
    fun `the default layout loads every shelf and asks for no pins`() = runBlocking {
        model = newModel()
        val state = settled()
        assertEquals(
            listOf("home_artists", "home_atmos", "home_new", "home_playlists", "home_recent", "home_recent_artists"),
            requests.sorted()
        )
        assertEquals(HomeLayout(), state.layout)
        assertTrue(state.pinned.isNullOrEmpty())
    }

    @Test
    fun `hidden rows are not fetched`() = runBlocking {
        hideAllBut(HomeSection.ARTISTS)
        model = newModel()
        val state = settled()
        assertEquals(listOf("home_artists"), requests.toList())
        assertEquals(listOf("artists"), state.artists!!.map { it.id })
        assertNull(state.recentAlbums)
    }

    @Test
    fun `a Home with every row hidden settles without a request`() = runBlocking {
        hideAllBut()
        model = newModel()
        val state = settled()
        assertEquals(emptyList<String>(), requests.toList())
        assertNull(state.error)
        assertTrue(state.layout.rows.isEmpty())
    }

    @Test
    fun `showing a row fetches only that row and reordering fetches nothing`() = runBlocking {
        hideAllBut(HomeSection.ARTISTS)
        model = newModel()
        settled()
        requests.clear()

        HomeLayouts.update(HomeLayouts.current.value.toggled(HomeSection.RECENT_ARTISTS))
        assertEquals(listOf("recentArtists"), settled().recentArtists!!.map { it.id })
        assertEquals(listOf("home_recent_artists"), requests.toList())

        requests.clear()
        HomeLayouts.update(HomeLayouts.current.value.moved(HomeSection.ARTISTS, 1))
        assertEquals(listOf(HomeSection.ARTISTS, HomeSection.RECENT_ARTISTS), settled().layout.rows)
        HomeLayouts.update(HomeLayouts.current.value.toggled(HomeSection.ARTISTS))
        assertNull(settled().artists)
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test
    fun `pinning a loaded playlist needs no request and unpinning removes it`() = runBlocking {
        model = newModel()
        settled()
        requests.clear()
        HomePins.toggle(session, "p2")
        HomePins.toggle(session, "p1")
        assertEquals(listOf("p2", "p1"), settled().pinned!!.map { it.id })
        HomePins.toggle(session, "p2")
        assertEquals(listOf("p1"), settled().pinned!!.map { it.id })
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test
    fun `pins are looked up by id, keep pin order and skip deleted playlists`() = runBlocking {
        listOf("p3", "gone", "p1").forEach { HomePins.toggle(session, it) }
        hideAllBut(HomeSection.PINNED)
        model = newModel()
        val state = settled()
        assertEquals(listOf("p3", "p1"), state.pinned!!.map { it.id })
        assertNull(state.error)
        assertEquals(listOf("home_pinned:p3,gone,p1"), requests.toList())
        // The pin itself is kept: the playlist may only be missing for now.
        assertEquals(listOf("p3", "gone", "p1"), HomePins.ids(session))

        // A second model answers from the cache, deleted pin included.
        model = newModel()
        assertEquals(listOf("p3", "p1"), settled().pinned!!.map { it.id })
        assertEquals(1, requests.size)
    }

    @Test
    fun `another profile's pins do not reach this Home`() = runBlocking {
        HomePins.toggle(session.copy(userId = "someone-else"), "p1")
        model = newModel()
        assertTrue(settled().pinned.isNullOrEmpty())
        HomePins.toggle(session.copy(userId = "someone-else"), "p2")
        assertTrue(settled().pins.isEmpty())
    }
}
