@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package com.hans.aura.ui.playlist

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.model.Playlist
import com.hans.aura.model.Track
import com.hans.aura.ui.common.UiText
import com.hans.aura.ui.common.requestFocusOnFrame
import com.hans.aura.ui.common.resolve
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.Border
import com.hans.aura.ui.theme.Surface
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import com.hans.aura.data.SourceQueries

/**
 * Pick an existing playlist (or type a name for a new one) to add tracks to.
 * Used for "Add current track to playlist" and "Save queue as playlist".
 */
@Composable
fun PlaylistPickerDialog(
    app: AuraApp,
    tracksToAdd: List<Track>,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    // Every mutation below needs a user id; without a session there is nothing
    // to add to, so the dialog simply does not render (it can only be opened
    // while signed in).
    val userId = app.jellyfin.auth.session?.userId ?: return
    // BACK dismisses the dialog; without this it pops the screen underneath.
    androidx.activity.compose.BackHandler { onDismiss() }
    // Pull focus INTO the dialog immediately and trap it here — otherwise the
    // button that opened the dialog keeps focus and OK keeps hitting it.
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) {
        firstFocus.requestFocusOnFrame()
    }
    var playlists by remember { mutableStateOf<List<Playlist>?>(null) }
    var creatingName by remember { mutableStateOf<String?>(null) }
    var newName by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<UiText?>(null) }

    // The name field grabs every D-pad key, so without explicit focus routing
    // DOWN never reached Create and a new playlist could never be made (the
    // user could type a name and then sit there: "doesn't actually add a new
    // playlist"). DOWN/UP jump to the buttons, and the remote's OK submits via
    // the IME Done action as well.
    val createFocus = remember { FocusRequester() }
    val fieldFocus = remember { FocusRequester() }
    var creating by remember { mutableStateOf(false) }
    val submitNew: () -> Unit = {
        val name = newName.trim()
        if (name.isNotBlank()) {
            creating = true
            scope.launch {
                runCatching {
                    app.container.media.createPlaylist(userId, name, tracksToAdd.map { it.id })
                }.onSuccess { created ->
                    android.util.Log.d(
                        "AURA_MENU",
                        "picker created playlist \"$name\" (${created.id}) with ${tracksToAdd.size} track(s)"
                    )
                    onDismiss()
                }.onFailure { e ->
                    // Surface it in the dialog: closing on failure looked like
                    // success (Retrofit bodies throw, but the dialog vanished
                    // before anyone could read the log).
                    android.util.Log.w("AURA_MENU", "create playlist failed: ${e.message}")
                    status = e.message?.let { UiText.Res(R.string.picker_create_failed, listOf(it)) }
                        ?: UiText.Res(R.string.picker_create_rejected)
                    creating = false
                }
            }
        }
    }
    // Put the cursor in the name field as soon as create mode opens.
    LaunchedEffect(creatingName) {
        if (creatingName != null) {
            fieldFocus.requestFocusOnFrame()
        }
    }

    LaunchedEffect(Unit) {
        runCatching {
            SourceQueries.playlists(limit = 100).items
        }.onSuccess {
            playlists = it
        }.onFailure { playlists = emptyList() }
    }

    val loaded = playlists
    Box(
        Modifier
            .fillMaxSize()
            .padding(AuraSpacing.xxl),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier
                .widthIn(max = if (loaded.isNullOrEmpty()) 400.dp else 720.dp)
                .fillMaxWidth()
                .clip(AuraShapes.dialog)
                .background(Surface)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup()
                .padding(AuraSpacing.xl)
        ) {
            androidx.tv.material3.Text(
                if (tracksToAdd.size == 1) stringResource(R.string.menu_add_to_playlist)
                else pluralStringResource(R.plurals.picker_save_tracks, tracksToAdd.size, tracksToAdd.size),
                fontSize = 24.sp, color = TextPrimary
            )
            Spacer(Modifier.height(20.dp))

            // Create-new row (inline for "save queue as" flow too)
            androidx.tv.material3.Button(
                onClick = { creatingName = "" },
                modifier = Modifier.focusRequester(firstFocus)
            ) {
                androidx.tv.material3.Text(stringResource(R.string.picker_new_playlist))
            }
            Spacer(Modifier.height(16.dp))

            if (creatingName != null) {
                androidx.compose.material3.TextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = { androidx.compose.material3.Text(stringResource(R.string.picker_name_hint)) },
                    singleLine = true,
                    enabled = !creating,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    // OK on the remote submits even while the field owns focus.
                    keyboardActions = KeyboardActions(onDone = { submitNew() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(fieldFocus)
                        // Route D-pad out of the text field to the buttons; the
                        // field otherwise swallows every direction key.
                        .focusProperties { down = createFocus }
                        // focusProperties alone is not enough: the text field
                        // consumes arrow keys for caret movement before focus
                        // search runs, so the remote could never reach Create.
                        // Intercept in the preview pass: DOWN jumps to Create,
                        // OK/ENTER submits the name.
                        .onPreviewKeyEvent { e ->
                            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (e.key) {
                                Key.DirectionDown -> {
                                    createFocus.requestFocus()
                                    true
                                }
                                Key.DirectionCenter, Key.Enter -> {
                                    submitNew()
                                    true
                                }
                                else -> false
                            }
                        }
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    androidx.tv.material3.Button(
                        enabled = newName.isNotBlank() && !creating,
                        onClick = submitNew,
                        modifier = Modifier.focusRequester(createFocus)
                    ) { androidx.tv.material3.Text(stringResource(if (creating) R.string.picker_creating else R.string.picker_create)) }
                    androidx.tv.material3.Button(onClick = {
                        firstFocus.requestFocus()
                        creatingName = null
                        newName = ""
                        status = null
                    }) {
                        androidx.tv.material3.Text(stringResource(R.string.action_cancel))
                    }
                }
                Spacer(Modifier.height(20.dp))
            }

            status?.let {
                androidx.tv.material3.Text(it.resolve(), color = TextSecondary, fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
            }

            when {
                loaded == null -> androidx.tv.material3.Text(stringResource(R.string.picker_loading), color = TextSecondary)
                loaded.isEmpty() -> {
                    if (creatingName == null) {
                        androidx.tv.material3.Text(
                            stringResource(R.string.picker_empty),
                            color = TextSecondary
                        )
                    }
                }
                else -> {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .background(Border.copy(alpha = 0.3f), AuraShapes.card)
                            .focusGroup()
                            .verticalScroll(rememberScrollState())
                    ) {
                        loaded.forEach { pl ->
                            var rowFocused by remember(pl.id) { mutableStateOf(false) }
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (rowFocused) Color(0xFF3E362D) else Color.Transparent,
                                        AuraShapes.control
                                    )
                                    .border(
                                        width = if (rowFocused) 2.dp else 0.dp,
                                        color = if (rowFocused) Color(0xFFD6CCBE)
                                        else Color.Transparent,
                                        shape = AuraShapes.control
                                    )
                                    // Must precede the focus target.
                                    .onFocusChanged { rowFocused = it.isFocused }
                                    .clickable {
                                        scope.launch {
                                            runCatching {
                                                app.container.media.addToPlaylist(pl.id, tracksToAdd.map { it.id })
                                            }.onSuccess {
                                                android.util.Log.d(
                                                    "AURA_MENU",
                                                    "picker added ${tracksToAdd.size} track(s) to \"${pl.name}\" (${pl.id})"
                                                )
                                                                                                onDismiss()
                                            }.onFailure { e ->
                                                android.util.Log.w(
                                                    "AURA_MENU",
                                                    "add to \"${pl.name}\" failed: ${e.message}"
                                                )
                                                status = UiText.Res(R.string.picker_add_failed, listOf(e.message))
                                            }
                                        }
                                    }
                                    .padding(horizontal = 20.dp, vertical = 14.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    androidx.tv.material3.Text(
                                        pl.name,
                                        color = TextPrimary,
                                        fontSize = 17.sp,
                                        fontWeight = if (rowFocused) FontWeight.SemiBold
                                        else FontWeight.Normal
                                    )
                                    playlistCountLabel(LocalResources.current, pl.childCount)?.let { label ->
                                        Spacer(Modifier.width(12.dp))
                                        androidx.tv.material3.Text(
                                            label,
                                            color = TextSecondary, fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            androidx.tv.material3.Button(onClick = onDismiss) {
                androidx.tv.material3.Text(stringResource(R.string.action_close))
            }
        }
    }
}

internal fun playlistCountLabel(resources: Resources, childCount: Int?): String? =
    childCount?.let { resources.getQuantityString(R.plurals.track_count, it, it) }
