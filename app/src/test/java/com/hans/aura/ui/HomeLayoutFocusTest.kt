package com.hans.aura.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.AtmosFilter
import com.hans.aura.data.HomeLayout
import com.hans.aura.data.HomeLayouts
import com.hans.aura.data.HomePins
import com.hans.aura.data.HomeSection
import com.hans.aura.data.ItemsResponse
import com.hans.aura.data.JellyfinItem
import com.hans.aura.data.LibraryCache
import com.hans.aura.data.LibraryFilter
import com.hans.aura.data.LibraryRef
import com.hans.aura.data.MusicSource
import com.hans.aura.data.MusicSources
import com.hans.aura.data.Session
import com.hans.aura.playback.PlaybackService
import com.hans.aura.ui.common.ContextMenuHost
import com.hans.aura.ui.theme.AuraTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Where D-pad focus lands when the Home layout or the pins change, in the real shell. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class HomeLayoutFocusTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(
        ComposeUiTestConfig(inputMode = InputMode.Keyboard)
    )

    private val app = ApplicationProvider.getApplicationContext<AuraApp>()
    private val session = Session("http://localhost", "home-layout-user", "Test", "token", "device")
    private val homeList get() = compose.onAllNodes(hasScrollToIndexAction()).onFirst()

    @Before
    fun setUp() {
        AtmosFilter.setEnabled(false)
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        LibraryCache.clear()
        HomeLayouts.reset()
        app.jellyfin.auth.installSession(session)
        val base = requireNotNull(MusicSources.current)
        fun items(name: String, type: String, count: Int) =
            (1..count).map { JellyfinItem(id = "$name$it", name = "$name $it", type = type) }
        MusicSources.install(object : MusicSource by base {
            override val id = "home-layout-test"
            override val hasPlayHistory = false
            override suspend fun refreshLibraryList() = emptyList<LibraryRef>()
            override suspend fun atmosAlbumIds(): Set<String> = emptySet()
            override suspend fun similarArtists(artistId: String, limit: Int) = emptyList<JellyfinItem>()
            override suspend fun artistAlbums(artistId: String, limit: Int) = emptyList<JellyfinItem>()
            override suspend fun artistTopTracks(artistId: String, limit: Int) = emptyList<JellyfinItem>()
            override suspend fun item(itemId: String): JellyfinItem? = null
            override suspend fun artists(sortBy: String, sortOrder: String, limit: Int, startIndex: Int) =
                ItemsResponse(items = items("Artist", "MusicArtist", 12))

            // Six albums and two playlists fill quick access, so artists appear once on Home.
            override suspend fun browse(query: LibraryFilter.ItemsQuery, cachePrefix: String?): ItemsResponse =
                when (query.includeItemTypes) {
                    "MusicAlbum" -> ItemsResponse(items = items("Album", "MusicAlbum", 6))
                    "Playlist" -> ItemsResponse(items = items("List", "Playlist", 2)
                        .filter { query.ids == null || it.id in query.ids!!.split(",") })
                    else -> ItemsResponse()
                }
        })
    }

    @After
    fun tearDown() {
        ContextMenuHost.close()
        HomePins.ids(session).forEach { HomePins.toggle(session, it) }
        HomeLayouts.reset()
        MusicSources.reset()
        LibraryCache.clear()
        app.jellyfin.auth.clear()
    }

    private fun renderHome(waitFor: String = "Album 1") {
        compose.setContent { AuraTheme { AppRoot() } }
        waitForText(waitFor)
        compose.waitForIdle()
    }

    private fun waitForText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun rail(destination: String) = compose.onNodeWithContentDescription(destination)

    private fun focusArtist(): SemanticsNodeInteraction {
        homeList.performScrollToNode(hasText("Artist 3"))
        return compose.onNodeWithText("Artist 3").also {
            it.requestFocus()
            it.assertIsFocused()
        }
    }

    /** Leaves for Settings through the rail, edits the layout there and comes back. */
    private fun editLayoutInSettings(edit: (HomeLayout) -> HomeLayout) {
        rail("Settings").requestFocus()
        rail("Settings").performKeyInput { pressKey(Key.DirectionCenter) }
        waitForText("Signed in as")
        compose.runOnIdle { HomeLayouts.update(edit(HomeLayouts.current.value)) }
        rail("Home").requestFocus()
        rail("Home").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Signed in as", substring = true).fetchSemanticsNodes().isEmpty()
        }
        compose.waitForIdle()
    }

    private fun hold(node: SemanticsNodeInteraction) {
        node.performKeyInput { keyDown(Key.DirectionCenter) }
        compose.mainClock.advanceTimeBy(600)
        compose.onNode(isFocused()).performKeyInput { keyUp(Key.DirectionCenter) }
        compose.waitForIdle()
    }

    /** Chooses a context-menu action with the remote. */
    private fun choose(action: String) {
        compose.onNode(hasText(action) and isFocusable()).requestFocus()
        compose.onNode(hasText(action) and isFocusable()).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
    }

    private fun assertContentFocused(vararg names: String) {
        val focused = compose.onNode(isFocused())
        assertTrue("focus must be on one of ${names.toList()}",
            compose.onAllNodes(isFocused() and names.map { hasText(it) }.reduce { a, b -> a or b })
                .fetchSemanticsNodes().size == 1)
        focused.assertIsDisplayed()
    }

    @Test
    fun tabReturnKeepsTheFocusedRowInPlaceAfterAReorder() {
        renderHome()
        val before = focusArtist().getUnclippedBoundsInRoot().top
        editLayoutInSettings { it.moved(HomeSection.ARTISTS, 3).moved(HomeSection.PLAYLISTS, 1) }

        compose.onNodeWithText("Artist 3").assertIsDisplayed()
        assertEquals(before.value, compose.onNodeWithText("Artist 3").getUnclippedBoundsInRoot().top.value, 1f)
    }

    @Test
    fun tabReturnStartsFromTheTopWhenTheFocusedRowWasHidden() {
        renderHome()
        focusArtist()
        editLayoutInSettings { it.toggled(HomeSection.ARTISTS) }

        compose.onNodeWithText("Artist 3").assertDoesNotExist()
        rail("Home").performKeyInput { pressKey(Key.DirectionRight) }
        assertContentFocused("Album 1", "Album 2", "Album 3", "List 1", "List 2")
    }

    @Test
    fun backRestoresTheCardAfterItsRowMoved() {
        renderHome()
        focusArtist().performKeyInput { pressKey(Key.DirectionCenter) }
        waitForText("Radio")
        compose.runOnIdle { HomeLayouts.update(HomeLayout().moved(HomeSection.ARTISTS, 1)) }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNode(hasText("Artist 3") and isFocusable()).assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun backFocusesTheTopRowWhenTheCardsRowWasHidden() {
        renderHome()
        focusArtist().performKeyInput { pressKey(Key.DirectionCenter) }
        waitForText("Radio")
        compose.runOnIdle { HomeLayouts.update(HomeLayout().toggled(HomeSection.ARTISTS)) }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertContentFocused("Album 1")
    }

    @Test
    fun unpinningHandsFocusToTheNextCardThenToTheNextRow() {
        HomePins.toggle(session, "List1")
        HomePins.toggle(session, "List2")
        renderHome("Pinned")
        waitForText("List 2")
        // The Pinned row leads, so its cards come first in the tree.
        fun card(name: String) = compose.onAllNodes(hasText(name) and isFocusable()).onFirst()
        card("List 1").requestFocus()
        hold(card("List 1"))
        choose("Unpin from Home")
        assertEquals(listOf("List2"), HomePins.ids(session))
        card("List 2").assertIsFocused()
        compose.onNodeWithText("Pinned").assertIsDisplayed()

        hold(card("List 2"))
        choose("Unpin from Home")
        compose.onNodeWithText("Pinned").assertDoesNotExist()
        assertContentFocused("Album 1", "Album 2", "Album 3", "List 1", "List 2")
    }

    @Test
    fun pinningFromAPlaylistMenuAddsThePinnedRowAndKeepsFocus() {
        renderHome()
        homeList.performScrollToNode(hasText("Playlists"))
        val card = compose.onAllNodes(hasText("List 1") and isFocusable())
            .let { it[it.fetchSemanticsNodes().lastIndex] }
        card.requestFocus()
        hold(card)
        choose("Pin to Home")
        assertEquals(listOf("List1"), HomePins.ids(session))
        assertContentFocused("List 1")
        homeList.performScrollToNode(hasText("Pinned"))
        compose.onNodeWithText("Pinned").assertIsDisplayed()
    }

    @Test
    fun aHomeWithEveryRowHiddenOffersAWayToSettings() {
        HomeLayouts.update(HomeLayout(hidden = HomeSection.entries.toSet()))
        renderHome("Nothing to show on Home")
        rail("Home").requestFocus()
        rail("Home").performKeyInput { pressKey(Key.DirectionRight) }
        val button = compose.onNode(hasText("Open Settings") and isFocusable())
        button.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        waitForText("Signed in as")
        compose.waitForIdle()
        assertEquals("something must hold focus", 1, compose.onAllNodes(isFocused()).fetchSemanticsNodes().size)
    }

    @Test
    fun settingsMovesHidesAndResetsRowsWithTheRemote() {
        renderHome()
        rail("Settings").performClick()
        waitForText("Signed in as")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Quick access"))
        val row = compose.onNode(hasText("Quick access") and isFocusable())
        row.requestFocus()
        hold(row)
        compose.onNode(hasText("Move up") and isFocusable()).assertIsFocused()
        choose("Move down")
        assertEquals(HomeSection.QUICK_ACCESS, HomeLayouts.current.value.order[3])
        row.assertIsFocused().assertIsDisplayed()

        row.performKeyInput { pressKey(Key.DirectionCenter) }
        assertEquals(setOf(HomeSection.QUICK_ACCESS), HomeLayouts.current.value.hidden)
        row.assertIsFocused()

        compose.onNodeWithText("Reset to default").requestFocus()
        compose.onNodeWithText("Reset to default").performKeyInput { pressKey(Key.DirectionCenter) }
        assertEquals(HomeLayout(), HomeLayouts.current.value)
    }
}
