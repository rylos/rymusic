@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.hans.aura.ui.collection

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.MaterialTheme
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.AuthStore
import com.hans.aura.data.SmartPlaylists
import com.hans.aura.model.Album
import com.hans.aura.model.Artist
import com.hans.aura.model.CollectionItem
import com.hans.aura.model.Playlist
import com.hans.aura.model.Track
import com.hans.aura.data.Mixes
import com.hans.aura.ui.common.BioPreview
import com.hans.aura.ui.common.ConfirmDialog
import com.hans.aura.ui.common.ConnectedAction
import com.hans.aura.ui.common.ConnectedActions
import com.hans.aura.ui.common.ErrorPane
import com.hans.aura.ui.common.LocalArtworkTransition
import com.hans.aura.ui.common.MotionArtwork
import com.hans.aura.ui.common.TrackRow
import com.hans.aura.ui.common.artworkRequest
import com.hans.aura.ui.common.requestFocusOnFrame
import com.hans.aura.ui.common.resolve
import com.hans.aura.ui.common.sharedArtwork
import com.hans.aura.ui.nowplaying.AtmosBadge
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.smart.SmartCover
import com.hans.aura.ui.smart.duplicateSmartPlaylist
import com.hans.aura.ui.theme.AuraDynamicTheme
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.TextSecondary
import com.hans.aura.util.PerfTrace
import kotlinx.coroutines.launch

/**
 * Album or playlist detail: 2-column split layout.
 * Left pane anchors cover art, metadata, bio, and Play/Shuffle/Radio/Back;
 * right pane hosts the scrollable tracklist.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CollectionScreen(
    app: AuraApp,
    collection: CollectionItem,
    player: PlayerConnection,
    onBack: () -> Unit,
    focusTick: Int = 0,
    initialFocus: Boolean = false,
    onOpenArtist: (Artist) -> Unit = {},
    onEditSmartPlaylist: (String) -> Unit = {},
    viewModel: CollectionViewModel = viewModel(
        factory = viewModelFactory {
            initializer { CollectionViewModel(app, collection) }
        }
    )
) {
    val session = app.jellyfin.auth.session ?: return
    val state by viewModel.state.collectAsState()
    val contentReady = state.tracks != null || state.error != null
    LaunchedEffect(contentReady) { if (contentReady) { withFrameNanos { }; PerfTrace.endScreenLoad() } }
    val shown = state.fullItem ?: collection
    val artUrl = shown.artwork?.let { art ->
        AuthStore.imageUrl(session.serverUrl, art.itemId, art.tag, maxWidth = 480)
    }
    AuraDynamicTheme(artUrl) {
        CollectionContent(
            app, collection, player, onBack, focusTick, initialFocus, onOpenArtist, onEditSmartPlaylist, viewModel, state
        )
    }
}

@Composable
private fun CollectionContent(
    app: AuraApp,
    collection: CollectionItem,
    player: PlayerConnection,
    onBack: () -> Unit,
    focusTick: Int,
    initialFocus: Boolean,
    onOpenArtist: (Artist) -> Unit,
    onEditSmartPlaylist: (String) -> Unit,
    viewModel: CollectionViewModel,
    state: CollectionUiState
) {
    val session = app.jellyfin.auth.session ?: return
    val tracks = state.tracks
    var showBio by remember { mutableStateOf(false) }
    var sourceBio by remember(collection.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(collection.id) {
        sourceBio = runCatching { com.hans.aura.data.MusicSources.current?.albumBio(collection.id) }
            .getOrNull()
    }
    val bio = sourceBio?.takeIf { it.isNotBlank() } ?: state.overview
    val currentId by player.current.collectAsState()
    val audioPlaying by player.isPlaying.collectAsState()
    val motionPlaying = audioPlaying || currentId == null
    // A restored back-stack entry only carries id + name + kind; the ViewModel
    // re-hydrates the full item, so type/overview/art checks follow [shown]
    // (the loaded item once it arrives) rather than the stub.
    val shown = state.fullItem ?: collection
    val smart = SmartPlaylists.isSmart(collection.id)
    var confirmDelete by remember { mutableStateOf(false) }
    val deleteFocus = remember { FocusRequester() }
    val atmosAlbumIds = if (shown is Playlist) state.atmosAlbumIds else emptySet()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    val contentFocus = remember { FocusRequester() }
    val playButtonFocus = remember { FocusRequester() }
    val bioFocus = remember { FocusRequester() }
    val focusKeeper = remember { com.hans.aura.ui.common.FocusKeeper() }
    var focusedTrackId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val atmosFiltered = shown is Album && com.hans.aura.data.AtmosFilter.on
    val shownTracks = if (atmosFiltered) tracks?.let { it.filter { track -> com.hans.aura.data.AtmosFilter.keep(track) } } else tracks
    val entryOccurrences = remember(shownTracks) { shownTracks?.let(::entryOccurrences) }
    com.hans.aura.ui.common.RestoreFocusOnBack(focusTick, contentFocus, focusedTrackId, focusKeeper,
        ready = !shownTracks.isNullOrEmpty() || focusedTrackId in SMART_ACTIONS,
        cancelled = shownTracks.isNullOrEmpty() && (shownTracks != null || state.error != null) &&
            focusedTrackId !in SMART_ACTIONS)
    com.hans.aura.ui.common.InitialFocusOnPush(initialFocus, playButtonFocus)

    val colors = MaterialTheme.colorScheme
    DetailBackdrop(
        imageUrl = shown.artwork?.let { art ->
            AuthStore.imageUrl(session.serverUrl, art.itemId, art.tag, maxWidth = 720)
        },
        imageAlpha = 0.16f,
        washAlpha = 0.78f,
        midAlpha = 0.85f
    ) {

        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = AuraSpacing.screenHorizontal, vertical = AuraSpacing.lg),
            horizontalArrangement = Arrangement.spacedBy(AuraSpacing.xl)
        ) {
            // Left pane (~36%): cover, metadata, bio, and action buttons (no fixed height clipping).
            Column(
                modifier = Modifier
                    .weight(0.36f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.Top
            ) {
                shown.artwork?.let { art ->
                    Box(
                        Modifier
                            .size(216.dp)
                            .then(
                                if (LocalArtworkTransition.current == null) Modifier.clip(AuraShapes.cardHero)
                                else Modifier.sharedArtwork(shown.id, AuraShapes.cardHeroRadius)
                            )
                            .background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh)
                    ) {
                        MotionArtwork(
                            itemId = shown.id,
                            posterModel = artworkRequest(AuthStore.imageUrl(session.serverUrl, art.itemId, art.tag, maxWidth = 480)),
                            contentDescription = collection.name,
                            playing = motionPlaying,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Spacer(Modifier.height(AuraSpacing.md))
                }
                if (smart) {
                    Box(
                        Modifier
                            .size(216.dp)
                            .then(
                                if (LocalArtworkTransition.current == null) Modifier.clip(AuraShapes.cardHero)
                                else Modifier.sharedArtwork(shown.id, AuraShapes.cardHeroRadius)
                            )
                    ) { SmartCover(app, shown.id, session.serverUrl) }
                    Spacer(Modifier.height(AuraSpacing.md))
                }
                androidx.tv.material3.Text(
                    when (shown) {
                        is Playlist -> stringResource(if (smart) R.string.smart_label else R.string.kind_playlist)
                        is Album -> shown.year?.toString() ?: stringResource(R.string.kind_album)
                        is com.hans.aura.model.Genre -> stringResource(R.string.kind_album)
                    },
                    fontSize = 13.sp,
                    color = colors.primary
                )
                Spacer(Modifier.height(AuraSpacing.xxs))
                androidx.tv.material3.Text(
                    shown.name,
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.onSurface,
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(AuraSpacing.xs))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.tv.material3.Text(
                        subtitle(LocalResources.current, shown, tracks),
                        fontSize = 14.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (tracks?.any { it.isAtmos } == true) {
                        Spacer(Modifier.width(AuraSpacing.sm))
                        AtmosBadge()
                    }
                }
                bio?.let { text ->
                    BioPreview(text, Modifier.focusRequester(bioFocus)) { showBio = true }
                }
                Spacer(Modifier.height(AuraSpacing.md))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
                ) {
                    ConnectedActions(buildList {
                        add(ConnectedAction(
                            label = stringResource(R.string.action_play),
                            modifier = Modifier.focusRequester(playButtonFocus),
                            primary = true,
                            onClick = { tracks?.let { player.playQueue(it, 0, resume = false) } }
                        ))
                        add(ConnectedAction(
                            label = stringResource(R.string.action_shuffle),
                            onClick = { tracks?.let { player.playQueue(it.shuffled(), 0, resume = false) } }
                        ))
                        if (shown !is Playlist) {
                            add(ConnectedAction(label = stringResource(R.string.action_radio), onClick = {
                                scope.launch {
                                    Mixes.playMix(
                                        media = app.container.media,
                                        player = player,
                                        kind = Mixes.Kind.ALBUM,
                                        seed = shown
                                    )
                                }
                            }))
                        }
                    })
                    if (smart) {
                        ConnectedActions(listOf(
                            ConnectedAction(stringResource(R.string.smart_edit), {
                                focusedTrackId = SMART_EDIT
                                onEditSmartPlaylist(collection.id)
                            }, Modifier.focusRequester(focusKeeper.requesterFor(SMART_EDIT))),
                            ConnectedAction(stringResource(R.string.smart_duplicate), {
                                focusedTrackId = SMART_DUPLICATE
                                duplicateSmartPlaylist(app, collection.id)?.let(onEditSmartPlaylist)
                            }, Modifier.focusRequester(focusKeeper.requesterFor(SMART_DUPLICATE))),
                            ConnectedAction(stringResource(R.string.smart_delete), { confirmDelete = true },
                                Modifier.focusRequester(deleteFocus))
                        ))
                    }
                    androidx.tv.material3.Button(
                        modifier = Modifier.focusProperties { right = contentFocus },
                        onClick = onBack
                    ) { androidx.tv.material3.Text(stringResource(R.string.action_back)) }
                }
            }

            // Right pane (~64%): full-height scrollable tracklist.
            Column(
                modifier = Modifier
                    .weight(0.64f)
                    .fillMaxHeight()
            ) {
                // Edit failures outlive a successful reload (state.error), so
                // prefer them until the next edit asks for user attention.
                val inlineError = state.editError ?: state.error
                if (inlineError != null && shownTracks != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = AuraSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
                    ) {
                        androidx.tv.material3.Text(
                            inlineError.resolve(),
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        // Only a refresh that is still owed gets a Retry:
                        // after UNKNOWN (or a failed reconciliation) removal
                        // stays disabled until a load proves the new order.
                        // Ordinary load errors keep their ErrorPane retry.
                        if (state.editInFlight) {
                            androidx.tv.material3.Button(onClick = { viewModel.retry() }) {
                                androidx.tv.material3.Text(stringResource(R.string.action_retry))
                            }
                        }
                    }
                }

                when {
                    state.error != null && shownTracks == null -> ErrorPane(
                        message = stringResource(if (smart) R.string.smart_unavailable else R.string.error_load),
                        detail = if (smart) null else state.error?.resolve(),
                        onRetry = { viewModel.retry() }
                    )
                    shownTracks == null -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        androidx.tv.material3.Text(stringResource(R.string.loading), color = colors.onSurfaceVariant)
                    }
                    shownTracks.isEmpty() -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        androidx.tv.material3.Text(
                            stringResource(if (atmosFiltered) R.string.collection_empty_atmos else R.string.collection_empty),
                            color = colors.onSurfaceVariant
                        )
                    }
                    else -> LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .focusRequester(contentFocus)
                            .focusRestorer()
                            .focusProperties { left = playButtonFocus },
                        contentPadding = PaddingValues(bottom = AuraSizes.bottomBarClearance)
                    ) {
                        val multiDisc = shown is Album && tracks.orEmpty().spansSeveralDiscs()
                        val rows = tracklistRows(shownTracks, multiDisc)
                        itemsIndexed(
                            items = rows,
                            key = { idx, row ->
                                when (row) {
                                    is TracklistRow.Disc -> "disc_${row.number}"
                                    is TracklistRow.Track -> "track_${row.track.id}_$idx"
                                }
                            },
                            contentType = { _, row ->
                                if (row is TracklistRow.Disc) "disc" else "track"
                            }
                        ) { rowIndex, row ->
                            if (row is TracklistRow.Disc) {
                                DiscHeader(row.number, first = rowIndex == 0)
                                return@itemsIndexed
                            }
                            val (i, number, track) = row as TracklistRow.Track
                            // A playlist can repeat a song: each entry gets its
                            // own focus id so focus returns to the exact entry.
                            val occurrence = entryOccurrences?.getOrNull(i) ?: 0
                            // A removal in flight owns the list until its
                            // refresh lands: no further occurrence may be
                            // resolved against the pre-edit order.
                            val removeFromPlaylist: (() -> Unit)? =
                                if (shown is Playlist && !smart && !state.editInFlight) {
                                    {
                                        viewModel.removeFromPlaylist(
                                            trackId = track.id,
                                            occurrence = occurrence
                                        )
                                    }
                                } else null
                            TrackRow(
                                index = number,
                                track = track,
                                isCurrent = track.id == currentId?.id,
                                atmos = track.albumId?.let { it in atmosAlbumIds } == true,
                                onClick = { player.playQueue(shownTracks, i, resume = true) },
                                focusKeeper = focusKeeper,
                                onFocused = { focusedTrackId = it },
                                focusId = trackRowFocusId(track.id, occurrence),
                                onRemove = removeFromPlaylist,
                                onLongPress = {
                                    com.hans.aura.ui.common.ContextMenuHost.open(
                                        com.hans.aura.ui.common.ContextMenus.forTrack(
                                            app, player, scope, track,
                                            onOpenArtist = onOpenArtist,
                                            onOpenCollection = null,
                                            onRemoveFromPlaylist = removeFromPlaylist,
                                            // A move resolves a visible row
                                            // against the server list; while an
                                            // edit is in flight that list is
                                            // already changing, so offer no
                                            // moves until the refresh lands.
                                            playlistMove = if (shown is Playlist && !smart && !state.editInFlight) {
                                                com.hans.aura.ui.common.ContextMenus.PlaylistMove(
                                                    playlistId = collection.id,
                                                    itemId = track.id,
                                                    index = i,
                                                    size = shownTracks.size,
                                                    onMoved = { viewModel.refresh() }
                                                )
                                            } else null
                                        )
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        if (confirmDelete) {
            ConfirmDialog(
                title = stringResource(R.string.smart_delete_title, shown.name),
                message = stringResource(R.string.smart_delete_message),
                confirmLabel = stringResource(R.string.smart_delete),
                cancelLabel = stringResource(R.string.smart_cancel),
                onConfirm = {
                    onBack()
                    app.container.smartPlaylists.delete(collection.id)
                },
                onDismiss = {
                    confirmDelete = false
                    scope.launch { deleteFocus.requestFocusOnFrame() }
                }
            )
        }

        val shownBio = bio
        if (showBio && shownBio != null) {
            com.hans.aura.ui.common.BioDialog(
                title = shown.name,
                subtitle = (shown as? Album)?.albumArtist,
                text = shownBio,
                onDismiss = {
                    showBio = false
                    scope.launch { bioFocus.requestFocusOnFrame() }
                }
            )
        }
    }
}

/** Focus ids of the actions that open the editor, so BACK returns to the one that was pressed. */
private const val SMART_EDIT = "smart-edit"
private const val SMART_DUPLICATE = "smart-duplicate"
private val SMART_ACTIONS = setOf(SMART_EDIT, SMART_DUPLICATE)

/** "Disc N" label with a hairline rule, inset to line up with the track numbers. */
@Composable
private fun DiscHeader(number: Int, first: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(
                start = AuraSpacing.lg,
                end = AuraSpacing.lg,
                top = if (first) AuraSpacing.xs else AuraSpacing.lg,
                bottom = AuraSpacing.xs
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        androidx.tv.material3.Text(
            stringResource(R.string.collection_disc, number),
            style = MaterialTheme.typography.titleSmall,
            color = TextSecondary
        )
        Spacer(Modifier.width(AuraSpacing.sm))
        Box(
            Modifier
                .weight(1f)
                .height(AuraSizes.hairline)
                .background(TextSecondary.copy(alpha = 0.24f))
        )
    }
}

/** For each entry, how many earlier entries share its track id (one pass). */
internal fun entryOccurrences(tracks: List<Track>): IntArray {
    val seen = HashMap<String, Int>()
    return IntArray(tracks.size) { i -> seen.merge(tracks[i].id, 1, Int::plus)!! - 1 }
}

/** First entry keeps the plain track id; later repeats of it get their own. */
internal fun trackRowFocusId(trackId: String, occurrence: Int): String =
    if (occurrence == 0) trackId else "$trackId#$occurrence"

internal fun subtitle(resources: Resources, collection: CollectionItem, tracks: List<Track>?): String {
    val expected = (collection as? Album)?.childCount ?: (collection as? Playlist)?.childCount ?: 0
    val count = tracks?.size ?: expected
    val kind = when {
        collection is Playlist -> resources.getQuantityString(R.plurals.track_count, count, count)
        expected > count -> resources.getQuantityString(R.plurals.song_count_partial, expected, count, expected)
        else -> resources.getQuantityString(R.plurals.song_count, count, count)
    }
    val artist = (collection as? Album)?.albumArtist?.let { " \u00B7 $it" } ?: ""
    return "$kind$artist"
}
