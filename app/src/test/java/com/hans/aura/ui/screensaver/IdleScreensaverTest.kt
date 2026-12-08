package com.hans.aura.ui.screensaver

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.Fixtures
import com.hans.aura.data.Prefs
import com.hans.aura.data.ScreensaverContent
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.theme.AuraTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class IdleScreensaverTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<AuraApp>()
    private val state = IdleScreensaver()
    private lateinit var player: PlayerConnection
    private lateinit var behind: LifecycleOwner
    private var destination by mutableStateOf("home")
    private var menuOpen by mutableStateOf(false)
    private val backs = mutableListOf<String>()

    @After
    fun disconnect() {
        Prefs.screensaverContent = ScreensaverContent.COVER
        app.container.player.value?.teardown()
        app.container.player.value = null
    }

    @Test
    fun itIsOffUntilSwitchedOn() {
        show(enabled = false)
        idle()
        assertFalse(state.showing)
    }

    @Test
    fun itWaitsForFiveMinutesWithoutAKey() {
        show()
        advance(IdleScreensaver.IDLE_MS - 10_000)
        assertNull("the app gets its keys", press(KeyEvent.KEYCODE_DPAD_DOWN))
        advance(IdleScreensaver.IDLE_MS - 10_000)
        assertFalse(state.showing)
        advance(20_000)
        assertTrue(state.showing)
        compose.onAllNodesWithText("Song").assertCountEquals(1)
    }

    @Test
    fun itOnlyStartsWhileMusicPlays() {
        show(playing = false)
        idle()
        assertFalse(state.showing)
        compose.runOnUiThread { player.setPlaying(true) }
        advance(1_000)
        assertTrue(state.showing)
    }

    @Test
    fun theKeyThatEndsItDoesNothingElseAndFocusStays() {
        show()
        compose.onNodeWithTag("button").performSemanticsAction(SemanticsActions.RequestFocus)
        idle()
        assertEquals(true, key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(state.showing)
        assertEquals("repeat", true, key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, repeat = 1))
        assertEquals("release", true, key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
        advance(1_000)
        compose.onNodeWithTag("button").assertIsFocused()
        assertNull("next press", press(KeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun mediaAndVolumeKeysReachThePlatformAndLeaveItUp() {
        show()
        idle()
        for (code in listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_VOLUME_UP
        )) {
            assertEquals(false, key(KeyEvent.ACTION_DOWN, code))
            assertEquals(false, key(KeyEvent.ACTION_UP, code))
        }
        advance(1_000)
        assertTrue(state.showing)
    }

    @Test
    fun lyricsOnScreenStayUncovered() {
        show()
        lyrics(true)
        idle()
        assertFalse(state.showing)
        lyrics(false)
        advance(5_000)
        assertFalse("the next track's lyrics may still be loading", state.showing)
        lyrics(true)
        advance(IdleScreensaver.LYRICS_GAP_MS)
        assertFalse(state.showing)
        lyrics(false)
        advance(IdleScreensaver.LYRICS_GAP_MS + 1_000)
        assertTrue("a track without lyrics", state.showing)
        lyrics(true)
        assertFalse("a track with lyrics started underneath", state.showing)
    }

    @Test
    fun theLyricsScreensaverMayCoverLyrics() {
        Prefs.screensaverContent = ScreensaverContent.LYRICS
        show()
        lyrics(true)
        idle()
        assertTrue(state.showing)
    }

    private fun lyrics(onScreen: Boolean) {
        compose.runOnUiThread { state.lyricsOnScreen = onScreen }
        advance(100)
    }

    @Test
    fun navigationFromARemoteEndsIt() {
        show()
        idle()
        destination = "album"
        advance(1_000)
        assertFalse(state.showing)
    }

    @Test
    fun leavingTheAppEndsIt() {
        show()
        idle()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        advance(100)
        assertFalse(state.showing)
    }

    @Test
    fun theCoveredAppIsStoppedAndBackOrderSurvives() {
        show()
        menuOpen = true
        advance(100)
        assertEquals(Lifecycle.State.RESUMED, behind.lifecycle.currentState)
        idle()
        assertTrue(state.covering)
        assertEquals(Lifecycle.State.CREATED, behind.lifecycle.currentState)
        press(KeyEvent.KEYCODE_BACK)
        advance(1_000)
        assertEquals(Lifecycle.State.RESUMED, behind.lifecycle.currentState)
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(listOf("menu"), backs)
    }

    private fun show(enabled: Boolean = true, playing: Boolean = true) {
        player = app.connectPlayer(Fixtures.domainTrack("Song"), playing)
        Prefs.screensaverInApp = enabled
        compose.mainClock.autoAdvance = false
        compose.setContent {
            AuraTheme {
                BehindScreensaver(state) {
                    behind = LocalLifecycleOwner.current
                    BackHandler { backs += "screen" }
                    if (menuOpen) BackHandler { backs += "menu" }
                    Box(Modifier.size(48.dp).testTag("button").focusable())
                }
                IdleScreensaverHost(app, player, state) { destination }
            }
        }
        advance(100)
    }

    /** Past the idle time and the fade. */
    private fun idle() {
        advance(IdleScreensaver.IDLE_MS + 100)
        advance(2_000)
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms, ignoreFrameDuration = true)
        compose.waitForIdle()
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun press(code: Int): Boolean? =
        key(KeyEvent.ACTION_DOWN, code).also { key(KeyEvent.ACTION_UP, code) }

    private fun key(action: Int, code: Int, repeat: Int = 0): Boolean? =
        compose.runOnUiThread<Boolean?> { state.onKey(KeyEvent(0, 0, action, code, repeat)) }
}
