package com.hans.aura.ui.nowplaying

import com.hans.aura.data.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsTimingTest {
    private val lines = listOf(0L, 5_000L, 9_000L).map { LyricLine(it, "Line $it", isSynced = true) }
    private val rows = lyricRows(lines.size, emptyList())

    private fun lit(playbackMs: Long, offsetMs: Long = 0L) =
        computeCurrentLine(lines, LyricsTiming.highlightPosition(playbackMs, offsetMs))

    private fun anchored(playbackMs: Long): Int {
        val position = LyricsTiming.highlightPosition(playbackMs, 0L) + LyricsTiming.SCROLL_LEAD_MS
        return followRow(rows, LyricCursor(computeCurrentLine(lines, position), null))
    }

    @Test
    fun aLineLightsUpJustBeforeItsStamp() {
        assertEquals(0, lit(5_000L - LyricsTiming.HIGHLIGHT_LEAD_MS - 1))
        assertEquals(1, lit(5_000L - LyricsTiming.HIGHLIGHT_LEAD_MS))
    }

    @Test
    fun theListMovesToALineBeforeItLightsUp() {
        val playback = 5_000L - LyricsTiming.HIGHLIGHT_LEAD_MS - 100
        assertEquals("still lit", 0, lit(playback))
        assertEquals("already at the anchor", rows.indexOf(LyricRow.Line(1)), anchored(playback))
        assertEquals(rows.indexOf(LyricRow.Line(0)), anchored(1_000L))
    }

    @Test
    fun theTimingCorrectionMovesEveryLine() {
        assertEquals("earlier", 1, lit(4_000L, offsetMs = 1_000L))
        assertEquals("later", 1, lit(6_000L, offsetMs = -900L))
        assertEquals(0, lit(5_500L, offsetMs = -1_000L))
        assertEquals("never before the start", -1, computeCurrentLine(lines.drop(1), LyricsTiming.highlightPosition(0L, -2_000L)))
    }
}
