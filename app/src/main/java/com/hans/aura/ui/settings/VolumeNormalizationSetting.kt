package com.hans.aura.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.hans.aura.R
import com.hans.aura.data.Prefs
import com.hans.aura.model.VolumeNormalization
import com.hans.aura.ui.theme.Accent
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.AuraTypography
import com.hans.aura.ui.theme.Border
import com.hans.aura.ui.theme.SurfaceHigh
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary

/** Off / Track / Album: LEFT and RIGHT move between the choices, OK selects one. */
@Composable
internal fun VolumeNormalizationSetting() {
    var selected by remember { mutableStateOf(Prefs.volumeNormalization) }
    Column(Modifier.padding(horizontal = AuraSpacing.md, vertical = AuraSpacing.xs)) {
        Text(
            stringResource(R.string.volume_normalization_title),
            fontSize = AuraTypography.body, color = TextPrimary
        )
        Text(
            stringResource(R.string.volume_normalization_description),
            style = MaterialTheme.typography.bodySmall, color = TextSecondary
        )
        Row(
            Modifier.padding(top = AuraSpacing.xs).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
        ) {
            VolumeNormalization.entries.forEach { mode ->
                Choice(
                    label = stringResource(
                        when (mode) {
                            VolumeNormalization.OFF -> R.string.volume_normalization_off
                            VolumeNormalization.TRACK -> R.string.volume_normalization_track
                            VolumeNormalization.ALBUM -> R.string.volume_normalization_album
                        }
                    ),
                    selected = mode == selected,
                    onSelect = {
                        selected = mode
                        Prefs.volumeNormalization = mode
                    }
                )
            }
        }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onSelect: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val fill = when {
        selected -> Accent
        focused -> AuraColors.FocusedFill
        else -> SurfaceHigh
    }
    Box(
        Modifier
            .heightIn(min = AuraSizes.minTarget)
            .border(
                width = if (focused) AuraSizes.focusBorderLoud else AuraSizes.hairline,
                color = if (focused) AuraColors.CursorRing else Border,
                shape = AuraShapes.control
            )
            // The gap keeps the ring readable around the amber selected choice.
            .padding(AuraSpacing.xxs)
            .background(fill, AuraShapes.control)
            .onFocusChanged { focused = it.isFocused }
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = AuraSpacing.lg, vertical = AuraSpacing.xs),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = AuraTypography.body,
            color = if (selected) AuraColors.OnAccent else TextPrimary
        )
    }
}
