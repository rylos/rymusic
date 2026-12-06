package com.hans.aura.playback

import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.model.Track
import com.hans.aura.model.VolumeNormalization
import com.hans.aura.model.VolumeNormalization.ALBUM
import com.hans.aura.model.VolumeNormalization.OFF
import com.hans.aura.model.VolumeNormalization.TRACK
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaCodec

/** Plays real queues through ExoPlayer and looks at the bytes that reach the AudioTrack. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
// Robolectric's AudioTrack needs API 29 or later to report a position.
@Config(sdk = [35], manifest = Config.NONE)
class VolumeNormalizationPlaybackTest {
    @get:Rule val folder = TemporaryFolder()

    private class Output(val track: ShadowAudioTrack, val encoding: Int) {
        val bytes = ByteArrayOutputStream()
        val samples: List<Int>
            get() = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer().let { b -> List(b.remaining()) { b.get().toInt() } }
    }

    /**
     * Everything written, in order. Media3 fades in the first 20 ms of a new AudioTrack, with or
     * without normalization, so those samples are null. Robolectric's clock can outrun the
     * loader and give the stock player a second AudioTrack too, hence "each".
     */
    private fun List<Output>.settled(channels: Int = 1): List<Int?> =
        flatMap { out -> out.samples.mapIndexed { i, s -> s.takeIf { i >= RATE / 50 * channels } } }

    private fun assertWritten(expected: List<Int>, actual: List<Int?>) {
        assertEquals("sample count", expected.size, actual.size)
        val wrong = actual.indices.firstOrNull { actual[it] != null && actual[it] != expected[it] }
        assertNull("sample $wrong: ${wrong?.let { "${actual[it]}, expected ${expected[it]}" }}", wrong)
    }

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val outputs = CopyOnWriteArrayList<Output>()
    private val listener = ShadowAudioTrack.OnAudioDataWrittenListener { track, data, format ->
        val output = outputs.lastOrNull()?.takeIf { it.track === track }
            ?: Output(track, format.encoding).also(outputs::add)
        output.bytes.write(data)
    }

    @Before
    fun setUp() = ShadowAudioTrack.addAudioDataListener(listener)

    @After
    fun tearDown() {
        ShadowAudioTrack.removeAudioDataListener(listener)
        ShadowAudioTrack.clearAllowedNonPcmEncodings()
        ShadowMediaCodec.clearCodecs()
    }

    private fun normalizing(mode: () -> VolumeNormalization) = NormalizingRenderersFactory(context, mode = mode)

    private fun play(
        factory: DefaultRenderersFactory,
        items: List<MediaItem>,
        startIndex: Int = 0,
        until: ((written: Int) -> Boolean)? = null
    ): List<Output> {
        outputs.clear()
        val player = ExoPlayer.Builder(context, factory).build()
        var error: PlaybackException? = null
        player.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { error = e }
        })
        try {
            player.setMediaItems(items, startIndex, 0)
            player.prepare()
            // Paused, Robolectric's AudioTrack still accepts everything that is decoded.
            if (until == null) player.play()
            val deadline = System.currentTimeMillis() + 10_000
            fun done() = until?.invoke(outputs.sumOf { it.bytes.size() })
                ?: (player.playbackState == Player.STATE_ENDED)
            while (!done() && error == null) {
                check(System.currentTimeMillis() < deadline) {
                    "playback did not end: state=${player.playbackState} item=${player.currentMediaItemIndex} " +
                        "position=${player.currentPosition} written=${outputs.map { it.bytes.size() }}"
                }
                // Robolectric's clock only moves when told to, and playback waits on it.
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                assertEquals("player.volume must stay at unity", 1f, player.volume)
                Thread.sleep(2)
            }
            error?.let { throw it }
        } finally {
            player.release()
        }
        return outputs.toList()
    }

    private fun item(file: File, track: Float? = null, album: Float? = null): MediaItem =
        MediaItem.Builder()
            .setMediaId(file.name)
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setLoudness(Track(id = file.name, name = "T", trackGainDb = track, albumGainDb = album))
                    .build()
            )
            .build()

    /** Mono 16-bit WAV holding one constant level, so every output sample names its gain. */
    private fun wav(name: String, level: Int, samples: Int = RATE / 2): File {
        val data = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { data.putShort(level.toShort()) }
        return folder.newFile(name).apply { writeBytes(data.array()) }
    }

    /** CBR 320 kbps frames with a constant payload; the fake decoder below hands them back as PCM. */
    private fun mp3(name: String, level: Int): File {
        val frame = ByteBuffer.allocate(MP3_FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        while (frame.hasRemaining()) frame.putShort(level.toShort())
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xE4.toByte(), 0).copyInto(frame.array())
        return folder.newFile(name).apply {
            outputStream().use { out -> repeat(MP3_FRAMES) { out.write(frame.array()) } }
        }
    }

    private fun scaled(level: Int, db: Float) = Math.round(level * linearGain(db))

    @Test
    fun `gain changes on the first sample of the next track`() {
        val items = listOf(
            item(wav("a.wav", 10_000), track = -6f),
            item(wav("b.wav", 10_000), track = -12f),
            item(wav("c.wav", 10_000)),
            item(wav("d.wav", 10_000), track = 3f)
        )
        val out = play(normalizing { TRACK }, items)

        val n = RATE / 2
        val expected = List(n) { scaled(10_000, -6f) } + List(n) { scaled(10_000, -12f) } +
            List(n) { 10_000 } + List(n) { scaled(10_000, 3f) }
        assertWritten(expected, out.settled())
    }

    // API 28: on 35 Media3 also drives a LoudnessCodecController, which Robolectric cannot run.
    @Test
    @Config(sdk = [28])
    fun `gain changes at the boundary of decoded tracks too`() {
        ShadowMediaCodec.addDecoder(
            "test.mp3", ShadowMediaCodec.CodecConfig(50_000, 50_000) { input, output -> output.put(input) }
        )
        val items = listOf(
            item(mp3("a.mp3", 8_000), track = -6f),
            item(mp3("b.mp3", 4_000), track = -12f)
        )
        val bytes = MP3_FRAMES * MP3_FRAME_BYTES
        fun decode(factory: DefaultRenderersFactory) = play(
            factory.setMediaCodecSelector { mime, _, _ ->
                if (mime != "audio/mpeg") emptyList() else listOf(
                    MediaCodecInfo.newInstance("test.mp3", mime, mime, null, false, true, false, false, false)
                )
            },
            items,
            until = { written -> written >= 2 * bytes }
        )
        val plain = decode(DefaultRenderersFactory(context)).flatMap { it.samples }
        val levelled = decode(normalizing { TRACK }).settled(channels = 2)

        val boundary = bytes / 2
        assertTrue("both tracks were decoded", plain[boundary - 1] == 8_000 && plain.last() == 4_000)
        assertWritten(
            plain.mapIndexed { i, s -> scaled(s, if (i < boundary) -6f else -12f) }, levelled
        )
    }

    @Test
    fun `album mode keeps one gain across an album`() {
        val items = listOf(
            item(wav("a.wav", 10_000), track = -3f, album = -8f),
            item(wav("b.wav", 5_000), track = 2f, album = -8f)
        )
        val n = RATE / 2
        assertWritten(
            List(n) { scaled(10_000, -8f) } + List(n) { scaled(5_000, -8f) },
            play(normalizing { ALBUM }, items).settled()
        )
    }

    @Test
    fun `off writes the decoded samples unchanged, like the stock renderers`() {
        val items = listOf(
            item(wav("a.wav", 12_345), track = -6f, album = -7f),
            item(wav("b.wav", -32_768), track = 5f, album = 5f)
        )
        val n = RATE / 2
        val source = List(n) { 12_345 } + List(n) { -32_768 }
        assertWritten(source, play(DefaultRenderersFactory(context), items).settled())
        assertWritten(source, play(normalizing { OFF }, items).settled())
    }

    @Test
    fun `starting a queue at a later track uses the gain of the track it starts on`() {
        val items = listOf(
            item(wav("a.wav", 10_000), track = -6f),
            item(wav("b.wav", 10_000), track = -12f)
        )
        val out = play(normalizing { TRACK }, items, startIndex = 1)
        assertWritten(List(RATE / 2) { scaled(10_000, -12f) }, out.settled())
    }

    @Test
    fun `a mode change applies from the next track`() {
        var reads = 0
        val items = listOf(
            item(wav("a.wav", 10_000), track = -6f),
            item(wav("b.wav", 10_000), track = -6f)
        )
        val out = play(normalizing { if (reads++ == 0) OFF else TRACK }, items)
        val n = RATE / 2
        assertWritten(List(n) { 10_000 } + List(n) { scaled(10_000, -6f) }, out.settled())
    }

    @Test
    fun `passthrough between normalized tracks is bit-exact`() {
        ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_E_AC3)
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(
            Intent(AudioManager.ACTION_HDMI_AUDIO_PLUG)
                .putExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 1)
                .putExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, 8)
                .putExtra(
                    AudioManager.EXTRA_ENCODINGS,
                    intArrayOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_E_AC3)
                )
        )
        val bitstream = javaClass.getResourceAsStream("/passthrough.eac3")!!.use { it.readBytes() }
        val eac3 = folder.newFile("b.eac3").apply { writeBytes(bitstream) }
        val out = play(
            normalizing { TRACK },
            listOf(
                item(wav("a.wav", 10_000), track = -6f),
                item(eac3, track = -12f, album = -12f),
                item(wav("c.wav", 10_000), track = -3f)
            )
        )

        val encoded = out.filter { it.encoding == AudioFormat.ENCODING_E_AC3 }
        assertEquals(1, encoded.size)
        assertArrayEquals(bitstream, encoded.single().bytes.toByteArray())
        val n = RATE / 2
        assertWritten(
            List(n) { scaled(10_000, -6f) } + List(n) { scaled(10_000, -3f) },
            out.filter { it.encoding == AudioFormat.ENCODING_PCM_16BIT }.settled()
        )
    }

    private companion object {
        const val RATE = 48_000
        const val MP3_FRAMES = 40
        const val MP3_FRAME_BYTES = 960
    }
}
