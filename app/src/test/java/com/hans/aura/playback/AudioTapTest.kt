package com.hans.aura.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The visualizer's tap: what goes through it, and which samples it shows when. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AudioTapTest {
    private var nanos = 0L
    private val tap = AudioTap { nanos }

    private val received = mutableListOf<ByteBuffer>()
    private val calls = mutableListOf<String>()
    private var accept = true
    private var positionUs = 0L
    private val delegate = Proxy.newProxyInstance(
        AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)
    ) { _, method, args ->
        calls += method.name
        when (method.name) {
            "handleBuffer" -> {
                val buffer = args[0] as ByteBuffer
                received += buffer
                if (accept) buffer.position(buffer.limit())
                accept
            }
            "getCurrentPositionUs" -> positionUs
            else -> null
        }
    } as AudioSink
    private val sink = TapAudioSink(delegate, tap)

    private fun pcm(encoding: Int = C.ENCODING_PCM_16BIT, rate: Int = 48_000, channels: Int = 1) =
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(encoding)
            .setSampleRate(rate).setChannelCount(channels).build()

    private fun shorts(count: Int, value: (Int) -> Int): ByteBuffer =
        ByteBuffer.allocateDirect(count * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(count) { putShort(value(it).toShort()) }
            flip()
        }

    /** One second of 48 kHz mono that counts up, starting at [startUs]. */
    private fun feedRamp(startUs: Long, offset: Int = 0) {
        repeat(10) { block ->
            sink.handleBuffer(shorts(4_800) { offset + (block * 4_800 + it) / 4 }, startUs + block * 100_000L, 1)
        }
    }

    private fun playAt(us: Long) {
        sink.play()
        positionUs = us - AudioTap.DISPLAY_LATENCY_US
        sink.getCurrentPositionUs(false)
    }

    private fun centre(): Float = FloatArray(64).also { assertTrue(tap.read(it) > 0) }[32] * 32_768f

    @Test
    fun `the sink receives the very same buffer with its bytes and bounds untouched`() {
        tap.acquire()
        sink.configure(pcm(channels = 2), 0, null)
        val buffer = shorts(512) { it * 31 - 7_000 }
        buffer.position(4)
        val before = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
        accept = false
        sink.handleBuffer(buffer, 0L, 1)

        assertSame(buffer, received.single())
        assertEquals(4, buffer.position())
        assertEquals(1_024, buffer.limit())
        assertEquals(ByteOrder.LITTLE_ENDIAN, buffer.order())
        assertArrayEquals(before, ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) })
    }

    @Test
    fun `a bitstream passes through and is never read`() {
        tap.acquire()
        sink.configure(
            Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC)
                .setSampleRate(48_000).setChannelCount(6).build(), 0, null
        )
        val buffer = shorts(512) { it }
        sink.handleBuffer(buffer, 0L, 1)
        playAt(AudioTap.DISPLAY_LATENCY_US)

        assertSame(buffer, received.single())
        assertTrue(tap.encoded)
        assertEquals(0, tap.read(FloatArray(64)))
        assertFalse("the tap must not touch the output configuration", calls.any { it.startsWith("set") })
    }

    @Test
    fun `a buffer the sink only accepts on the second attempt is stored once`() {
        tap.acquire()
        sink.configure(pcm(), 0, null)
        val first = shorts(4_800) { 1_000 }
        accept = false
        sink.handleBuffer(first, 0L, 1)
        accept = true
        sink.handleBuffer(first, 0L, 1)
        sink.handleBuffer(shorts(4_800) { 2_000 }, 100_000L, 1)

        playAt(99_000)
        assertEquals(1_000f, centre(), 0.5f)
        playAt(101_000)
        assertEquals(2_000f, centre(), 0.5f)
    }

    @Test
    fun `nothing is kept without a consumer`() {
        sink.configure(pcm(), 0, null)
        feedRamp(0)
        playAt(500_000)
        assertEquals(0, tap.read(FloatArray(64)))

        // Opening the screen mid-track starts with the next buffer.
        tap.acquire()
        feedRamp(1_000_000)
        playAt(1_500_000)
        assertEquals(6_000f, centre(), 1f)
        tap.release()
        assertFalse(tap.active)
        assertEquals(0, tap.read(FloatArray(64)))
    }

    @Test
    fun `the window follows the audible position, not the newest sample`() {
        tap.acquire()
        sink.configure(pcm(), 0, null)
        feedRamp(0)
        playAt(250_000)
        assertEquals(3_000f, centre(), 1f)
        // Between two reports of the sink the clock runs on by itself.
        nanos += 20_000_000
        assertEquals(3_240f, centre(), 1f)
        playAt(750_000)
        assertEquals(9_000f, centre(), 1f)
    }

    @Test
    fun `a seek drops everything buffered before it`() {
        tap.acquire()
        sink.configure(pcm(), 0, null)
        feedRamp(0)
        playAt(500_000)
        assertTrue(tap.read(FloatArray(64)) > 0)

        sink.flush()
        assertEquals(0, tap.read(FloatArray(64)))
        // Seeking back: the old samples carry the same timestamps as the new ones.
        feedRamp(400_000, offset = 10_000)
        playAt(400_000)
        val window = FloatArray(64).also { assertTrue(tap.read(it) > 0) }
        assertEquals("samples from before the seek must not leak in", 0f, window[0], 0f)
        assertEquals(10_000f, window[32] * 32_768f, 1f)
    }

    @Test
    fun `a gapless transition to another sample rate keeps both sides in sync`() {
        tap.acquire()
        sink.configure(pcm(), 0, null)
        feedRamp(0)
        sink.configure(pcm(rate = 96_000), 0, null)
        sink.handleBuffer(shorts(9_600) { 20_000 }, 1_000_000L, 1)

        playAt(900_000)
        assertEquals(10_800f, centre(), 1f)
        playAt(1_050_000)
        assertEquals(20_000f, centre(), 1f)
        assertEquals("hi-res audio is averaged down", 48_000, tap.read(FloatArray(64)))
    }

    @Test
    fun `pause hides the samples and resume finds them again`() {
        tap.acquire()
        sink.configure(pcm(), 0, null)
        feedRamp(0)
        playAt(500_000)
        sink.pause()
        assertEquals(0, tap.read(FloatArray(64)))
        sink.play()
        assertEquals("no position reported since the resume", 0, tap.read(FloatArray(64)))
        playAt(500_000)
        assertEquals(6_000f, centre(), 1f)
    }

    @Test
    fun `running past the last buffer reads as nothing`() {
        tap.acquire()
        sink.configure(pcm(), 0, null)
        feedRamp(0)
        playAt(1_200_000)
        assertEquals(0, tap.read(FloatArray(64)))
    }

    @Test
    fun `every PCM depth is scaled to the same range`() {
        val buffer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(0, (-16_384).toShort())
        assertEquals(-0.5f, pcmSample(buffer, 0, C.ENCODING_PCM_16BIT), 1e-6f)
        byteArrayOf(0, 0, 0xC0.toByte()).forEachIndexed { i, b -> buffer.put(i, b) }
        assertEquals(-0.5f, pcmSample(buffer, 0, C.ENCODING_PCM_24BIT), 1e-6f)
        buffer.putInt(0, 1 shl 30)
        assertEquals(0.5f, pcmSample(buffer, 0, C.ENCODING_PCM_32BIT), 1e-6f)
        buffer.putFloat(0, 0.25f)
        assertEquals(0.25f, pcmSample(buffer, 0, C.ENCODING_PCM_FLOAT), 1e-6f)
    }
}
