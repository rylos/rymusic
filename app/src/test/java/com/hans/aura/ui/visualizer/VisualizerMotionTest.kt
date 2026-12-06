package com.hans.aura.ui.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualizerMotionTest {
    private val frame = 0.02f

    @Test
    fun `bars rise within a few frames, fall slower, and leave a peak behind`() {
        val bars = SpectrumMotion(2)
        val loud = floatArrayOf(1f, 0f)
        repeat(4) { bars.step(loud, frame) }
        assertTrue(bars.levels[0] > 0.9f)
        assertEquals(0f, bars.levels[1], 0f)

        val top = bars.levels[0]
        repeat(4) { bars.step(null, frame) }
        assertTrue("falls slower than it rises", bars.levels[0] in 0.5f..0.98f)
        repeat(14) { bars.step(null, frame) }
        assertEquals("the peak hangs while the bar drops", top, bars.peaks[0], 0.01f)
        assertTrue(bars.levels[0] < top - 0.3f)
    }

    @Test
    fun `both styles come to rest after the music stops`() {
        val bars = SpectrumMotion(64)
        val waves = WaveMotion()
        val music = FloatArray(64) { 0.7f }
        repeat(50) { bars.step(music, frame); waves.step(music, frame) }
        assertFalse(bars.settled)
        assertFalse(waves.settled)
        assertTrue(waves.presence() > 0.9f)

        repeat(200) { bars.step(null, frame); waves.step(null, frame) }
        assertTrue(bars.settled)
        assertTrue(waves.settled)
        assertTrue(waves.presence() < 0.02f)
    }

    @Test
    fun `wave crests stay on the canvas and swell with the bass`() {
        val waves = WaveMotion()
        val quiet = FloatArray(64) { 0.1f }
        val bass = FloatArray(64) { if (it < 14) 1f else 0.1f }
        fun height() = (0..100).maxOf { waves.crest(1, it / 100f) }
        repeat(50) { waves.step(quiet, frame) }
        val calm = height()
        repeat(10) { waves.step(bass, frame) }
        assertTrue(height() > calm * 2)
        repeat(100) { waves.step(FloatArray(64) { 1f }, frame) }
        for (layer in 0 until waves.layers) for (x in 0..100) {
            assertTrue(waves.crest(layer, x / 100f) in 0f..1f)
        }
    }
}
