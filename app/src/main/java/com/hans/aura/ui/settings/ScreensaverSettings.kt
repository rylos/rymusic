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
import com.hans.aura.data.ScreensaverContent
import com.hans.aura.ui.common.ConnectedAction
import com.hans.aura.ui.common.ConnectedActions
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary

/** Settings > Screensaver: what it shows, and whether it also appears over the app. */
@Composable
internal fun ScreensaverSettings() {
    var content by remember { mutableStateOf(Prefs.screensaverContent) }
    var inApp by remember { mutableStateOf(Prefs.screensaverInApp) }
    Column {
        Text(
            stringResource(R.string.screensaver_title),
            style = MaterialTheme.typography.headlineSmall,
            color = TextPrimary
        )
        Text(
            stringResource(R.string.screensaver_hint),
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        Spacer(Modifier.height(AuraSpacing.xs))
        ConnectedActions(
            ScreensaverContent.entries.map { option ->
                ConnectedAction(
                    label = stringResource(option.label),
                    onClick = {
                        content = option
                        Prefs.screensaverContent = option
                    },
                    modifier = Modifier.semantics { selected = option == content },
                    primary = option == content
                )
            }
        )
        Spacer(Modifier.height(AuraSpacing.xs))
        Text(
            stringResource(content.description),
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        Spacer(Modifier.height(AuraSpacing.xs))
        SettingsToggleRow(
            title = stringResource(R.string.screensaver_in_app),
            subtitle = stringResource(R.string.screensaver_in_app_description),
            checked = inApp,
            onToggle = {
                inApp = !inApp
                Prefs.screensaverInApp = inApp
            }
        )
        Spacer(Modifier.height(AuraSpacing.xl))
    }
}

private val ScreensaverContent.label: Int
    get() = when (this) {
        ScreensaverContent.COVER -> R.string.screensaver_cover
        ScreensaverContent.LYRICS -> R.string.screensaver_lyrics
        ScreensaverContent.VISUALIZER -> R.string.screensaver_visualizer
    }

private val ScreensaverContent.description: Int
    get() = when (this) {
        ScreensaverContent.COVER -> R.string.screensaver_cover_description
        ScreensaverContent.LYRICS -> R.string.screensaver_lyrics_description
        ScreensaverContent.VISUALIZER -> R.string.screensaver_visualizer_description
    }
