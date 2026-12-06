package com.hans.aura.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Read-only copy of the PCM on its way to the speakers, for the visualizer.
 *
 * This is NOT an audio effect. [TapAudioSink] wraps the player's sink from the
 * outside and hands every buffer on untouched; no `AudioProcessor` is added, so
 * the sink picks the same output (including E-AC-3/JOC bitstream passthrough)
 * with or without it. Encoded audio is never copied or decoded here: while a
 * bitstream plays there is simply nothing to read.
 *
 * The sink is fed ahead of what is heard by the length of the AudioTrack
 * buffer. The tap therefore keeps the last second or so of mono samples with
 * the timestamp of each buffer, and [read] returns the window around the
 * position the sink reports as audible. Both use the renderer's clock, which
 * runs on through gapless transitions, so no mapping to media items is needed.
 *
 * Nothing is stored unless somebody called [acquire]; otherwise the cost is one
 * volatile read per buffer. Producer calls arrive on the playback thread, [read]
 * on the analysis thread; the lock only ever covers a short array copy.
 */
@OptIn(UnstableApi::class)
class AudioTap(private val nanoTime: () -> Long = System::nanoTime) {

    private val lock = Any()

    @Volatile
    private var consumers = 0

    /** True while the current format is a bitstream, which the tap cannot see into. */
    @Volatile
    var encoded = false
        private set

    // Everything below is guarded by [lock].
    private var samples: FloatArray? = null
    private var written = 0L
    private var validFrom = 0L
    private val markUs = LongArray(MARKS)
    private val markIndex = LongArray(MARKS)
    private val markRate = IntArray(MARKS)
    private var marks = 0L
    private var firstMark = 0L
    private var playing = false
    private var positionUs = UNSET
    private var positionAtNanos = 0L

    // Playback thread only.
    private var encoding = C.ENCODING_INVALID
    private var channelCount = 0
    private var sampleRate = 0

    internal val active: Boolean get() = consumers > 0

    /** Starts keeping samples. Pair with [release]. */
    fun acquire() = synchronized(lock) {
        if (consumers == 0) {
            samples = FloatArray(CAPACITY)
            clear()
        }
        consumers++
    }

    /** Stops keeping samples, and frees them, once the last consumer is gone. */
    fun release() = synchronized(lock) {
        check(consumers > 0) { "release without acquire" }
        consumers--
        if (consumers == 0) samples = null
    }

    /**
     * Fills [out] with the mono samples centred on what is audible now and
     * returns their sample rate, or 0 when there is nothing to show (paused,
     * just seeked, buffer not filled yet, bitstream passthrough).
     */
    fun read(out: FloatArray): Int = synchronized(lock) {
        val ring = samples ?: return 0
        if (!playing || positionUs == UNSET) return 0
        val elapsedUs = ((nanoTime() - positionAtNanos) / 1_000L).coerceIn(0L, MAX_EXTRAPOLATION_US)
        val us = positionUs + elapsedUs + DISPLAY_LATENCY_US
        // Newest buffer that starts at or before the wanted time.
        var mark = marks - 1
        while (mark >= firstMark && markUs[slot(mark)] > us) mark--
        if (mark < firstMark) return 0
        val rate = markRate[slot(mark)]
        val offset = (us - markUs[slot(mark)]) * rate / C.MICROS_PER_SECOND
        val end = if (mark == marks - 1) written else markIndex[slot(mark + 1)]
        val centre = markIndex[slot(mark)] + offset
        // Past the newest sample: the sink has run dry or moved on to a bitstream.
        if (centre >= end && mark == marks - 1) return 0
        val start = minOf(centre, end) - out.size / 2
        val oldest = maxOf(validFrom, written - CAPACITY)
        for (i in out.indices) {
            val index = start + i
            out[i] = if (index in oldest until written) ring[(index and MASK).toInt()] else 0f
        }
        rate
    }

    // ---- Producer side (playback thread) ------------------------------------

    internal fun onConfigure(format: Format) {
        val pcm = format.sampleMimeType == MimeTypes.AUDIO_RAW
        encoding = if (pcm) format.pcmEncoding else C.ENCODING_INVALID
        channelCount = format.channelCount
        sampleRate = format.sampleRate
        encoded = !pcm
    }

    /** Copies [buffer] without moving its position or limit. */
    internal fun onBuffer(buffer: ByteBuffer, presentationTimeUs: Long) {
        if (consumers == 0) return
        val sampleBytes = pcmSampleBytes(encoding)
        if (sampleBytes == 0 || channelCount <= 0 || sampleRate <= 0) return
        val source = buffer.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
        val base = source.position()
        // Hi-res streams are averaged down to 44.1-88.1 kHz: it bounds the ring
        // and keeps the frequency resolution of the analysis the same.
        val step = (sampleRate / BASE_RATE).coerceAtLeast(1)
        val groupBytes = sampleBytes * channelCount * step
        val groups = source.remaining() / groupBytes
        if (groups == 0) return
        synchronized(lock) {
            val ring = samples ?: return
            val mark = slot(marks)
            markUs[mark] = presentationTimeUs
            markIndex[mark] = written
            markRate[mark] = sampleRate / step
            marks++
            if (marks - firstMark > MARKS) firstMark = marks - MARKS
            val scale = 1f / (channelCount * step)
            for (group in 0 until groups) {
                var sum = 0f
                val start = base + group * groupBytes
                for (n in 0 until channelCount * step) {
                    sum += pcmSample(source, start + n * sampleBytes, encoding)
                }
                ring[(written and MASK).toInt()] = sum * scale
                written++
            }
        }
    }

    internal fun onPosition(us: Long) {
        if (consumers == 0) return
        synchronized(lock) {
            positionUs = us
            positionAtNanos = nanoTime()
        }
    }

    internal fun onPlaying(value: Boolean) = synchronized(lock) {
        playing = value
        // The next position report re-anchors the clock; samples stay, because
        // a resumed AudioTrack first plays what it had already buffered.
        positionUs = UNSET
    }

    /** A seek or stop: nothing buffered so far will be heard any more. */
    internal fun onFlush() = synchronized(lock) { clear() }

    private fun clear() {
        validFrom = written
        firstMark = marks
        positionUs = UNSET
    }

    private fun slot(mark: Long) = (mark and (MARKS - 1L)).toInt()

    companion object {
        /** At least 1.4 s; a PCM AudioTrack holds at most 0.75 s by default. */
        private const val CAPACITY = 1 shl 17
        private const val MASK = CAPACITY - 1L
        private const val MARKS = 512
        private const val BASE_RATE = 44_100
        private const val UNSET = Long.MIN_VALUE
        private const val MAX_EXTRAPOLATION_US = 100_000L

        /** Analysis, composition and scan-out take about two frames: look that far ahead. */
        internal const val DISPLAY_LATENCY_US = 40_000L
    }
}

/**
 * Forwards everything to [sink] and shows [tap] what passes by. Media3 offers a
 * buffer again until it is fully accepted, so each one is copied only once.
 */
@OptIn(UnstableApi::class)
internal class TapAudioSink(sink: AudioSink, private val tap: AudioTap) : ForwardingAudioSink(sink) {

    private var pending: ByteBuffer? = null

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        tap.onConfigure(inputFormat)
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (buffer !== pending) {
            tap.onBuffer(buffer, presentationTimeUs)
            pending = buffer
        }
        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (handled) pending = null
        return handled
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val us = super.getCurrentPositionUs(sourceEnded)
        if (us != AudioSink.CURRENT_POSITION_NOT_SET) tap.onPosition(us)
        return us
    }

    override fun play() {
        super.play()
        tap.onPlaying(true)
    }

    override fun pause() {
        super.pause()
        tap.onPlaying(false)
    }

    override fun flush() {
        super.flush()
        forget()
    }

    override fun reset() {
        super.reset()
        forget()
        tap.onPlaying(false)
    }

    private fun forget() {
        pending = null
        tap.onFlush()
    }
}

/** Bytes per sample of the little-endian PCM encodings the tap understands, else 0. */
@OptIn(UnstableApi::class)
internal fun pcmSampleBytes(encoding: Int): Int = when (encoding) {
    C.ENCODING_PCM_16BIT -> 2
    C.ENCODING_PCM_24BIT -> 3
    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
    else -> 0
}

/** The sample at byte [index] of little-endian [buffer], scaled to -1..1. */
@OptIn(UnstableApi::class)
internal fun pcmSample(buffer: ByteBuffer, index: Int, encoding: Int): Float = when (encoding) {
    C.ENCODING_PCM_16BIT -> buffer.getShort(index) / 32_768f
    C.ENCODING_PCM_24BIT -> (
        (buffer.get(index).toInt() and 0xFF) or
            ((buffer.get(index + 1).toInt() and 0xFF) shl 8) or
            (buffer.get(index + 2).toInt() shl 16)
        ) / 8_388_608f
    C.ENCODING_PCM_32BIT -> buffer.getInt(index) / 2_147_483_648f
    C.ENCODING_PCM_FLOAT -> buffer.getFloat(index)
    else -> 0f
}
