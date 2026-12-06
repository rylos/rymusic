package com.hans.aura.playback

import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin

/**
 * Turns a window of samples into [bands] log-spaced levels between 0 and 1.
 *
 * Levels are decibels, tilted up towards the treble (music falls off there) and
 * measured against a ceiling that follows the loudest band: it rises with the
 * music at once and sinks slowly, so quiet recordings still move while fades
 * and quiet passages stay visibly quiet. All buffers are allocated up front.
 */
internal class SpectrumAnalyzer(val bands: Int = BANDS, val windowSize: Int = WINDOW) {

    private val real = FloatArray(windowSize)
    private val imaginary = FloatArray(windowSize)
    private val power = FloatArray(windowSize / 2 + 1)
    private val hann = FloatArray(windowSize) { (0.5 - 0.5 * cos(2 * PI * it / windowSize)).toFloat() }
    private val cosines = FloatArray(windowSize / 2) { cos(2 * PI * it / windowSize).toFloat() }
    private val sines = FloatArray(windowSize / 2) { -sin(2 * PI * it / windowSize).toFloat() }
    private val decibels = FloatArray(bands)
    private var ceilingDb = MIN_CEILING_DB

    init {
        require(windowSize.countOneBits() == 1) { "FFT size must be a power of two" }
    }

    /** Lower edge of [band] in Hz; `bandEdgeHz(bands)` is the upper end of the range. */
    fun bandEdgeHz(band: Int): Float =
        LOW_HZ * (HIGH_HZ / LOW_HZ).pow(band.toFloat() / bands)

    fun analyze(window: FloatArray, sampleRate: Int, seconds: Float, out: FloatArray) {
        for (i in 0 until windowSize) {
            real[i] = window[i] * hann[i]
            imaginary[i] = 0f
        }
        transform()
        // A full-scale sine reads 1 (0 dB) after undoing the window's gain of 1/2.
        val norm = (4f / windowSize).let { it * it }
        for (i in power.indices) power[i] = (real[i] * real[i] + imaginary[i] * imaginary[i]) * norm

        val binHz = sampleRate.toFloat() / windowSize
        var loudest = SILENCE_DB
        for (band in 0 until bands) {
            val low = bandEdgeHz(band)
            val high = bandEdgeHz(band + 1)
            val centreHz = kotlin.math.sqrt(low * high)
            val db = 10f * log10(bandPower(low / binHz, high / binHz) + 1e-12f) +
                TILT_DB_PER_OCTAVE * log2(centreHz / 1_000f)
            decibels[band] = db
            if (db > loudest) loudest = db
        }
        ceilingDb = maxOf(loudest, ceilingDb - CEILING_FALL_DB_PER_SECOND * seconds, MIN_CEILING_DB)
        for (band in 0 until bands) {
            val level = ((decibels[band] - ceilingDb) / RANGE_DB + 1f).coerceIn(0f, 1f)
            out[band] = level.pow(CONTRAST)
        }
        // A pure tone gets shoulders instead of standing alone like a spike.
        for (band in 1 until bands) out[band] = maxOf(out[band], out[band - 1] * SHOULDER)
        for (band in bands - 2 downTo 0) out[band] = maxOf(out[band], out[band + 1] * SHOULDER)
    }

    /** Energy between two fractional bins; bands narrower than that interpolate. */
    private fun bandPower(low: Float, high: Float): Float {
        val last = power.lastIndex
        if (low >= last) return 0f
        if (high - low < 2f) {
            val centre = ((low + high) / 2).coerceAtMost(last - 1f)
            val bin = centre.toInt()
            val fraction = centre - bin
            return power[bin] * (1 - fraction) + power[bin + 1] * fraction
        }
        var sum = 0f
        for (bin in low.toInt() + 1..high.toInt().coerceAtMost(last)) sum += power[bin]
        return sum / HANN_NOISE_BANDWIDTH
    }

    /** In-place radix-2 FFT of [real] / [imaginary]. */
    private fun transform() {
        var j = 0
        for (i in 1 until windowSize) {
            var bit = windowSize shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            // Only the real part holds data before the first pass.
            if (i < j) {
                val swap = real[i]
                real[i] = real[j]
                real[j] = swap
            }
        }
        var length = 2
        while (length <= windowSize) {
            val half = length / 2
            val stride = windowSize / length
            var start = 0
            while (start < windowSize) {
                for (k in 0 until half) {
                    val c = cosines[k * stride]
                    val s = sines[k * stride]
                    val a = start + k
                    val b = a + half
                    val re = real[b] * c - imaginary[b] * s
                    val im = real[b] * s + imaginary[b] * c
                    real[b] = real[a] - re
                    imaginary[b] = imaginary[a] - im
                    real[a] += re
                    imaginary[a] += im
                }
                start += length
            }
            length *= 2
        }
    }

    companion object {
        const val BANDS = 64
        const val WINDOW = 4096
        const val LOW_HZ = 40f
        const val HIGH_HZ = 16_000f
        private const val RANGE_DB = 42f
        private const val CONTRAST = 1.5f
        private const val SHOULDER = 0.7f
        private const val TILT_DB_PER_OCTAVE = 2f
        private const val MIN_CEILING_DB = -42f
        private const val CEILING_FALL_DB_PER_SECOND = 1.5f
        private const val SILENCE_DB = -120f
        private const val HANN_NOISE_BANDWIDTH = 1.5f
    }
}

/**
 * Runs [SpectrumAnalyzer] on its own thread, one pass per [request], so neither
 * the playback thread nor the main thread ever computes an FFT. Between [start]
 * and [stop] it holds the [AudioTap] open; outside of that it costs nothing.
 * [start], [stop], [request] and [latest] belong to the main thread.
 */
class LiveSpectrum(private val tap: AudioTap) {

    val bands: Int = SpectrumAnalyzer.BANDS

    private val analyzer = SpectrumAnalyzer(bands)
    private val window = FloatArray(analyzer.windowSize)
    private val scratch = FloatArray(bands)
    private val result = FloatArray(bands)
    private var resultState = State.SILENT
    private val queued = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastPassNanos = 0L
    private val pass = Runnable { analyze() }

    enum class State {
        /** [latest] holds the levels of what is audible now. */
        LIVE,

        /** Paused, seeking or starting: let the picture fall to rest. */
        SILENT,

        /** A bitstream is playing: there will be nothing to show at all. */
        UNAVAILABLE
    }

    fun start() {
        if (thread != null) return
        tap.acquire()
        queued.set(false)
        thread = HandlerThread("AuraVisualizer").also {
            it.start()
            handler = Handler(it.looper)
        }
    }

    fun stop() {
        val running = thread ?: return
        handler?.removeCallbacks(pass)
        running.quit()
        thread = null
        handler = null
        synchronized(result) { resultState = State.SILENT }
        tap.release()
    }

    /** Asks for a fresh analysis; a no-op while the previous one is still running. */
    fun request() {
        if (queued.compareAndSet(false, true)) handler?.post(pass)
    }

    /** Copies the newest levels into [out] (only when the result is [State.LIVE]). */
    fun latest(out: FloatArray): State = synchronized(result) {
        if (resultState == State.LIVE) result.copyInto(out)
        resultState
    }

    private fun analyze() {
        val now = System.nanoTime()
        val seconds = ((now - lastPassNanos) / 1e9f).coerceIn(0f, 0.1f)
        lastPassNanos = now
        val rate = tap.read(window)
        if (rate > 0) analyzer.analyze(window, rate, seconds, scratch)
        synchronized(result) {
            if (rate > 0) scratch.copyInto(result)
            resultState = when {
                rate > 0 -> State.LIVE
                tap.encoded -> State.UNAVAILABLE
                else -> State.SILENT
            }
        }
        queued.set(false)
    }
}
