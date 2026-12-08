package com.hans.aura.ui.screensaver

import android.os.SystemClock
import android.text.format.DateFormat
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.hans.aura.AuraApp
import com.hans.aura.data.Prefs
import com.hans.aura.data.ScreensaverContent
import com.hans.aura.data.VisualizerStyle
import com.hans.aura.model.Track
import com.hans.aura.playback.AudioTap
import com.hans.aura.ui.common.artworkRequest
import com.hans.aura.ui.common.url
import com.hans.aura.ui.nowplaying.LyricsPane
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.theme.AuraDynamicTheme
import com.hans.aura.ui.theme.AuraMotion
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.artworkWash
import com.hans.aura.ui.visualizer.Visualizer
import java.util.Date
import kotlin.math.abs
import kotlinx.coroutines.delay

/** Brightest anything gets: the picture can stay up for a whole evening. */
private const val DIM = 0.7f
private const val VISUALIZER_DIM = 0.55f

/** The title drifts in this upper part of the screen; the visualizer stays below it. */
internal const val TITLE_BAND = 0.34f

/** Ten small steps a second look continuous at this speed and leave the GPU idle in between. */
private const val DRIFT_STEP_MS = 100L

// Prime seconds, so that the path across the screen takes more than a day to repeat.
internal const val DRIFT_X_MS = 421_000L
internal const val DRIFT_Y_MS = 263_000L

/** A pause this long is no longer a pause: the clock takes over. */
internal const val PAUSE_GRACE_MS = 60_000L

/**
 * The whole screensaver, for the system's dream and for the one inside the app.
 *
 * Shows what the app's current player plays, and a clock otherwise. Without a
 * session there is only the clock, so nothing of a former profile can appear.
 */
@Composable
internal fun ScreensaverScreen(app: AuraApp, modifier: Modifier = Modifier) {
    // SessionActions empties this before it changes the credentials read below.
    val player by app.container.player.collectAsState()
    val serverUrl = player?.let { app.jellyfin.auth.session?.serverUrl }
    val drift = rememberDriftClock()
    Box(modifier.fillMaxSize().background(Color.Black)) {
        val connection = player
        val track = connection?.let { rememberPlayingTrack(it) }
        if (connection == null || serverUrl == null || track == null) {
            Drifting(drift) { Clock() }
        } else {
            AuraDynamicTheme(track.albumArtwork?.url(serverUrl, maxWidth = 480)) {
                MusicFace(app, connection, track, serverUrl, drift)
            }
        }
    }
}

/** The current track while it plays and for [PAUSE_GRACE_MS] after. */
@Composable
private fun rememberPlayingTrack(player: PlayerConnection): Track? {
    val track by player.current.collectAsState()
    val isPlaying by player.isPlaying.collectAsState()
    var recent by remember(player) { mutableStateOf(player.isPlaying.value) }
    LaunchedEffect(player, isPlaying) {
        if (!isPlaying) delay(PAUSE_GRACE_MS)
        recent = isPlaying
    }
    return track.takeIf { recent }
}

/**
 * What can be shown of the chosen [content]. The cover stands in for lyrics that
 * do not exist (or are not timed) and for a bitstream the visualizer cannot read.
 */
internal fun availableContent(
    content: ScreensaverContent,
    hasSyncedLyrics: Boolean,
    bitstream: Boolean
): ScreensaverContent = when {
    content == ScreensaverContent.LYRICS && !hasSyncedLyrics -> ScreensaverContent.COVER
    content == ScreensaverContent.VISUALIZER && bitstream -> ScreensaverContent.COVER
    else -> content
}

/** The live style chosen for Now Playing, or waves when that has none. */
internal fun screensaverVisualizer(style: VisualizerStyle): VisualizerStyle =
    if (style == VisualizerStyle.SPECTRUM) style else VisualizerStyle.WAVE

@Composable
private fun MusicFace(
    app: AuraApp,
    player: PlayerConnection,
    track: Track,
    serverUrl: String,
    drift: LongState
) {
    val colors = MaterialTheme.colorScheme
    val content = remember { Prefs.screensaverContent }
    var syncedLyrics by remember(track.id) { mutableStateOf(false) }
    val bitstream = content == ScreensaverContent.VISUALIZER && rememberBitstream(app.container.audioTap)
    val shown = availableContent(content, syncedLyrics, bitstream)
    Box(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.artworkWash, Color.Black)))
    ) {
        when (shown) {
            ScreensaverContent.COVER -> Drifting(drift) {
                Crossfade(track, animationSpec = AuraMotion.scheme.slowEffectsSpec(), label = "screensaverCover") {
                    Cover(it, serverUrl)
                }
            }
            ScreensaverContent.VISUALIZER -> {
                val style = remember { screensaverVisualizer(Prefs.visualizerStyle) }
                val isPlaying by player.isPlaying.collectAsState()
                Visualizer(
                    style = style,
                    tap = app.container.audioTap,
                    isPlaying = isPlaying,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .fillMaxHeight(1f - TITLE_BAND)
                        .graphicsLayer {
                            // The bars stand in fixed columns; the waves move by themselves.
                            if (style == VisualizerStyle.SPECTRUM) {
                                val sway = driftFraction(drift.longValue, DRIFT_Y_MS) - 0.5f
                                translationX = sway * AuraSpacing.xl.toPx()
                            }
                        },
                    alpha = { VISUALIZER_DIM }
                )
                Drifting(drift, Modifier.fillMaxHeight(TITLE_BAND)) { TrackTitle(track) }
            }
            ScreensaverContent.LYRICS -> Unit
        }
        // Also composed without lyrics, because it is what loads them.
        if (content == ScreensaverContent.LYRICS) {
            Drifting(drift, alpha = if (shown == ScreensaverContent.LYRICS) 1f else 0f) {
                Box(Modifier.fillMaxWidth(0.75f).fillMaxHeight(0.9f).dimmedWithSoftEdges()) {
                    LyricsPane(
                        app,
                        player,
                        ambient = true,
                        syncedOnly = true,
                        onAvailability = { syncedLyrics = it }
                    )
                }
            }
        }
    }
}

@Composable
private fun Cover(track: Track, serverUrl: String) {
    Column(Modifier.width(AuraSizes.artworkLarge)) {
        track.albumArtwork?.let { artwork ->
            // The two sizes Now Playing loads, so this adds no downloads to it.
            AsyncImage(
                model = artworkRequest(
                    artwork.url(serverUrl, maxWidth = 800),
                    placeholderKey = artwork.url(serverUrl, maxWidth = 480)
                ),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(AuraSizes.artworkLarge).clip(AuraShapes.card)
            )
            Spacer(Modifier.height(AuraSpacing.md))
        }
        TrackTitle(track)
    }
}

@Composable
private fun TrackTitle(track: Track) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.width(AuraSizes.artworkLarge)) {
        Text(
            track.name,
            style = MaterialTheme.typography.headlineSmall,
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(AuraSpacing.xxs))
        Text(
            track.artistNames,
            style = MaterialTheme.typography.titleMedium,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun Clock() {
    val context = LocalContext.current
    val time by produceState(DateFormat.getTimeFormat(context).format(Date())) {
        while (true) {
            delay(60_000L - System.currentTimeMillis() % 60_000L)
            value = DateFormat.getTimeFormat(context).format(Date())
        }
    }
    Text(time, style = MaterialTheme.typography.displayLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Whether the player sends a bitstream. Polled: the tap is written on the playback thread. */
@Composable
private fun rememberBitstream(tap: AudioTap): Boolean {
    val encoded by produceState(tap.encoded, tap) {
        while (true) {
            value = tap.encoded
            delay(1_000L)
        }
    }
    return encoded
}

@Composable
private fun rememberDriftClock(): LongState {
    val clock = remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    LaunchedEffect(clock) {
        while (true) {
            delay(DRIFT_STEP_MS)
            clock.longValue = SystemClock.uptimeMillis()
        }
    }
    return clock
}

/** 0 to 1 and back once per [periodMs], at constant speed so that no spot is favoured. */
internal fun driftFraction(timeMs: Long, periodMs: Long): Float =
    1f - abs(2f * (timeMs % periodMs) / periodMs - 1f)

/**
 * Moves [content] slowly through all the room it leaves free. The [clock] is read
 * in the layer block only: a step moves a finished layer, without recomposition,
 * layout or drawing.
 */
@Composable
private fun Drifting(
    clock: LongState,
    modifier: Modifier = Modifier,
    alpha: Float = DIM,
    content: @Composable () -> Unit
) {
    Layout(
        content = { Box { content() } },
        modifier = modifier.fillMaxSize().padding(horizontal = AuraSpacing.xxl, vertical = AuraSpacing.lg)
    ) { measurables, constraints ->
        val child = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val freeX = constraints.maxWidth - child.width
        val freeY = constraints.maxHeight - child.height
        layout(constraints.maxWidth, constraints.maxHeight) {
            child.placeWithLayer(0, 0) {
                translationX = freeX * driftFraction(clock.longValue, DRIFT_X_MS)
                translationY = freeY * driftFraction(clock.longValue, DRIFT_Y_MS)
                this.alpha = alpha
            }
        }
    }
}

/** Lines fade in and out at the ends of the pane instead of being cut off. */
private fun Modifier.dimmedWithSoftEdges(): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val lit = Color.Black.copy(alpha = DIM)
        val mask = Brush.verticalGradient(
            0f to Color.Transparent, 0.15f to lit, 0.8f to lit, 1f to Color.Transparent
        )
        onDrawWithContent {
            drawContent()
            drawRect(mask, blendMode = BlendMode.DstIn)
        }
    }
