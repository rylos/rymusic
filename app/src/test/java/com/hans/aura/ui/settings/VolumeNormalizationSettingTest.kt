package com.hans.aura.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.pressKey
import com.hans.aura.data.Prefs
import com.hans.aura.model.VolumeNormalization
import com.hans.aura.ui.theme.AuraTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class VolumeNormalizationSettingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(
        ComposeUiTestConfig(inputMode = InputMode.Keyboard)
    )

    @Test
    fun dpadMovesBetweenTheChoicesAndOkStoresOne() {
        compose.setContent { AuraTheme { VolumeNormalizationSetting() } }
        val off = compose.onNodeWithText("Off")
        val track = compose.onNodeWithText("Track")
        val album = compose.onNodeWithText("Album")
        off.assertIsSelected().performSemanticsAction(SemanticsActions.RequestFocus)

        off.performKeyInput { pressKey(Key.DirectionRight) }
        track.assertIsFocused().assertIsNotSelected()
        assertEquals(VolumeNormalization.OFF, Prefs.volumeNormalization)

        track.performKeyInput { pressKey(Key.DirectionRight) }
        album.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        album.assertIsSelected().assertIsFocused()
        off.assertIsNotSelected()
        assertEquals(VolumeNormalization.ALBUM, Prefs.volumeNormalization)

        album.performKeyInput { pressKey(Key.DirectionLeft) }
        track.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        assertEquals(VolumeNormalization.TRACK, Prefs.volumeNormalization)
    }
}
