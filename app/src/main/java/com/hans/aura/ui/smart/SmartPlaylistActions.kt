package com.hans.aura.ui.smart

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.Prefs
import com.hans.aura.data.SourceQueries
import com.hans.aura.model.CollectionItem
import com.hans.aura.model.Playlist
import com.hans.aura.model.Track
import com.hans.aura.ui.common.ContextAction
import com.hans.aura.ui.common.ContextMenuHost
import com.hans.aura.ui.common.ContextMenuSpec
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** This profile's smart playlists as cards; none while the index they need is off. */
@Composable
internal fun rememberSmartPlaylists(app: AuraApp, enabled: Boolean): List<Playlist> {
    if (!enabled || !Prefs.libraryIndex) return emptyList()
    val store = app.container.smartPlaylists
    val revision by store.revision.collectAsState()
    return remember(store, revision) { store.all().map { Playlist(id = it.id, name = it.name) } }
}

/** Copies the playlist and returns the copy's id, ready to be edited. */
internal fun duplicateSmartPlaylist(app: AuraApp, id: String): String? {
    val store = app.container.smartPlaylists
    val original = store.find(id) ?: return null
    return store.duplicate(id, app.getString(R.string.smart_copy_name, original.name))?.id
}

/**
 * Long-press menu of a smart playlist card. [beforeDelete] moves focus off the card
 * while it still exists.
 */
internal fun smartPlaylistMenu(
    app: AuraApp,
    player: PlayerConnection,
    scope: CoroutineScope,
    playlist: CollectionItem,
    onEdit: (String) -> Unit,
    beforeDelete: suspend () -> Unit
): ContextMenuSpec {
    val invoker = ContextMenuHost.lastInvoker
    fun withTracks(use: (List<Track>) -> Unit) {
        scope.launch {
            try {
                SourceQueries.collectionTracks(playlist).takeIf { it.isNotEmpty() }?.let(use)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                AuraLog.w(AuraTag.MENU, "smart playlist ${playlist.id} has no tracks: ${e.message}")
            }
        }
    }

    val confirmDelete = ContextMenuSpec(
        title = app.getString(R.string.smart_delete_title, playlist.name),
        actions = listOf(
            ContextAction(app.getString(R.string.smart_cancel), R.drawable.ic_close) {},
            ContextAction(app.getString(R.string.smart_delete), R.drawable.ic_delete) {
                scope.launch {
                    beforeDelete()
                    app.container.smartPlaylists.delete(playlist.id)
                }
            }
        )
    )
    return ContextMenuSpec(
        title = playlist.name,
        subtitle = app.getString(R.string.smart_label),
        actions = listOf(
            ContextAction(app.getString(R.string.smart_play), R.drawable.ic_play_arrow) {
                withTracks { player.playQueue(it, 0, resume = false) }
            },
            ContextAction(app.getString(R.string.smart_shuffle), R.drawable.ic_shuffle) {
                withTracks { player.playQueue(it.shuffled(), 0, resume = false) }
            },
            ContextAction(app.getString(R.string.smart_edit), R.drawable.ic_nav_settings) { onEdit(playlist.id) },
            ContextAction(app.getString(R.string.smart_duplicate), R.drawable.ic_playlist_add) {
                duplicateSmartPlaylist(app, playlist.id)?.let(onEdit)
            },
            ContextAction(app.getString(R.string.smart_delete), R.drawable.ic_delete) {
                // The first menu has already handed its invoker back.
                ContextMenuHost.lastInvoker = invoker
                ContextMenuHost.open(confirmDelete)
            }
        )
    )
}
