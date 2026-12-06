package com.hans.aura.data

import androidx.test.core.app.ApplicationProvider
import com.hans.aura.data.HomeSection.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Home layout: merging a stored layout with this version's sections, persistence and pins. */
@RunWith(RobolectricTestRunner::class)
class HomeLayoutTest {
    private val alex = Session("http://jellyfin.local:8096", "alex", "Alex", "token-a", "device")

    @Before
    fun setUp() {
        Prefs.init(ApplicationProvider.getApplicationContext())
        HomeLayouts.load()
    }

    @Test
    fun `nothing stored gives the stock Home`() {
        assertEquals(HomeLayout(), HomeLayouts.current.value)
        assertEquals(
            listOf(PINNED, QUICK_ACCESS, RECENTLY_PLAYED, RECENT_ARTISTS, RECENT_ALBUMS, ATMOS, ARTISTS, PLAYLISTS),
            HomeLayout().rows
        )
        assertTrue(HomeSection.entries.all { HomeLayout().needs(it) })
    }

    @Test
    fun `unknown and repeated keys are ignored`() {
        val layout = HomeLayout.merge(
            listOf("hero", "shelf_from_the_future", "shelf_playlists", "shelf_playlists") +
                HomeSection.entries.map { it.key },
            setOf("shelf_from_the_future", "shelf_artists")
        )
        assertEquals(
            listOf(HERO, PLAYLISTS, PINNED, QUICK_ACCESS, RECENTLY_PLAYED, RECENT_ARTISTS, RECENT_ALBUMS, ATMOS, ARTISTS),
            layout.order
        )
        assertEquals(setOf(ARTISTS), layout.hidden)
    }

    @Test
    fun `sections missing from a stored order follow their default predecessor`() {
        // Stored by a version without Pinned, Recently played artists and Atmos.
        val stored = listOf(HERO, PLAYLISTS, RECENT_ALBUMS, QUICK_ACCESS, RECENTLY_PLAYED, ARTISTS).map { it.key }
        assertEquals(
            listOf(HERO, PINNED, PLAYLISTS, RECENT_ALBUMS, ATMOS, QUICK_ACCESS, RECENTLY_PLAYED, RECENT_ARTISTS, ARTISTS),
            HomeLayout.merge(stored, emptySet()).order
        )
    }

    @Test
    fun `the hero stays on top and rows stay below it`() {
        assertEquals(HERO, HomeLayout.merge(listOf("shelf_artists", "hero"), emptySet()).order.first())
        val layout = HomeLayout()
        assertEquals(layout, layout.moved(HERO, 3))
        assertEquals(layout, layout.moved(PINNED, 0))
        assertEquals(layout, layout.moved(PLAYLISTS, layout.order.size))
        assertFalse(layout.canMove(PINNED, 1))
        assertEquals(listOf(HERO, PLAYLISTS, PINNED), layout.moved(PLAYLISTS, 1).order.take(3))
        assertEquals(listOf(HERO, QUICK_ACCESS, PINNED), layout.moved(PINNED, 2).order.take(3))
    }

    @Test
    fun `edits survive a restart and reset leaves nothing stored`() {
        val edited = HomeLayout().moved(PLAYLISTS, 1).toggled(ATMOS)
        HomeLayouts.update(edited)
        assertEquals(edited, HomeLayouts.current.value)
        HomeLayouts.load()
        assertEquals(edited, HomeLayouts.current.value)

        HomeLayouts.reset()
        assertEquals(emptyList<String>(), Prefs.homeRowOrder)
        assertEquals(emptySet<String>(), Prefs.homeHiddenRows)
        HomeLayouts.load()
        assertEquals(HomeLayout(), HomeLayouts.current.value)
    }

    @Test
    fun `a corrupt stored order falls back to the default`() {
        Prefs.file()!!.edit().putString("home_row_order", "{not json").apply()
        HomeLayouts.load()
        assertEquals(HomeLayout(), HomeLayouts.current.value)
    }

    @Test
    fun `quick access keeps its main sources loaded when their rows are hidden`() {
        val quickOnly = HomeLayout(hidden = HomeSection.entries.toSet() - QUICK_ACCESS)
        assertEquals(
            listOf(QUICK_ACCESS, RECENTLY_PLAYED, RECENT_ALBUMS, PLAYLISTS),
            HomeSection.entries.filter(quickOnly::needs)
        )
        assertTrue(HomeSection.entries.none(quickOnly.toggled(QUICK_ACCESS)::needs))
    }

    @Test
    fun `pins keep their order per server and user`() {
        val sam = alex.copy(userId = "sam")
        val otherServer = alex.copy(serverUrl = "http://jellyfin.local:8097")
        listOf("c", "a", "b").forEach { HomePins.toggle(alex, it) }
        HomePins.toggle(sam, "a")

        assertEquals(listOf("c", "a", "b"), HomePins.ids(alex))
        assertEquals(listOf("a"), HomePins.ids(sam))
        assertEquals(emptyList<String>(), HomePins.ids(otherServer))
        assertEquals(emptyList<String>(), HomePins.ids(null))

        val before = HomePins.revision.value
        HomePins.toggle(alex, "a")
        assertTrue(HomePins.revision.value != before)
        // A new token or a trailing slash is still the same profile.
        assertEquals(listOf("c", "b"), HomePins.ids(alex.copy(serverUrl = alex.serverUrl + "/", accessToken = "new")))
        assertEquals(listOf("a"), HomePins.ids(sam))
    }
}
