package com.hans.aura.ui.visualizer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hans.aura.model.Track
import com.hans.aura.playback.TrackWaveform
import com.hans.aura.playback.TrackWaveforms

/**
 * The waveform of [track] once it is known, else null. Loading stops when the
 * track changes, the caller leaves the composition or the app is hidden.
 */
@Composable
internal fun rememberTrackWaveform(
    waveforms: TrackWaveforms,
    track: Track?,
    enabled: Boolean
): TrackWaveform? {
    if (!enabled || track == null) return null
    var waveform by remember(waveforms, track.id) { mutableStateOf<TrackWaveform?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(waveforms, track.id, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (waveform == null) waveform = waveforms.load(track)
        }
    }
    return waveform
}
