package com.hans.aura.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.LibraryIndex
import com.hans.aura.data.Prefs
import com.hans.aura.ui.common.relativeTime
import com.hans.aura.ui.theme.AuraSpacing

/** Settings > Library: the local index switch and what the index is doing. */
@Composable
internal fun LibraryIndexSetting(app: AuraApp) {
    if (app.container.source.id != "jellyfin") return
    val index = app.container.libraryIndex
    val status by index.status.collectAsState()
    var on by remember { mutableStateOf(Prefs.libraryIndex) }
    Spacer(Modifier.height(AuraSpacing.md))
    SettingsToggleRow(
        title = stringResource(R.string.index_title),
        subtitle = if (on) statusText(status) else stringResource(R.string.index_off),
        checked = on
    ) {
        on = !on
        Prefs.libraryIndex = on
        if (on) index.refresh() else index.switchedOff()
    }
}

@Composable
private fun statusText(status: LibraryIndex.Status): String = when (status) {
    LibraryIndex.Status.Idle -> stringResource(R.string.index_starting)
    is LibraryIndex.Status.Syncing -> stringResource(
        if (status.firstSync) R.string.index_building else R.string.index_updating, status.done, status.total
    )
    is LibraryIndex.Status.Ready -> pluralStringResource(
        R.plurals.index_ready, status.tracks, status.tracks, relativeTime(LocalResources.current, status.refreshedAtMs)
    )
    is LibraryIndex.Status.Failed -> stringResource(
        if (status.ready) R.string.index_refresh_failed else R.string.index_build_failed
    )
}
