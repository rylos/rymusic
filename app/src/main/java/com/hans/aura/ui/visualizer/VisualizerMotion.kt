package com.hans.aura.ui.visualizer

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Share of the remaining distance covered in [seconds] by an exponential approach. */
private fun approach(seconds: Float, timeConstant: Float): Float = 1f - exp(-seconds / timeConstant)

/**
 * Meter ballistics for the bars: levels jump up and fall back under gravity,
 * and each bar leaves a peak marker that hangs for a moment before dropping.
 */
internal class SpectrumMotion(bands: Int) {
    val levels = FloatArray(bands)
    val peaks = FloatArray(bands)
    private val fall = FloatArray(bands)
    private val peakFall = FloatArray(bands)
    private val hold = FloatArray(bands)

    /** True once every bar and marker lies on the floor. */
    var settled = true
        private set

    /** Moves towards [targets], or towards rest when [targets] is null. */
    fun step(targets: FloatArray?, seconds: Float) {
        val rise = approach(seconds, ATTACK_SECONDS)
        var moving = false
        for (i in levels.indices) {
            val target = targets?.get(i) ?: 0f
            if (target >= levels[i]) {
                levels[i] += (target - levels[i]) * rise
                fall[i] = 0f
            } else {
                fall[i] += GRAVITY * seconds
                levels[i] = (levels[i] - fall[i] * seconds).coerceAtLeast(target)
            }
            if (levels[i] >= peaks[i]) {
                peaks[i] = levels[i]
                hold[i] = PEAK_HOLD_SECONDS
                peakFall[i] = 0f
            } else if (hold[i] > 0f) {
                hold[i] -= seconds
            } else {
                peakFall[i] += PEAK_GRAVITY * seconds
                peaks[i] = (peaks[i] - peakFall[i] * seconds).coerceAtLeast(levels[i])
            }
            if (peaks[i] > REST || levels[i] > REST) moving = true
        }
        settled = !moving
    }

    private companion object {
        const val ATTACK_SECONDS = 0.022f
        const val GRAVITY = 5.5f
        const val PEAK_GRAVITY = 2.2f
        const val PEAK_HOLD_SECONDS = 0.45f
        const val REST = 0.002f
    }
}

/**
 * Layered waves. Each layer swells with its own part of the spectrum, and the
 * whole sea drifts faster as the music gets louder. Phases are integrated, so a
 * change of speed never makes a wave jump.
 */
internal class WaveMotion(val layers: Int = 4) {
    private val energy = FloatArray(layers)
    private val phase = FloatArray(layers)
    private var level = 0f

    var settled = true
        private set

    fun step(bands: FloatArray?, seconds: Float) {
        level = follow(level, bands?.let { average(it, 0f, 1f) } ?: 0f, seconds)
        var moving = level > REST
        for (layer in 0 until layers) {
            // Back to front: everything, bass, mids, treble.
            val target = if (bands == null) 0f else when (layer) {
                0 -> level
                1 -> average(bands, 0f, 0.22f)
                2 -> average(bands, 0.25f, 0.65f)
                else -> average(bands, 0.65f, 1f)
            }
            energy[layer] = follow(energy[layer], target, seconds)
            phase[layer] += seconds * (DRIFT * minOf(1f, level * 8f) + SURGE * level) * (1f + 0.23f * layer)
            if (energy[layer] > REST) moving = true
        }
        settled = !moving
    }

    private fun follow(current: Float, target: Float, seconds: Float): Float =
        current + (target - current) *
            approach(seconds, if (target > current) ATTACK_SECONDS else RELEASE_SECONDS)

    /** Height of [layer]'s crest at [x] (0..1 across the screen), 0..1 of the canvas. */
    fun crest(layer: Int, x: Float): Float {
        val e = energy[layer]
        val turn = (2 * PI).toFloat()
        val p = phase[layer] * if (layer % 2 == 0) 1f else -1f
        val shape = 0.55f * sin(turn * (x * (0.9f + 0.35f * layer) + p) + layer * 1.7f) +
            0.30f * sin(turn * (x * (1.9f + 0.45f * layer) - p * 0.7f) + layer * 0.9f) +
            0.15f * sin(turn * (x * (3.7f + 0.30f * layer) + p * 1.6f))
        val swell = level * (0.62f - 0.12f * layer) + e * (0.62f - 0.06f * layer) * (0.4f + 0.6f * shape)
        // Soft limit: the loudest music bends towards the top instead of being cut off.
        return 1f - exp(-1.35f * swell.coerceAtLeast(0f))
    }

    /** Overall presence 0..1: the sea dissolves as the sound dies away. */
    fun presence(): Float = (level * 6f).coerceAtMost(1f)

    private fun average(bands: FloatArray, from: Float, to: Float): Float {
        val start = (from * bands.size).toInt()
        val end = (to * bands.size).toInt()
        var sum = 0f
        for (i in start until end) sum += bands[i]
        return sum / (end - start)
    }

    private companion object {
        const val ATTACK_SECONDS = 0.06f
        const val RELEASE_SECONDS = 0.38f
        const val DRIFT = 0.05f
        const val SURGE = 0.16f
        const val REST = 0.002f
    }
}
