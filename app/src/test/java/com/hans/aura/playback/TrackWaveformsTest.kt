package com.hans.aura.playback

import android.media.AudioFormat
import com.hans.aura.model.Track
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class TrackWaveformsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory by lazy { File(folder.root, "waveforms") }
    private var session: String? = "server|alex"
    private var decodes = 0
    private val track = Track(id = "t1", name = "One", durationMs = 1_000)

    private fun shape(value: Int = 7) = TrackWaveform(ByteArray(TrackWaveform.SIZE) { value.toByte() })

    private fun store(maxFiles: Int = 100, decode: suspend (Track) -> TrackWaveform? = { shape() }) =
        TrackWaveforms(directory, { session }, maxFiles, settleMs = 0L) { decodes++; decode(it) }

    private fun files() = directory.listFiles().orEmpty().size

    // ---- Shape --------------------------------------------------------------

    @Test
    fun `the shape is relative loudness over time, whatever the length`() {
        for (frames in listOf(3_000, 600_000, 5_000_000)) {
            val builder = WaveformBuilder()
            repeat(frames) { builder.add(if (it < frames / 2) 0.1f else -0.4f) }
            val shape = builder.build()!!.resample(8)
            for (i in 0..2) assertEquals("$frames", 0.25f, shape[i], 0.02f)
            for (i in 5..7) assertEquals("$frames", 1f, shape[i], 0.02f)
        }
    }

    @Test
    fun `silence is flat and no audio at all is no waveform`() {
        assertNull(WaveformBuilder().build())
        val silent = WaveformBuilder().apply { repeat(10_000) { add(0f) } }.build()!!
        assertTrue(silent.resample(16).all { it == 0f })
    }

    @Test
    fun `decoder output is read between position and limit, mixed to mono`() {
        val pcm = ByteBuffer.allocate(4_096 * 4 + 8).order(ByteOrder.LITTLE_ENDIAN)
        pcm.putInt(-1)
        repeat(4_096) {
            // Opposite channels cancel in the first half only.
            pcm.putShort(8_000)
            pcm.putShort(if (it < 2_048) -8_000 else 8_000)
        }
        pcm.position(4).limit(4 + 4_096 * 4)
        val builder = WaveformBuilder()
        builder.addPcm(pcm, AudioFormat.ENCODING_PCM_16BIT, 2)
        assertArrayEquals(floatArrayOf(0f, 1f), builder.build()!!.resample(2), 1e-3f)
    }

    // ---- Cache --------------------------------------------------------------

    @Test
    fun `a track is decoded once and then read from disk`() = runBlocking {
        assertArrayEquals(shape().levels, store().load(track)!!.levels)
        assertArrayEquals(shape().levels, store().load(track)!!.levels)
        assertEquals(1, decodes)
    }

    @Test
    fun `another profile or a replaced file does not reuse it`() = runBlocking {
        val store = store()
        store.load(track)
        session = "server|sam"
        store.load(track)
        store.load(track.copy(durationMs = 2_000))
        assertEquals(3, decodes)
        session = null
        assertNull(store.load(track))
    }

    @Test
    fun `a failed decode gives null and is tried again next time`() = runBlocking {
        val store = store { if (decodes == 1) throw IOException("gone") else shape() }
        assertNull(store.load(track))
        assertNotNull(store.load(track))
    }

    @Test
    fun `the oldest files go when the cache is full`() = runBlocking {
        val store = store(maxFiles = 3)
        repeat(3) { i ->
            store.load(track.copy(id = "t$i"))
            directory.listFiles()!!.forEach { it.setLastModified(it.lastModified() - 60_000) }
        }
        store.load(track.copy(id = "t0")) // Used again: now the newest.
        store.load(track.copy(id = "t3"))
        assertEquals(3, files())
        val before = decodes
        store.load(track.copy(id = "t0"))
        assertEquals(before, decodes)
        store.load(track.copy(id = "t1"))
        assertEquals(before + 1, decodes)
    }

    @Test
    fun `clear removes the files and a decode still running does not bring them back`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val store = store { if (it.id == "slow") { started.complete(Unit); finish.await() }; shape() }
        store.load(track)
        assertEquals(1, files())
        val slow = async { store.load(track.copy(id = "slow")) }
        started.await()
        store.clear()
        finish.complete(Unit)
        slow.await()
        store.load(Track(id = "probe", name = "")) // Runs after the queued delete.
        assertEquals(1, files())
    }

    @Test
    fun `leaving cancels the decode`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val store = store { started.complete(Unit); CompletableDeferred<TrackWaveform>().await() }
        val job = launch { store.load(track) }
        started.await()
        job.cancelAndJoin()
        assertEquals(0, files())
    }
}
