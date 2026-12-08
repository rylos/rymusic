package com.hans.aura.ui.screensaver

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.Fixtures
import com.hans.aura.data.MusicSource
import com.hans.aura.data.MusicSources
import com.hans.aura.data.Prefs
import com.hans.aura.data.ScreensaverContent
import com.hans.aura.data.Session
import com.hans.aura.data.TimedLyricLine
import com.hans.aura.data.VisualizerStyle
import com.hans.aura.ui.settings.ScreensaverSettings
import com.hans.aura.ui.shell.endSession
import com.hans.aura.ui.shell.switchSession
import com.hans.aura.ui.theme.AuraTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class ScreensaverScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<AuraApp>()

    @After
    fun disconnect() {
        app.container.player.value?.teardown()
        app.container.player.value = null
    }

    @Test
    fun theCoverStandsInForWhatATrackDoesNotHave() {
        val cover = ScreensaverContent.COVER
        val lyrics = ScreensaverContent.LYRICS
        val visualizer = ScreensaverContent.VISUALIZER
        assertEquals(cover, availableContent(cover, hasSyncedLyrics = true, bitstream = false))
        assertEquals(lyrics, availableContent(lyrics, hasSyncedLyrics = true, bitstream = true))
        assertEquals(cover, availableContent(lyrics, hasSyncedLyrics = false, bitstream = false))
        assertEquals(visualizer, availableContent(visualizer, hasSyncedLyrics = false, bitstream = false))
        assertEquals(cover, availableContent(visualizer, hasSyncedLyrics = true, bitstream = true))
    }

    @Test
    fun theVisualizerAlwaysGetsAStyleThatDraws() {
        assertEquals(VisualizerStyle.SPECTRUM, screensaverVisualizer(VisualizerStyle.SPECTRUM))
        for (style in VisualizerStyle.entries - VisualizerStyle.SPECTRUM) {
            assertEquals(VisualizerStyle.WAVE, screensaverVisualizer(style))
        }
    }

    @Test
    fun theDriftCrossesTheWholeRangeWithoutJumps() {
        val steps = (0..DRIFT_X_MS step 100).map { driftFraction(it, DRIFT_X_MS) }
        assertEquals(0f, steps.min(), 1e-3f)
        assertEquals(1f, steps.max(), 1e-3f)
        assertTrue(steps.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < 1e-3f })
    }

    @Test
    fun unknownStoredContentReadsAsTheCoverAndInAppIsOff() {
        Prefs.init(app)
        assertFalse(Prefs.screensaverInApp)
        Prefs.file()!!.edit().putString("screensaver_content", "gone").commit()
        assertEquals(ScreensaverContent.COVER, Prefs.screensaverContent)
    }

    @Test
    fun withoutAConnectionThereIsAClockAndNoServiceIsStarted() {
        app.jellyfin.auth.installSession(Session("http://example.test", "user", "test", "token", "device"))
        show()
        assertClock()
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(shadowOf(app).boundServiceConnections.isEmpty())
    }

    @Test
    fun signingOutLeavesNothingOfTheSessionOnScreen() {
        val player = app.connectPlayer(Fixtures.domainTrack("Private Song"), playing = true)
        show()
        compose.onAllNodesWithText("Private Song").assertCountEquals(1)
        compose.runOnUiThread { endSession(app, player, "sign out", forgetServer = true) {} }
        settle()
        compose.onAllNodesWithText("Private Song").assertCountEquals(0)
        assertClock()
    }

    @Test
    fun switchingProfilesLeavesNothingOfTheFormerOneOnScreen() {
        val player = app.connectPlayer(Fixtures.domainTrack("Private Song"), playing = true)
        show()
        compose.runOnUiThread {
            switchSession(app, player, Session("http://example.test", "other", "other", "t2", "device")) {}
        }
        settle()
        assertNull(app.container.player.value)
        compose.onAllNodesWithText("Private Song").assertCountEquals(0)
        assertClock()
    }

    @Test
    fun aTrackWithoutASessionIsNotShown() {
        app.connectPlayer(Fixtures.domainTrack("Private Song"), playing = true)
        app.jellyfin.auth.clearSession()
        show()
        compose.onAllNodesWithText("Private Song").assertCountEquals(0)
        assertClock()
    }

    @Test
    fun aShortPauseKeepsTheTrackAndALongOneBringsTheClock() {
        val player = app.connectPlayer(Fixtures.domainTrack("Song"), playing = true)
        show()
        compose.runOnUiThread { player.setPlaying(false) }
        settle()
        compose.onAllNodesWithText("Song").assertCountEquals(1)
        compose.mainClock.advanceTimeBy(PAUSE_GRACE_MS)
        settle()
        compose.onAllNodesWithText("Song").assertCountEquals(0)
        compose.runOnUiThread { player.setPlaying(true) }
        settle()
        compose.onAllNodesWithText("Song").assertCountEquals(1)
    }

    @Test
    fun lyricsReplaceTheCoverOnlyForTracksThatHaveThem() {
        val player = app.connectPlayer(Fixtures.domainTrack("Sung"), playing = true)
        Prefs.screensaverContent = ScreensaverContent.LYRICS
        val original = requireNotNull(MusicSources.current)
        MusicSources.install(object : MusicSource by original {
            override suspend fun lyricsTimed(itemId: String) =
                if (itemId == "Sung") listOf(TimedLyricLine(0, "First line")) else awaitCancellation()
        })
        try {
            show()
            compose.onAllNodesWithText("First line").assertCountEquals(1)
            compose.onAllNodesWithText("Sung").assertCountEquals(0)
            compose.runOnUiThread { player.setTrack(Fixtures.domainTrack("Other")) }
            settle()
            compose.onAllNodesWithText("First line").assertCountEquals(0)
            compose.onAllNodesWithText("Other").assertCountEquals(1)
        } finally {
            MusicSources.install(original)
        }
    }

    @Test
    fun aLongTitleStaysAboveTheVisualizer() {
        val title = "A title that is long enough to need two lines ".repeat(3)
        app.connectPlayer(Fixtures.domainTrack(title), playing = true)
        Prefs.screensaverContent = ScreensaverContent.VISUALIZER
        show()
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        // A whole period of the vertical drift, down and up again.
        repeat(10) {
            val bottom = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot.bottom
            assertTrue("$bottom", bottom <= screen.height * TITLE_BAND)
            SystemClock.sleep(DRIFT_Y_MS / 10)
            settle()
        }
    }

    @Test
    fun theSettingsAreRemembered() {
        Prefs.init(app)
        compose.setContent { AuraTheme { ScreensaverSettings() } }
        compose.onNodeWithText("Cover").assertIsSelected()
        compose.onNodeWithText("Lyrics").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Lyrics").assertIsSelected()
        compose.onNodeWithText("Also inside Aura").performSemanticsAction(SemanticsActions.OnClick)
        Prefs.init(app)
        assertEquals(ScreensaverContent.LYRICS, Prefs.screensaverContent)
        assertTrue(Prefs.screensaverInApp)
    }

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent { AuraTheme { ScreensaverScreen(app) } }
        settle()
    }

    private fun settle() = compose.mainClock.advanceTimeBy(500)

    private fun assertClock() {
        compose.onNode(hasText(":", substring = true)).assertExists()
    }
}
