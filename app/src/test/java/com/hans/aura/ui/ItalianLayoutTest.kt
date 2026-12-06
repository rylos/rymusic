package com.hans.aura.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.Fixtures
import com.hans.aura.data.ItemsResponse
import com.hans.aura.data.JellyfinItem
import com.hans.aura.data.LibraryFilter
import com.hans.aura.data.MusicSource
import com.hans.aura.data.MusicSources
import com.hans.aura.data.Session
import com.hans.aura.model.Album
import com.hans.aura.model.Track
import com.hans.aura.playback.PlaybackService
import com.hans.aura.ui.collection.CollectionScreen
import com.hans.aura.ui.nowplaying.NowPlayingTopRow
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.queue.QueueScreen
import com.hans.aura.ui.shell.NavigationRailLayout
import com.hans.aura.ui.shell.RailDestination
import com.hans.aura.ui.theme.AuraTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** The rows with the least spare width must show every Italian label whole, on one line. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "it-rIT-w960dp-h540dp-land")
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths
class ItalianLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<AuraApp>()

    @After
    fun tearDown() {
        MusicSources.reset()
        app.jellyfin.auth.clear()
    }

    @Test
    fun queueHeaderFitsWithItsLongestLabels() {
        val player = player()
        val tracks = (1..100).map { Fixtures.domainTrack("Track $it") }
        player.set<Boolean>("_queueReady", true)
        player.set<List<Track>>("_queue", tracks)
        player.set<List<IndexedValue<Track>>>("_playOrder", tracks.withIndex().toList())
        player.set("_smartShuffle", true)
        player.set("_repeatMode", Player.REPEAT_MODE_ALL)
        show(showRail = true) { QueueScreen(player, onBack = {}) }

        listOf(
            "Coda · 100", "Casuale: no", "Normale", "Ripeti tutti", "Svuota (99)",
            "Timer: no", "Salva coda", "Indietro"
        ).forEach(::assertWhole)

        compose.runOnIdle { player.startSleepTimer(60 * 60) }
        compose.waitUntil(5_000) { player.sleepRemaining.value != null }
        assertWhole("Indietro")
        player.cancelSleepTimer()
    }

    @Test
    fun albumActionsFit() {
        app.jellyfin.auth.save(Session("http://127.0.0.1:9/", "user", "test", "token", "device"))
        val base = requireNotNull(MusicSources.current)
        MusicSources.install(object : MusicSource by base {
            override val id = "italian-layout-test"
            override suspend fun browse(query: LibraryFilter.ItemsQuery, cachePrefix: String?) = ItemsResponse()
            override suspend fun cached(prefix: String): List<JellyfinItem>? = null
            override fun cache(prefix: String, items: List<JellyfinItem>) {}
            override suspend fun item(itemId: String): JellyfinItem? = null
            override suspend fun albumBio(itemId: String): String? = null
            override suspend fun atmosAlbumIds(): Set<String> = emptySet()
        })
        val player = player()
        show(showRail = true) {
            CollectionScreen(app = app, collection = Album(id = "a", name = "Album"), player = player, onBack = {})
        }

        listOf("Riproduci", "Casuale", "Radio", "Indietro").forEach(::assertWhole)
    }

    @Test
    fun nowPlayingTopRowFits() {
        show(showRail = false) {
            NowPlayingTopRow(
                visible = true,
                lyricsMode = true,
                item = Fixtures.domainTrack("Track"),
                onBack = {},
                onOpenQueue = {},
                onFindLyrics = {},
                onToggleLyrics = {}
            )
        }

        listOf("Indietro", "Coda", "Aggiungi a playlist", "Cerca testo", "Brano").forEach(::assertWhole)
    }

    private fun player(): PlayerConnection {
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        return PlayerConnection(app, app.jellyfin) { app.jellyfin.auth.session }
    }

    private fun <T> PlayerConnection.set(field: String, value: T) {
        ReflectionHelpers.getField<MutableStateFlow<T>>(this, field).value = value
    }

    private fun show(showRail: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            AuraTheme {
                NavigationRailLayout(showRail, RailDestination.Home, playback = null, onSelect = {}) { content() }
            }
        }
    }

    private fun assertWhole(label: String) {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label).assertIsDisplayed()
        compose.onNodeWithText(label, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        assertEquals("$label wraps", 1, layout.lineCount)
        assertFalse("$label is cut off", layout.hasVisualOverflow || layout.isLineEllipsized(0))
    }
}
