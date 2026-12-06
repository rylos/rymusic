package com.hans.aura.ui.smart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.tv.material3.MaterialTheme
import coil.compose.AsyncImage
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.SmartField
import com.hans.aura.data.SmartPlaylist
import com.hans.aura.model.Artwork
import com.hans.aura.ui.common.artworkRequest
import com.hans.aura.ui.common.url
import com.hans.aura.ui.theme.SurfaceHigh

/**
 * Artwork of a smart playlist, which has no image on the server: four covers of its
 * own tracks, one when there are fewer, and an icon for its first rule when none has a cover.
 */
@Composable
internal fun SmartCover(app: AuraApp, id: String, serverUrl: String, modifier: Modifier = Modifier) {
    val store = app.container.smartPlaylists
    val index = app.container.libraryIndex
    val rules by store.revision.collectAsState()
    val library by index.revision.collectAsState()
    // Null while loading: the icon must not flash before the covers.
    val cover by produceState<Pair<SmartPlaylist?, List<Artwork>>?>(null, id, rules, library) {
        val playlist = store.find(id)
        value = playlist to playlist?.let { index.smartCovers(it) }.orEmpty()
    }
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().background(SurfaceHigh), Alignment.Center) {
        val (playlist, covers) = cover ?: return@Box
        when {
            covers.size >= 4 -> Column {
                covers.take(4).chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth().weight(1f)) {
                        pair.forEach { CoverImage(it, serverUrl, 240, Modifier.weight(1f).fillMaxHeight()) }
                    }
                }
            }
            covers.isNotEmpty() -> CoverImage(covers.first(), serverUrl, 480, Modifier.fillMaxSize())
            else -> Box(
                Modifier.fillMaxSize().background(
                    Brush.linearGradient(listOf(colors.primary.copy(alpha = 0.45f), colors.primary.copy(alpha = 0.08f)))
                ),
                Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    painterResource(iconOf(playlist)),
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.fillMaxSize(0.4f)
                )
            }
        }
    }
}

@Composable
private fun CoverImage(artwork: Artwork, serverUrl: String, width: Int, modifier: Modifier) = AsyncImage(
    model = artworkRequest(artwork.url(serverUrl, maxWidth = width)),
    contentDescription = null,
    contentScale = ContentScale.Crop,
    modifier = modifier
)

private fun iconOf(playlist: SmartPlaylist?): Int = when (playlist?.rules?.rules?.firstOrNull()?.field) {
    SmartField.FAVORITE -> R.drawable.ic_favorite_fill1
    SmartField.GENRE -> R.drawable.ic_category
    SmartField.ARTIST -> R.drawable.ic_person
    else -> R.drawable.ic_library_music
}
