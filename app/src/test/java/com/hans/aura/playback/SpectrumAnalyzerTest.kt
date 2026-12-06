package com.hans.aura.playback

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectrumAnalyzerTest {
    private val analyzer = SpectrumAnalyzer()
    private val levels = FloatArray(analyzer.bands)

    private fun tone(hz: Float, rate: Int, amplitude: Float = 0.5f) =
        FloatArray(analyzer.windowSize) { (amplitude * sin(2 * PI * hz * it / rate)).toFloat() }

    @Test
    fun `a tone lights up the band that contains it, at any sample rate`() {
        for (rate in listOf(44_100, 48_000, 88_000)) for (hz in listOf(120f, 440f, 1_000f, 5_000f, 12_000f)) {
            SpectrumAnalyzer().analyze(tone(hz, rate), rate, 0.02f, levels)
            val loudest = levels.indices.maxBy { levels[it] }
            val low = analyzer.bandEdgeHz((loudest - 1).coerceAtLeast(0))
            val high = analyzer.bandEdgeHz(loudest + 2)
            assertTrue("$hz Hz at $rate landed in $low..$high", hz in low..high)
            assertEquals(1f, levels[loudest], 0.01f)
        }
    }

    @Test
    fun `bands are equal steps in pitch`() {
        assertEquals(SpectrumAnalyzer.LOW_HZ, analyzer.bandEdgeHz(0), 0.01f)
        assertEquals(SpectrumAnalyzer.HIGH_HZ, analyzer.bandEdgeHz(analyzer.bands), 1f)
        val ratio = analyzer.bandEdgeHz(1) / analyzer.bandEdgeHz(0)
        for (band in 1 until analyzer.bands) {
            assertEquals(ratio, analyzer.bandEdgeHz(band + 1) / analyzer.bandEdgeHz(band), 1e-3f)
        }
    }

    @Test
    fun `silence is flat`() {
        analyzer.analyze(FloatArray(analyzer.windowSize), 44_100, 0.02f, levels)
        assertTrue(levels.all { it == 0f })
    }

    @Test
    fun `a quiet passage reads lower at first and recovers slowly`() {
        analyzer.analyze(tone(1_000f, 44_100, 0.8f), 44_100, 0.02f, levels)
        val quiet = tone(1_000f, 44_100, 0.1f)
        analyzer.analyze(quiet, 44_100, 0.02f, levels)
        val atOnce = levels.max()
        assertTrue("$atOnce", atOnce in 0.3f..0.8f)
        repeat(500) { analyzer.analyze(quiet, 44_100, 0.02f, levels) }
        assertTrue(levels.max() > atOnce + 0.15f)
    }
}
