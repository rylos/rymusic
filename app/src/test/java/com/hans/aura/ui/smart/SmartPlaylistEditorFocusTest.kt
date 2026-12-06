package com.hans.aura.ui.smart

import androidx.activity.ComponentActivity
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.Prefs
import com.hans.aura.data.Session
import com.hans.aura.data.SmartField
import com.hans.aura.data.SmartPlaylist
import com.hans.aura.data.SmartRule
import com.hans.aura.data.SmartRules
import com.hans.aura.ui.common.FocusHandoffHost
import com.hans.aura.ui.theme.AuraTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Drives the editor with D-pad keys only, always from the node that has focus. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class SmartPlaylistEditorFocusTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val app = ApplicationProvider.getApplicationContext<AuraApp>()
    private val store get() = app.container.smartPlaylists
    private var closed = 0

    @Before
    fun setUp() {
        app.jellyfin.auth.installSession(Session("http://localhost:1", "editor", "Test", "token", "device"))
        Prefs.libraryIndex = true
    }

    @After
    fun tearDown() {
        Prefs.libraryIndex = false
        app.container.libraryIndex.reset()
        app.jellyfin.auth.clear()
    }

    private fun open(id: String = "") = compose.setContent {
        AuraTheme {
            FocusHandoffHost { SmartPlaylistEditorScreen(app, id, onBack = { closed++ }, initialFocus = true) }
        }
    }

    private fun focused(): SemanticsNodeInteraction = compose.onNode(isFocused())
    private fun press(key: Key) {
        focused().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }
    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }
    private fun assertFocus(text: String) {
        compose.waitForIdle()
        compose.onNode(isFocused()).assert(hasText(text).or(hasContentDescription(text)))
    }
    private fun SemanticsNodeInteraction.assert(matcher: androidx.compose.ui.test.SemanticsMatcher) {
        assertTrue("focus is on ${fetchSemanticsNode().config}", matcher.matches(fetchSemanticsNode()))
    }

    private fun smart(vararg rules: SmartRule) =
        SmartPlaylist("smart:test", "Test", SmartRules(rules.toList())).also(store::save)

    @Test
    fun `a playlist is made without typing`() {
        open()
        assertFocus("All rules")
        press(Key.DirectionCenter)
        assertFocus("Any rule")
        press(Key.DirectionDown)
        assertFocus("Add rule")
        press(Key.DirectionCenter)
        assertFocus("Genre")
        repeat(SmartField.NOT_PLAYED_FOR.ordinal) { press(Key.DirectionDown) }
        assertFocus("Not played for")
        press(Key.DirectionCenter)
        assertFocus("Less, 90 days")
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        assertFocus("More, 120 days")
        compose.onNodeWithText("Save").performSemanticsAction(SemanticsActions.RequestFocus)
        press(Key.DirectionCenter)

        assertEquals(1, closed)
        val saved = store.all().last()
        assertEquals("My smart playlist", saved.name)
        assertEquals(SmartRules(listOf(SmartRule(SmartField.NOT_PLAYED_FOR, from = 120)), matchAll = false), saved.rules)
    }

    @Test
    fun `down leads from the name through every row to save`() {
        smart(SmartRule(SmartField.FAVORITE), SmartRule(SmartField.ADDED_WITHIN, from = 30))
        open("smart:test")
        press(Key.DirectionUp)
        assertFocus("Test")
        press(Key.DirectionDown)
        assertFocus("All rules")
        val rows = listOf("Remove", "Less, 30 days", "Add rule", "Random", "Less, 100 tracks", "Save")
        rows.forEach {
            press(Key.DirectionDown)
            assertFocus(it)
        }
        rows.dropLast(1).reversed().forEach {
            press(Key.DirectionUp)
            assertFocus(it)
        }
    }

    @Test
    fun `removing a rule moves focus to its neighbour and then to add`() {
        smart(SmartRule(SmartField.FAVORITE), SmartRule(SmartField.NEVER_PLAYED))
        open("smart:test")
        press(Key.DirectionDown)
        assertFocus("Remove")
        press(Key.DirectionCenter)
        compose.onNodeWithText("Is a favourite").assertDoesNotExist()
        assertFocus("Remove")
        press(Key.DirectionCenter)
        assertFocus("Add rule")
    }

    @Test
    fun `a dismissed list returns focus and keeps the value`() {
        open()
        val order = compose.onNodeWithText("Random")
        order.performSemanticsAction(SemanticsActions.RequestFocus)
        press(Key.DirectionCenter)
        press(Key.DirectionDown)
        assertFocus("Recently added")
        press(Key.DirectionRight)
        assertFocus("Recently added")
        back()
        assertFocus("Random")
        assertEquals(0, closed)
        press(Key.DirectionCenter)
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        assertFocus("Recently added")
    }

    @Test
    fun `an empty genre list can be left again`() {
        open()
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        press(Key.DirectionCenter)
        assertFocus("Cancel")
        press(Key.DirectionCenter)
        assertFocus("Add rule")
    }

    @Test
    fun `back asks before it throws changes away`() {
        smart()
        open("smart:test")
        press(Key.DirectionCenter)
        back()
        assertFocus("Keep editing")
        press(Key.DirectionCenter)
        assertEquals(0, closed)
        assertFocus("Cancel")
        press(Key.DirectionCenter)
        press(Key.DirectionRight)
        assertFocus("Discard")
        press(Key.DirectionCenter)
        assertEquals(1, closed)
        assertTrue("nothing was saved", store.find("smart:test")!!.rules.matchAll)
    }

    @Test
    fun `back without changes just leaves`() {
        smart()
        open("smart:test")
        back()
        assertEquals(1, closed)
    }

    @Test
    fun `the index is offered first when it is off`() {
        Prefs.libraryIndex = false
        open()
        assertFocus("Turn on")
        assertFalse(Prefs.libraryIndex)
        press(Key.DirectionCenter)
        assertTrue(Prefs.libraryIndex)
        assertFocus("All rules")
    }

    @Test
    fun `left and right jump letters`() {
        val names = listOf("Abba", "Air", "Björk", "Blur", "Cure")
        assertEquals(2, letterJump(names, 0, forward = true))
        assertEquals(4, letterJump(names, 3, forward = true))
        assertEquals(4, letterJump(names, 4, forward = true))
        assertEquals(2, letterJump(names, 4, forward = false))
        assertEquals(2, letterJump(names, 3, forward = false))
        assertEquals(0, letterJump(names, 2, forward = false))
        assertEquals(0, letterJump(names, 0, forward = false))
    }

    @Test
    fun `steppers stay in range`() {
        val years = SmartRule(SmartField.YEARS, from = 2000, to = 2000)
        assertEquals(years.copy(from = 2001, to = 2001), SmartPlaylistEditorViewModel.stepFirstYear(years, 1))
        assertEquals(years.copy(from = 1999, to = 1999), SmartPlaylistEditorViewModel.stepLastYear(years, -1))
        assertEquals(1, SmartPlaylistEditorViewModel.step(SmartRule(SmartField.PLAYED_AT_LEAST, from = 1), -5).from)
        assertEquals(1, SmartPlaylistEditorViewModel.step(SmartRule(SmartField.ADDED_WITHIN, from = 1), -1).from)
        assertEquals(1000, SmartPlaylistEditorViewModel.step(SmartPlaylistEditorViewModel.LIMITS, 1000, 1))
    }
}
