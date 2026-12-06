package com.hans.aura.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.hans.aura.R
import com.hans.aura.data.Prefs
import com.hans.aura.data.VisualizerStyle
import com.hans.aura.ui.common.ConnectedAction
import com.hans.aura.ui.common.ConnectedActions
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary

/** Settings > Visualizer: one of four styles, with a line about the chosen one. */
@Composable
internal fun VisualizerSettings() {
    var style by remember { mutableStateOf(Prefs.visualizerStyle) }
    Column {
        Text(
            stringResource(R.string.visualizer_title),
            style = MaterialTheme.typography.headlineSmall,
            color = TextPrimary
        )
        Spacer(Modifier.height(AuraSpacing.xs))
        ConnectedActions(
            VisualizerStyle.entries.map { option ->
                ConnectedAction(
                    label = stringResource(option.label),
                    onClick = {
                        style = option
                        Prefs.visualizerStyle = option
                    },
                    modifier = Modifier.semantics { selected = option == style },
                    primary = option == style
                )
            }
        )
        Spacer(Modifier.height(AuraSpacing.xs))
        Text(
            stringResource(style.description),
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        Spacer(Modifier.height(AuraSpacing.xl))
    }
}

private val VisualizerStyle.label: Int
    get() = when (this) {
        VisualizerStyle.OFF -> R.string.visualizer_off
        VisualizerStyle.SPECTRUM -> R.string.visualizer_spectrum
        VisualizerStyle.WAVE -> R.string.visualizer_wave
        VisualizerStyle.WAVEFORM -> R.string.visualizer_waveform
    }

private val VisualizerStyle.description: Int
    get() = when (this) {
        VisualizerStyle.OFF -> R.string.visualizer_off_description
        VisualizerStyle.SPECTRUM -> R.string.visualizer_spectrum_description
        VisualizerStyle.WAVE -> R.string.visualizer_wave_description
        VisualizerStyle.WAVEFORM -> R.string.visualizer_waveform_description
    }
