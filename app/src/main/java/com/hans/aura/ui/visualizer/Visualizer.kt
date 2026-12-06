package com.hans.aura.ui.visualizer

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.MaterialTheme
import com.hans.aura.data.VisualizerStyle
import com.hans.aura.playback.AudioTap
import com.hans.aura.playback.LiveSpectrum
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing

/**
 * The live visualizer styles, filling [modifier] from the bottom edge up in the
 * colours of the surrounding theme. Purely decorative: not focusable and not
 * announced. [VisualizerStyle.OFF] and [VisualizerStyle.WAVEFORM] (which is a
 * seek bar, not a picture) draw nothing.
 *
 * Self-contained, so any screen can embed it: it opens the [tap] only while the
 * host is started and animates only while there is something to move. A frame
 * invalidates the draw phase of this one layer and never recomposes. [alpha] is
 * read while drawing, so a fade does not recompose either.
 */
@Composable
fun Visualizer(
    style: VisualizerStyle,
    tap: AudioTap,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    alpha: () -> Float = { 1f }
) {
    if (style != VisualizerStyle.SPECTRUM && style != VisualizerStyle.WAVE) return
    val colors = MaterialTheme.colorScheme
    val scene = remember(tap, style) { VisualizerScene(LiveSpectrum(tap), style) }
    LifecycleStartEffect(scene) {
        scene.spectrum.start()
        onStopOrDispose { scene.spectrum.stop() }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(scene, lifecycle, isPlaying) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { scene.animate(isPlaying) }
    }
    Spacer(
        // Its own layer: a frame re-records these few draw calls, not the screen.
        modifier.graphicsLayer().drawWithCache {
            val painter = if (style == VisualizerStyle.SPECTRUM) {
                SpectrumPainter(
                    width = size.width,
                    height = size.height,
                    inset = AuraSpacing.npHorizontal.toPx(),
                    gap = AuraSizes.visualizerBarGap.toPx(),
                    marker = AuraSizes.visualizerPeak.toPx(),
                    low = colors.primary,
                    high = colors.tertiary,
                    peak = colors.onPrimaryContainer,
                    motion = scene.bars
                )
            } else {
                WavePainter(
                    width = size.width,
                    height = size.height,
                    line = AuraSizes.visualizerCrest.toPx(),
                    glow = AuraSizes.visualizerGlow.toPx(),
                    colors = listOf(
                        lerp(colors.primary, colors.surface, 0.45f), colors.primary, colors.tertiary, colors.primary
                    ),
                    motion = scene.waves
                )
            }
            onDrawBehind {
                scene.frame.longValue // Redraw on every animation frame.
                val opacity = alpha().coerceIn(0f, 1f) * scene.presence
                if (opacity > 0f) painter.draw(drawContext.canvas.nativeCanvas, opacity)
            }
        }
    )
}

/** What survives between frames: the analysis, the ballistics and the frame tick. */
private class VisualizerScene(val spectrum: LiveSpectrum, private val style: VisualizerStyle) {
    val bars = SpectrumMotion(spectrum.bands)
    val waves = WaveMotion()
    val frame = mutableLongStateOf(0L)

    /** 0 until the first sample arrives, and again when a bitstream takes over. */
    var presence = 0f
        private set

    private val targets = FloatArray(spectrum.bands)

    /** Runs for as long as it plays; after a pause, until everything lies at rest. */
    suspend fun animate(isPlaying: Boolean) {
        var previous = withFrameNanos { it }
        var resting = false
        while (isPlaying || !resting) {
            withFrameNanos { now ->
                val seconds = ((now - previous) / 1e9f).coerceIn(0f, MAX_STEP_SECONDS)
                previous = now
                val state = if (isPlaying) spectrum.latest(targets) else LiveSpectrum.State.SILENT
                if (isPlaying) spectrum.request()
                val live = if (state == LiveSpectrum.State.LIVE) targets else null
                if (style == VisualizerStyle.SPECTRUM) bars.step(live, seconds) else waves.step(live, seconds)
                when (state) {
                    LiveSpectrum.State.LIVE -> presence = (presence + seconds / FADE_SECONDS).coerceAtMost(1f)
                    LiveSpectrum.State.UNAVAILABLE -> presence = (presence - seconds / FADE_SECONDS).coerceAtLeast(0f)
                    LiveSpectrum.State.SILENT -> Unit
                }
                resting = if (style == VisualizerStyle.SPECTRUM) bars.settled else waves.settled
                // Nothing on screen, nothing to redraw (passthrough, or not started yet).
                if (presence > 0f || live != null) frame.longValue = now
            }
        }
    }

    private companion object {
        const val MAX_STEP_SECONDS = 0.05f
        const val FADE_SECONDS = 0.5f
    }
}

private interface VisualizerPainter {
    fun draw(canvas: Canvas, alpha: Float)
}

/**
 * Rounded bars under one shared gradient, with floating peak markers. One paint
 * and one shader for all bars, so the GPU can batch them.
 */
private class SpectrumPainter(
    width: Float,
    private val height: Float,
    private val inset: Float,
    gap: Float,
    private val marker: Float,
    low: Color,
    high: Color,
    peak: Color,
    private val motion: SpectrumMotion
) : VisualizerPainter {
    private val pitch = (width - 2 * inset + gap) / motion.levels.size
    private val barWidth = (pitch - gap).coerceAtLeast(1f)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, height, 0f, 0f,
            intArrayOf(low.copy(alpha = 0.14f).toArgb(), low.copy(alpha = 0.55f).toArgb(), high.toArgb()),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
    }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = peak.toArgb() }

    override fun draw(canvas: Canvas, alpha: Float) {
        barPaint.alpha = (alpha * 255).toInt()
        val radius = barWidth / 2
        // Room for the marker of a full-height bar; at rest each bar is a dot.
        val travel = height - barWidth - 3 * marker
        if (travel <= 0f) return
        for (i in motion.levels.indices) {
            val left = inset + i * pitch
            val top = height - barWidth - travel * motion.levels[i]
            canvas.drawRoundRect(left, top, left + barWidth, height, radius, radius, barPaint)
        }
        for (i in motion.peaks.indices) {
            val peak = motion.peaks[i]
            // Markers dissolve into their bar near the floor.
            val strength = (peak * 8f).coerceAtMost(1f)
            if (strength <= 0.02f) continue
            peakPaint.alpha = (alpha * strength * 255).toInt()
            val left = inset + i * pitch
            val bottom = height - barWidth - travel * peak - marker
            canvas.drawRoundRect(left, bottom - marker, left + barWidth, bottom, marker / 2, marker / 2, peakPaint)
        }
    }
}

/**
 * Translucent waves with a bright crest and a soft glow above it.
 *
 * Drawn as one triangle mesh with a colour per vertex: the gradients, the glow
 * and the antialiased edge are all interpolation, so there is no blur, no
 * offscreen buffer, and no screen-wide path for the CPU to rasterize and upload
 * on every frame, which a 4K panel would not forgive.
 */
private class WavePainter(
    private val width: Float,
    private val height: Float,
    private val line: Float,
    private val glow: Float,
    colors: List<Color>,
    private val motion: WaveMotion
) : VisualizerPainter {
    private val rgb = IntArray(motion.layers) { colors[it].toArgb() and 0xFFFFFF }
    private val vertexCount = motion.layers * (COLUMNS + 1) * ROWS
    private val vertices = FloatArray(vertexCount * 2)

    // Twice what is needed: older platforms size the check by coordinates, not vertices.
    private val vertexColors = IntArray(vertexCount * 2)
    private val indices = ShortArray(motion.layers * COLUMNS * (ROWS - 1) * 6)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
    private val path = Path()

    init {
        var n = 0
        for (layer in 0 until motion.layers) for (column in 0 until COLUMNS) for (row in 0 until ROWS - 1) {
            val a = (layer * (COLUMNS + 1) + column) * ROWS + row
            val b = a + ROWS
            for (vertex in intArrayOf(a, b, a + 1, b, b + 1, a + 1)) indices[n++] = vertex.toShort()
        }
    }

    override fun draw(canvas: Canvas, alpha: Float) {
        val strength = alpha * motion.presence()
        if (strength <= 0f) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            drawPaths(canvas, strength)
            return
        }
        var v = 0
        for (layer in 0 until motion.layers) {
            val fill = argb(layer, strength * FILL_ALPHA)
            val body = argb(layer, strength * CREST_ALPHA)
            val halo = argb(layer, strength * GLOW_ALPHA)
            val clear = argb(layer, 0f)
            val floor = argb(layer, strength * FLOOR_ALPHA)
            for (column in 0..COLUMNS) {
                val x = width * column / COLUMNS
                val y = height - (height - glow) * motion.crest(layer, column.toFloat() / COLUMNS)
                v = vertex(v, x, y - glow, clear)
                v = vertex(v, x, y - line, halo)
                v = vertex(v, x, y, body)
                v = vertex(v, x, y + line, fill)
                v = vertex(v, x, maxOf(height, y + line), floor)
            }
        }
        canvas.drawVertices(
            Canvas.VertexMode.TRIANGLES, vertices.size, vertices, 0, null, 0,
            vertexColors, 0, indices, 0, indices.size, paint
        )
    }

    private fun vertex(at: Int, x: Float, y: Float, color: Int): Int {
        vertices[at] = x
        vertices[at + 1] = y
        vertexColors[at / 2] = color
        return at + 2
    }

    private fun argb(layer: Int, alpha: Float): Int =
        ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24) or rgb[layer]

    /** Hardware canvases ignore drawVertices before Android 10: plain fills there. */
    private fun drawPaths(canvas: Canvas, strength: Float) {
        for (layer in 0 until motion.layers) {
            path.rewind()
            path.moveTo(0f, height)
            for (column in 0..COLUMNS) {
                val y = height - (height - glow) * motion.crest(layer, column.toFloat() / COLUMNS)
                path.lineTo(width * column / COLUMNS, y)
            }
            path.lineTo(width, height)
            path.close()
            paint.color = argb(layer, strength * FILL_ALPHA)
            canvas.drawPath(path, paint)
        }
    }

    private companion object {
        const val COLUMNS = 128
        const val ROWS = 5
        const val FILL_ALPHA = 0.34f
        const val FLOOR_ALPHA = 0.08f
        const val CREST_ALPHA = 0.95f
        const val GLOW_ALPHA = 0.22f
    }
}
