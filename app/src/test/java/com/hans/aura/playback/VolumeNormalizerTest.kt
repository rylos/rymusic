package com.hans.aura.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.audio.AudioProcessor
import com.hans.aura.model.Track
import com.hans.aura.model.VolumeNormalization
import com.hans.aura.model.VolumeNormalization.ALBUM
import com.hans.aura.model.VolumeNormalization.OFF
import com.hans.aura.model.VolumeNormalization.TRACK
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Gain choice, clamping and the sample maths. The player side is in VolumeNormalizationPlaybackTest. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class VolumeNormalizerTest {

    private fun gain(track: Float?, album: Float?, mode: VolumeNormalization): Float {
        val metadata = MediaMetadata.Builder()
            .setLoudness(Track(id = "t", name = "T", trackGainDb = track, albumGainDb = album))
            .build()
        return MediaItem.Builder().setMediaMetadata(metadata).build().normalizationGain(mode)
    }

    @Test
    fun `track and album modes use their own value`() {
        assertEquals(0.5012f, gain(-6f, -12f, TRACK), 0.0001f)
        assertEquals(0.2512f, gain(-6f, -12f, ALBUM), 0.0001f)
    }

    @Test
    fun `a missing value falls back to the other one, then to unity`() {
        assertEquals(gain(-6f, -6f, TRACK), gain(null, -6f, TRACK))
        assertEquals(gain(-6f, -6f, ALBUM), gain(-6f, null, ALBUM))
        assertEquals(1f, gain(null, null, TRACK))
        assertEquals(1f, gain(null, null, ALBUM))
    }

    @Test
    fun `off is unity whatever the data says`() {
        assertEquals(1f, gain(-6f, -12f, OFF))
    }

    @Test
    fun `extreme and invalid values are clamped`() {
        assertEquals(linearGain(6f), linearGain(52f))
        assertEquals(linearGain(-24f), linearGain(-80f))
        assertEquals(1f, linearGain(Float.NaN))
        assertEquals(1f, linearGain(Float.NEGATIVE_INFINITY))
        assertEquals(1f, linearGain(0f))
    }

    @Test
    fun `an item without loudness data carries no extras`() {
        assertNull(MediaMetadata.Builder().setLoudness(Track(id = "t", name = "T")).build().extras)
    }

    private fun process(gain: Float, vararg samples: Int): List<Int> {
        val processor = GainAudioProcessor()
        processor.setNextGain(gain)
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        processor.flush()
        assertTrue(processor.isActive)
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it.toShort()) }
        input.flip()
        processor.queueInput(input)
        assertFalse(input.hasRemaining())
        val output = processor.output
        return List(output.remaining() / 2) { output.getShort().toInt() }
    }

    @Test
    fun `attenuation scales every sample`() {
        assertEquals(listOf(5_000, -5_000, 0, -16_384), process(0.5f, 10_000, -10_000, 0, -32_768))
    }

    @Test
    fun `a boost is exact for quiet samples and never clips or wraps loud ones`() {
        val loud = process(2f, 1_000, 14_000, 16_000, 20_000, 32_767, -32_768)
        assertEquals(2_000, loud[0])
        // Still rising above the knee, so peaks are rounded off rather than cut flat.
        assertTrue("$loud", loud[1] < loud[2] && loud[2] < loud[3] && loud[3] < loud[4])
        assertTrue("$loud", loud[4] <= Short.MAX_VALUE.toInt() && loud[5] >= -Short.MAX_VALUE)
        assertTrue("$loud", loud[5] < -30_000)
    }

    @Test
    fun `unity gain leaves the processor out of the pipeline`() {
        val processor = GainAudioProcessor()
        val format = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(format))
        assertFalse(processor.isActive)
    }
}
