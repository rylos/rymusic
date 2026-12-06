package com.hans.aura

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.w3c.dom.Element

/** Every translation must cover the English strings, with the same format arguments. */
@RunWith(RobolectricTestRunner::class)
class TranslationsTest {
    private val app = ApplicationProvider.getApplicationContext<AuraApp>()

    @Test
    fun `Italian has exactly the translatable keys`() {
        assertEquals(read("values").keys.sorted(), read("values-it").keys.sorted())
    }

    @Test
    fun `Italian uses the same format arguments`() {
        val italian = read("values-it")
        read("values").forEach { (key, english) ->
            val expected = formatArgs(english.getValue(english.keys.last()))
            (english + italian.getValue(key).mapKeys { "it ${it.key}" }).forEach { (variant, text) ->
                assertEquals("$key ($variant)", expected, formatArgs(text))
            }
        }
    }

    @Test
    fun `both languages resolve and format`() {
        val english = localized("en-US")
        val italian = localized("it-IT")
        assertEquals("Library", english.getString(R.string.rail_library))
        assertEquals("Libreria", italian.getString(R.string.rail_library))
        assertEquals("Vai all'album", italian.getString(R.string.menu_view_album))
        assertEquals("1 track", english.resources.getQuantityString(R.plurals.track_count, 1, 1))
        assertEquals("2 tracks", english.resources.getQuantityString(R.plurals.track_count, 2, 2))
        assertEquals("1 brano", italian.resources.getQuantityString(R.plurals.track_count, 1, 1))
        assertEquals("2 brani", italian.resources.getQuantityString(R.plurals.track_count, 2, 2))
        // A language Aura does not ship falls back to English.
        assertEquals("Back", localized("de-DE").getString(R.string.action_back))
    }

    private fun localized(tag: String): Context = app.createConfigurationContext(
        Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
    )

    /** Resource key to its texts: one for a string, one per quantity for a plural. */
    private fun read(folder: String): Map<String, Map<String, String>> {
        val file = File("src/main/res/$folder/strings.xml")
        assertTrue("$file not found", file.isFile)
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        return root.elements()
            .filter { it.getAttribute("translatable") != "false" }
            .associate { node ->
                val texts = if (node.tagName == "plurals") {
                    node.elements().associate { it.getAttribute("quantity") to it.textContent }
                } else {
                    mapOf("text" to node.textContent)
                }
                "${node.tagName}/${node.getAttribute("name")}" to texts
            }
    }

    private fun Element.elements(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun formatArgs(text: String): List<String> =
        Regex("""%(\d+\$)?[a-z]""").findAll(text).map { it.value }.sorted().toList()
}
