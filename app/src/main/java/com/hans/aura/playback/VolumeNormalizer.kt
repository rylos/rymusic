@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hans.aura.playback

import android.content.Context
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import com.hans.aura.model.Track
import com.hans.aura.model.VolumeNormalization
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.tanh

private const val EXTRA_TRACK_GAIN_DB = "aura.track_gain_db"
private const val EXTRA_ALBUM_GAIN_DB = "aura.album_gain_db"

/** A near-silent track can ask for +50 dB; past this, boosting mostly raises noise. */
private const val MAX_BOOST_DB = 6f
private const val MAX_CUT_DB = -24f

/** Boosted samples above this level (about -2 dBFS) are rounded off instead of clipped. */
private const val LIMITER_KNEE = 0.8f * Short.MAX_VALUE
private const val LIMITER_ROOM = Short.MAX_VALUE - LIMITER_KNEE

/**
 * Puts the server's loudness data on the queue entry itself, so the service has it
 * however the queue was started. Every MediaItem builder must call this.
 */
internal fun MediaMetadata.Builder.setLoudness(track: Track): MediaMetadata.Builder {
    if (track.trackGainDb == null && track.albumGainDb == null) return this
    return setExtras(Bundle().apply {
        track.trackGainDb?.let { putFloat(EXTRA_TRACK_GAIN_DB, it) }
        track.albumGainDb?.let { putFloat(EXTRA_ALBUM_GAIN_DB, it) }
    })
}

/** Linear gain for this entry. Either value stands in for the other, as in Jellyfin web. */
internal fun MediaItem.normalizationGain(mode: VolumeNormalization): Float {
    val extras = mediaMetadata.extras ?: return 1f
    fun db(key: String) = if (extras.containsKey(key)) extras.getFloat(key) else null
    val track = db(EXTRA_TRACK_GAIN_DB)
    val album = db(EXTRA_ALBUM_GAIN_DB)
    return linearGain(
        when (mode) {
            VolumeNormalization.OFF -> null
            VolumeNormalization.TRACK -> track ?: album
            VolumeNormalization.ALBUM -> album ?: track
        }
    )
}

internal fun linearGain(db: Float?): Float =
    if (db == null || !db.isFinite()) 1f
    else 10f.pow(db.coerceIn(MAX_CUT_DB, MAX_BOOST_DB) / 20f)

/**
 * Scales 16-bit PCM. Media3 runs audio processors only when the sink outputs PCM;
 * encoded passthrough never enters this class. At unity it is inactive, so samples
 * are not even copied.
 */
internal class GainAudioProcessor : BaseAudioProcessor() {
    private var pendingGain = 1f
    private var gain = 1f

    /** Takes effect with the next [configure], once audio already queued has drained. */
    fun setNextGain(gain: Float) {
        pendingGain = gain
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        if (pendingGain == 1f || inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            AudioProcessor.AudioFormat.NOT_SET
        } else {
            inputAudioFormat
        }

    override fun onFlush() {
        gain = pendingGain
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.hasRemaining()) {
            output.putShort(scale(inputBuffer.getShort()))
        }
        output.flip()
    }

    private fun scale(sample: Short): Short {
        val scaled = sample * gain
        val level = abs(scaled)
        if (gain <= 1f || level <= LIMITER_KNEE) return scaled.roundToInt().toShort()
        val limited = LIMITER_KNEE + LIMITER_ROOM * tanh((level - LIMITER_KNEE) / LIMITER_ROOM)
        return (sign(scaled) * limited).roundToInt().toShort()
    }
}

/**
 * The stock renderers, plus [GainAudioProcessor] in the audio sink. The mode is read
 * when a track starts being decoded, so a settings change applies from the next track.
 */
internal class NormalizingRenderersFactory(
    context: Context,
    /** Decorates the finished sink from the outside: the visualizer's read-only tap. */
    private val wrapSink: (AudioSink) -> AudioSink = { it },
    private val mode: () -> VolumeNormalization
) : DefaultRenderersFactory(context) {
    private val gain = GainAudioProcessor()

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioProcessors(arrayOf(gain))
        .build()
        .let(wrapSink)

    // Extension renderers are off in Aura, so this is all the super implementation adds.
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>
    ) {
        out.add(
            NormalizingAudioRenderer(
                context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, audioSink, gain, mode
            )
        )
    }
}

/**
 * Tags each track's [Format] with its gain. The format travels through the decoder in
 * step with the samples and reconfigures the sink at the first sample of the new track,
 * the same path Media3 uses for gapless trimming. A player listener would be too late or
 * too early: up to a whole AudioTrack buffer of the previous track is still to be heard.
 */
private class NormalizingAudioRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: AudioRendererEventListener,
    audioSink: AudioSink,
    private val processor: GainAudioProcessor,
    private val mode: () -> VolumeNormalization
) : MediaCodecAudioRenderer(
    context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback,
    eventHandler, eventListener, audioSink
) {
    private data class Gain(val linear: Float)

    private var streamGain = 1f

    override fun onStreamChanged(
        formats: Array<out Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId
    ) {
        val index = timeline.getIndexOfPeriod(mediaPeriodId.periodUid)
        streamGain = if (index == C.INDEX_UNSET) 1f else {
            val window = timeline.getPeriod(index, Timeline.Period()).windowIndex
            timeline.getWindow(window, Timeline.Window()).mediaItem.normalizationGain(mode())
        }
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        if (streamGain != 1f) {
            formatHolder.format = formatHolder.format?.buildUpon()
                ?.setCustomData(Gain(streamGain))?.build()
        }
        return super.onInputFormatChanged(formatHolder)
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        processor.setNextGain((format.customData as? Gain)?.linear ?: 1f)
        super.onOutputFormatChanged(format, mediaFormat)
    }
}
