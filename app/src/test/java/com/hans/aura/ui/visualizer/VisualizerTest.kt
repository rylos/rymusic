package com.hans.aura.ui.visualizer

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.Prefs
import com.hans.aura.data.Session
import com.hans.aura.data.VisualizerStyle
import com.hans.aura.playback.AudioTap
import com.hans.aura.playback.TrackWaveform
import com.hans.aura.playback.PlaybackService
import com.hans.aura.ui.nowplaying.WavySeekBar
import com.hans.aura.ui.nowplaying.nowPlayingVisualizerAlpha
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.settings.VisualizerSettings
import com.hans.aura.ui.shell.endSession
import com.hans.aura.ui.shell.switchSession
import com.hans.aura.ui.theme.AuraTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class VisualizerTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(
        ComposeUiTestConfig(inputMode = InputMode.Keyboard)
    )
    private val app get() = ApplicationProvider.getApplicationContext<AuraApp>()

    @Test
    fun theTapIsOpenOnlyWhileALiveStyleIsOnScreen() {
        val tap = AudioTap()
        var style by mutableStateOf(VisualizerStyle.OFF)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            AuraTheme { Visualizer(style, tap, isPlaying = true, Modifier.fillMaxSize()) }
        }
        fun show(next: VisualizerStyle) {
            compose.runOnIdle { style = next }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(100)
        }
        assertFalse(tap.active)
        show(VisualizerStyle.SPECTRUM)
        assertTrue(tap.active)
        show(VisualizerStyle.WAVE)
        assertTrue(tap.active)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse("hidden app", tap.active)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(100)
        assertTrue(tap.active)
        show(VisualizerStyle.WAVEFORM)
        assertFalse(tap.active)
    }

    @Test
    fun aPausedVisualizerStopsAskingForFrames() {
        val tap = AudioTap()
        compose.setContent {
            AuraTheme { Visualizer(VisualizerStyle.SPECTRUM, tap, isPlaying = false, Modifier.fillMaxSize()) }
        }
        // Would time out while a frame loop keeps running.
        compose.waitForIdle()
    }

    @Test
    fun theSeekBarKeepsFocusAndKeysWhenTheWaveformArrives() {
        var waveform by mutableStateOf<TrackWaveform?>(null)
        val seeks = mutableListOf<Long>()
        compose.setContent {
            AuraTheme {
                WavySeekBar({ 0.4f }, isPlaying = false, waveform = waveform, onSeek = { seeks += it })
            }
        }
        val bar = compose.onNodeWithContentDescription("Playback position")
        bar.performSemanticsAction(SemanticsActions.RequestFocus)
        val bounds = bar.fetchSemanticsNode().boundsInRoot
        bar.performKeyInput { pressKey(Key.DirectionRight) }
        waveform = TrackWaveform(ByteArray(TrackWaveform.SIZE) { it.toByte() })
        compose.waitForIdle()
        bar.assertIsFocused()
        assertEquals(bounds, bar.fetchSemanticsNode().boundsInRoot)
        bar.performKeyInput { pressKey(Key.DirectionLeft) }
        assertEquals(listOf(10_000L, -10_000L), seeks)
    }

    @Test
    fun theStyleIsChosenWithTheDpadAndRemembered() {
        Prefs.init(app)
        assertEquals("off by default", VisualizerStyle.OFF, Prefs.visualizerStyle)
        compose.setContent { AuraTheme { Column { VisualizerSettings() } } }
        compose.onNodeWithText("Off").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Off").assertIsSelected().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("Spectrum").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText("Wave").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("Wave").assertIsFocused().assertIsSelected()
        Prefs.init(app)
        assertEquals(VisualizerStyle.WAVE, Prefs.visualizerStyle)
    }

    @Test
    fun anUnknownStoredStyleReadsAsOff() {
        Prefs.init(app)
        Prefs.file()!!.edit().putString("visualizer_style", "lasers").apply()
        assertEquals(VisualizerStyle.OFF, Prefs.visualizerStyle)
    }

    @Test
    fun bothWaysOutOfASessionDropTheWaveforms() {
        val alex = Session("http://example.test", "alex", "Alex", "token", "device")
        shadowOf(app).declareComponentUnbindable(android.content.ComponentName(app, PlaybackService::class.java))
        fun connection() = PlayerConnection(app, app.jellyfin) { app.jellyfin.auth.session }
        val directory = File(app.cacheDir, "waveforms")
        fun assertDrops(leave: () -> Unit) {
            app.jellyfin.auth.installSession(alex)
            directory.mkdirs()
            File(directory, "shape").writeText("x")
            compose.runOnUiThread { leave() }
            compose.waitUntil(5_000) { !directory.exists() }
        }
        assertDrops { switchSession(app, connection(), alex.copy(userId = "sam")) {} }
        assertDrops { endSession(app, connection(), "sign out", forgetServer = false) {} }
    }

    @Test
    fun theVisualizerRecedesBehindTextAndInDimMode() {
        val ambient = nowPlayingVisualizerAlpha(hudAlpha = 0f, lyricsFraction = 0f, dimFraction = 0f)
        val controls = nowPlayingVisualizerAlpha(hudAlpha = 1f, lyricsFraction = 0f, dimFraction = 0f)
        val lyrics = nowPlayingVisualizerAlpha(hudAlpha = 1f, lyricsFraction = 1f, dimFraction = 0f)
        assertTrue(ambient > controls && controls > lyrics && lyrics > 0f)
        assertEquals(ambient / 2, nowPlayingVisualizerAlpha(0f, 0f, 1f), 1e-6f)
    }
}
