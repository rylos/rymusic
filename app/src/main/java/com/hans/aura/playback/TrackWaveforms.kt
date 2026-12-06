package com.hans.aura.playback

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import androidx.compose.runtime.Immutable
import com.hans.aura.data.MusicSource
import com.hans.aura.model.Track
import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request

/** Loudness of a whole track in [SIZE] equal steps, one unsigned byte each. */
@Immutable
class TrackWaveform(internal val levels: ByteArray) {

    /** The shape averaged down (or repeated) to [count] values between 0 and 1. */
    fun resample(count: Int): FloatArray = FloatArray(count) { i ->
        val start = i * levels.size / count
        val end = ((i + 1) * levels.size / count).coerceAtLeast(start + 1)
        var sum = 0
        for (n in start until end) sum += levels[n].toInt() and 0xFF
        sum / (255f * (end - start))
    }

    companion object {
        const val SIZE = 512
    }
}

/**
 * Builds a [TrackWaveform] from a stream of samples whose length is not known
 * up front (container durations are often estimates): whenever the bins run
 * out, neighbours are merged and each bin covers twice the time.
 */
internal class WaveformBuilder {
    private val energy = DoubleArray(TrackWaveform.SIZE * 2)
    private var bin = 0
    private var framesPerBin = 64L
    private var frames = 0L
    private var sum = 0.0

    fun add(sample: Float) {
        sum += sample * sample
        if (++frames == framesPerBin) closeBin()
    }

    private fun closeBin() {
        energy[bin++] = sum / frames
        sum = 0.0
        frames = 0
        if (bin == energy.size) {
            for (i in 0 until bin / 2) energy[i] = (energy[2 * i] + energy[2 * i + 1]) / 2
            bin /= 2
            framesPerBin *= 2
        }
    }

    /** RMS per step relative to the loudest one; null when nothing was decoded. */
    fun build(): TrackWaveform? {
        if (frames > 0) closeBin()
        if (bin == 0) return null
        val rms = DoubleArray(TrackWaveform.SIZE) { i ->
            val start = i * bin / TrackWaveform.SIZE
            val end = ((i + 1) * bin / TrackWaveform.SIZE).coerceAtLeast(start + 1)
            var total = 0.0
            for (n in start until end) total += energy[n]
            sqrt(total / (end - start))
        }
        val loudest = rms.max()
        return TrackWaveform(
            ByteArray(TrackWaveform.SIZE) {
                if (loudest > 0.0) (rms[it] / loudest * 255).roundToInt().toByte() else 0
            }
        )
    }
}

/**
 * Waveforms of whole tracks for the seek bar, decoded once and kept on disk.
 *
 * All disk and decoding work runs on one low-priority thread, so there is never
 * more than one decode, and [clear] (queued on the same thread) cannot
 * interleave with a write. Cancelling [load] cancels the decode. File names
 * hash server and user as well as the track, so a file that outlived its
 * session can never be read by the next one.
 */
class TrackWaveforms internal constructor(
    private val directory: File,
    private val sessionKey: () -> String?,
    private val maxFiles: Int = MAX_FILES,
    private val settleMs: Long = SETTLE_MS,
    private val decode: suspend (Track) -> TrackWaveform?
) {
    constructor(directory: File, source: MusicSource, sessionKey: () -> String?) :
        this(directory, sessionKey, decode = { decodeWaveform(source, it, File(directory, "stream.tmp")) })

    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "AuraWaveform")
    }.apply { allowCoreThreadTimeOut(true) }
    private val dispatcher = worker.asCoroutineDispatcher()

    @Volatile
    private var generation = 0

    /** The waveform of [track], or null when it cannot be had; the caller keeps its plain seek bar. */
    suspend fun load(track: Track): TrackWaveform? {
        val session = sessionKey() ?: return null
        val started = generation
        val file = File(directory, fileName(session, track))
        withContext(dispatcher) { read(file) }?.let { return it }
        // Skipping through a queue must not start a download per track, and a
        // track that just started needs the network for its own buffer first.
        delay(settleMs)
        return withContext(dispatcher) {
            try {
                decode(track)?.also { if (started == generation) write(file, it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AuraLog.w(AuraTag.PLAY, "waveform failed id=${track.id}: ${e.javaClass.simpleName}")
                null
            }
        }
    }

    /** Session end: forget every file, and whatever is still being decoded. */
    fun clear() {
        generation++
        worker.execute { directory.deleteRecursively() }
    }

    private fun read(file: File): TrackWaveform? {
        if (file.length() != TrackWaveform.SIZE.toLong()) return null
        val levels = runCatching { file.readBytes() }.getOrNull() ?: return null
        // Last use decides what is dropped first.
        file.setLastModified(System.currentTimeMillis())
        return TrackWaveform(levels)
    }

    private fun write(file: File, waveform: TrackWaveform) {
        // A full disk costs the cache entry, not the waveform.
        runCatching {
            directory.mkdirs()
            val partial = File(directory, file.name + ".tmp")
            partial.writeBytes(waveform.levels)
            if (!partial.renameTo(file)) partial.delete()
            val files = directory.listFiles().orEmpty()
            if (files.size > maxFiles) {
                files.map { it to it.lastModified() }
                    .sortedBy { it.second }
                    .take(files.size - maxFiles)
                    .forEach { it.first.delete() }
            }
        }
    }

    /** Duration is part of the key: a replaced file usually keeps its item id. */
    private fun fileName(session: String, track: Track): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$session|${track.id}|${track.durationMs}".toByteArray())
            .take(16)
            .joinToString("") { "%02x".format(it) }

    private companion object {
        /** 1.5 MB of data, about 12 MB in 4 KiB filesystem blocks. */
        const val MAX_FILES = 3_000
        const val SETTLE_MS = 2_000L
    }
}

/** A DJ set or audiobook would keep a core and the network busy for minutes. */
private const val MAX_DURATION_MS = 60L * 60L * 1000L
private const val CODEC_TIMEOUT_US = 10_000L

/** Room for an hour of CD-quality FLAC; larger files keep the plain seek bar. */
private const val MAX_STREAM_BYTES = 400L * 1024 * 1024

private val streamClient by lazy { OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build() }

/**
 * Downloads [url] into [file]; false when the server refuses it or it exceeds
 * [maxBytes]. MediaExtractor's own HTTP client has no read timeout and cannot be
 * interrupted, so a stalled server would hold the only worker. Here a stall
 * ends with the client's timeout, and cancelling the caller ends it at once.
 */
internal suspend fun downloadStream(
    client: OkHttpClient,
    url: String,
    headers: Map<String, String>,
    file: File,
    maxBytes: Long = MAX_STREAM_BYTES
): Boolean = coroutineScope {
    val call = client.newCall(Request.Builder().url(url).headers(headers.toHeaders()).build())
    val canceller = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        call.execute().use { response ->
            if (!response.isSuccessful) return@coroutineScope false
            val input = response.body?.byteStream() ?: return@coroutineScope false
            file.parentFile?.mkdirs()
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) return@coroutineScope false
                    output.write(buffer, 0, count)
                }
            }
            true
        }
    } catch (e: IOException) {
        // A cancelled call fails with an IOException: report the cancellation instead.
        ensureActive()
        throw e
    } finally {
        canceller.cancel()
    }
}

/**
 * Reads [track] a second time from the same authenticated direct-play URL, into
 * [download], and decodes it into a [WaveformBuilder]. Independent of the player:
 * playback keeps its own source, decoder and output. Dolby/DTS bitstreams are left alone.
 */
private suspend fun decodeWaveform(source: MusicSource, track: Track, download: File): TrackWaveform? {
    if (track.isAtmos || track.durationMs > MAX_DURATION_MS) return null
    val target = source.streamTarget(track.id, track.container)
    try {
        if (!downloadStream(streamClient, target.url, target.headers, download)) return null
        return decodeFile(download)
    } finally {
        download.delete()
    }
}

private suspend fun decodeFile(file: File): TrackWaveform? {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(file.path)
        val index = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return null
        val format = extractor.getTrackFormat(index)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        if (shouldReleasePausedAudioOutput(mime)) return null
        extractor.selectTrack(index)
        val decoder = MediaCodec.createDecoderByType(mime)
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()
        return drain(extractor, decoder)
    } finally {
        codec?.release()
        extractor.release()
    }
}

private suspend fun drain(extractor: MediaExtractor, decoder: MediaCodec): TrackWaveform? {
    val builder = WaveformBuilder()
    val info = MediaCodec.BufferInfo()
    var output = decoder.outputFormat
    var inputDone = false
    while (true) {
        coroutineContext.ensureActive()
        if (!inputDone) {
            val slot = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (slot >= 0) {
                val size = decoder.getInputBuffer(slot)?.let { extractor.readSampleData(it, 0) } ?: -1
                if (size < 0) {
                    decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        val slot = decoder.dequeueOutputBuffer(info, if (inputDone) CODEC_TIMEOUT_US else 0L)
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) output = decoder.outputFormat
        if (slot < 0) continue
        decoder.getOutputBuffer(slot)?.let { pcm ->
            pcm.position(info.offset).limit(info.offset + info.size)
            builder.addPcm(
                pcm,
                if (output.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    output.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else AudioFormat.ENCODING_PCM_16BIT,
                output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            )
        }
        decoder.releaseOutputBuffer(slot, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return builder.build()
    }
}

/** Adds interleaved little-endian PCM between the buffer's position and limit, as mono. */
internal fun WaveformBuilder.addPcm(pcm: ByteBuffer, encoding: Int, channelCount: Int) {
    val sampleBytes = pcmSampleBytes(encoding)
    val source = pcm.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
    val frameBytes = sampleBytes * channelCount
    if (frameBytes == 0) return
    var at = source.position()
    while (at + frameBytes <= source.limit()) {
        var sum = 0f
        for (channel in 0 until channelCount) sum += pcmSample(source, at + channel * sampleBytes, encoding)
        add(sum / channelCount)
        at += frameBytes
    }
}
