@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.hans.aura.ui.home

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.MaterialTheme
import coil.compose.AsyncImage
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.AtmosFilter
import com.hans.aura.model.Album
import com.hans.aura.model.Artist
import com.hans.aura.model.CollectionItem
import com.hans.aura.model.Genre
import com.hans.aura.model.MediaItem
import com.hans.aura.model.Playlist
import com.hans.aura.model.Track
import com.hans.aura.ui.common.ErrorPane
import com.hans.aura.ui.common.FocusKeeper
import com.hans.aura.ui.common.ItemShelf
import com.hans.aura.ui.common.LocalArtworkSource
import com.hans.aura.ui.common.RestoreFocusOnBack
import com.hans.aura.ui.common.artistArtworkKey
import com.hans.aura.ui.common.artworkRequest
import com.hans.aura.ui.common.contextMenuKeys
import com.hans.aura.ui.common.rememberAtmosAlbumIds
import com.hans.aura.ui.common.listMotionWindow
import com.hans.aura.ui.common.resolve
import com.hans.aura.ui.common.sharedArtistPortrait
import com.hans.aura.ui.common.sharedArtwork
import com.hans.aura.ui.common.url
import com.hans.aura.ui.nowplaying.AtmosBadge
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.theme.Accent
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraDynamicTheme
import com.hans.aura.ui.theme.artworkWash
import com.hans.aura.ui.theme.AuraMotion
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.AuraTypography
import com.hans.aura.ui.theme.Surface
import com.hans.aura.ui.theme.SurfaceHigh
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary
import kotlinx.coroutines.flow.first

private data class HomeRow(
    val key: String,
    val contentType: String,
    val items: List<MediaItem>?,
    val content: @Composable LazyItemScope.(Int, FocusKeeper) -> Unit
)

private fun keepForHome(item: MediaItem): Boolean = AtmosFilter.keep(item)

internal fun collectionMenuTarget(item: MediaItem): CollectionItem? = item as? CollectionItem

@Composable
fun HomeScreen(
    app: AuraApp,
    player: PlayerConnection,
    onSignOut: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenCollection: (CollectionItem) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onPlayTrack: (track: Track, queue: List<Track>, index: Int) -> Unit,
    refreshKey: Int = 0,
    focusTick: Int = 0,
    viewModel: HomeViewModel = viewModel(
        key = "home:${app.jellyfin.auth.session?.userId ?: "anon"}",
        factory = viewModelFactory { initializer { HomeViewModel(app) } }
    )
) {
    val session = app.jellyfin.auth.session ?: return
    val serverUrl = session.serverUrl
    val state by viewModel.state.collectAsState()
    ReportDrawnWhen { !state.allShelvesEmpty || state.error != null }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val atmosAlbumIds = rememberAtmosAlbumIds(session.userId)

    LaunchedEffect(refreshKey) { viewModel.onRefreshKey(refreshKey) }

    val quickAccessItems = remember(state) {
        state.quickAccess.filter(::keepForHome)
    }
    val itemsById = remember(state) {
        buildMap {
            // quickAccess included: a focused quick tile must drive the hero
            // preview exactly like a focused shelf card does.
            listOf(
                state.recentlyPlayed,
                state.recentArtists,
                state.recentAlbums,
                state.atmosAlbums,
                state.artists,
                state.playlists,
                state.quickAccess
            ).forEach { list ->
                list?.forEach { put(it.id, it) }
            }
        }
    }
    val contentFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusKeepers = remember { mutableMapOf<String, FocusKeeper>() }
    fun keeperForShelf(key: String) = focusKeepers.getOrPut(key) { FocusKeeper() }
    var focusedCardId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var focusedShelfKey by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val activePreview = focusedCardId?.removePrefix("qa:")?.let(itemsById::get)
        ?: quickAccessItems.firstOrNull() ?: state.recentAlbums?.firstOrNull()
    val listState = rememberLazyListState()
    val motionWindow by remember(listState) {
        derivedStateOf { listMotionWindow(listState.layoutInfo) }
    }
    // The hero showcases only while quick access holds focus (or nothing has
    // been focused yet). Selecting the home-screen rows collapses it upward
    // and fades it out; highlighting any quick tile brings it right back.
    val heroShown = focusedShelfKey == null || focusedShelfKey == "quickAccess"
    val artworkSource = LocalArtworkSource.current
    val heroToken = currentCompositeKeyHashCode

    fun trackMenu(track: MediaItem) {
        if (track !is Track) return
        com.hans.aura.ui.common.ContextMenuHost.open(
            com.hans.aura.ui.common.ContextMenus.forTrack(
                app, player, scope, track,
                onOpenArtist = onOpenArtist, onOpenCollection = onOpenCollection
            )
        )
    }

    fun albumMenu(item: MediaItem) {
        val collection = collectionMenuTarget(item) ?: return
        com.hans.aura.ui.common.ContextMenuHost.open(
            com.hans.aura.ui.common.ContextMenus.forAlbum(
                app, player, scope, collection, onOpenArtist = onOpenArtist
            )
        )
    }

    fun openItem(item: MediaItem, shelfList: List<MediaItem>?, idx: Int) {
        when (item) {
            is Artist -> onOpenArtist(item)
            is Track -> {
                val queue = shelfList?.filterIsInstance<Track>() ?: listOf(item)
                val index = queue.indexOf(item).takeIf { it >= 0 } ?: idx.coerceAtLeast(0)
                onPlayTrack(item, queue, index)
            }
            is Album -> onOpenCollection(item)
            is Playlist -> onOpenCollection(item)
            is Genre -> onOpenCollection(item)
        }
    }

    fun onItemFocused(id: String, shelf: String) {
        focusedCardId = id
        focusedShelfKey = shelf
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(top = AuraSpacing.xs)
            .focusRequester(contentFocus)
            .focusRestorer()
    ) {
        if (!state.loading && state.error != null && state.allShelvesEmpty) {
            ErrorPane(
                message = stringResource(R.string.error_load),
                detail = state.error?.resolve(),
                onRetry = { viewModel.retry() }
            )
            return@Column
        }

        val rows = buildList {
            fun homeItem(
                key: String,
                contentType: String,
                items: List<MediaItem>? = null,
                content: @Composable LazyItemScope.(Int, FocusKeeper) -> Unit
            ) {
                add(HomeRow(key, contentType, items, content))
            }

            if (!state.loading && state.error != null) {
                homeItem(key = "partialError", contentType = "error") { _, _ ->
                    ErrorPane(
                        message = stringResource(R.string.home_partial_error),
                        onRetry = { viewModel.retry() },
                        modifier = Modifier.height(200.dp)
                    )
                }
            }

            if (quickAccessItems.isNotEmpty()) {
                homeItem(key = "quickAccess", contentType = "quickAccess", items = quickAccessItems) { _, focusKeeper ->
                    QuickAccessGrid(
                        items = quickAccessItems,
                        serverUrl = serverUrl,
                        atmosAlbumIds = atmosAlbumIds,
                        focusKeeper = focusKeeper,
                        onFocused = { onItemFocused(it, "quickAccess") },
                        onOpen = { item, tileToken ->
                            artworkSource?.value = if (heroShown && activePreview?.id == item.id) {
                                heroToken
                            } else {
                                tileToken
                            }
                            openItem(item, listOf(item), 0)
                        },
                        onLongPress = { item ->
                            when (item) {
                                is Artist -> Unit
                                is Track -> trackMenu(item)
                                is Album -> albumMenu(item)
                                is Playlist -> albumMenu(item)
                                is Genre -> albumMenu(item)
                            }
                        }
                    )
                    Spacer(Modifier.height(AuraSpacing.lg))
                }
            }

            // History shelves only exist on a backend that records play history.
            if (!state.recentlyPlayed.isNullOrEmpty()) {
                homeItem(key = "shelf_recent_played", contentType = "shelf", items = state.recentlyPlayed) { index, focusKeeper ->
                    MotionShelf(
                        animate = index in motionWindow,
                        title = stringResource(R.string.home_recently_played),
                        items = state.recentlyPlayed,
                        showLoading = state.loading,
                        serverUrl = serverUrl,
                        focusKeeper = focusKeeper,
                        onFocused = { onItemFocused(it, "shelf_recent_played") },
                        onLongPress = { trackMenu(it) },
                        onOpen = { item, idx ->
                            (item as? Track)?.let { track ->
                                val queue = (state.recentlyPlayed ?: listOf(track)).filterIsInstance<Track>()
                                val index = queue.indexOf(track).takeIf { it >= 0 } ?: idx
                                onPlayTrack(track, queue, index)
                            }
                        }
                    )
                }
            }
            if (!state.recentArtists.isNullOrEmpty()) {
                homeItem(key = "shelf_recent_artists", contentType = "shelf", items = state.recentArtists) { index, focusKeeper ->
                    MotionShelf(
                        animate = index in motionWindow,
                        title = stringResource(R.string.home_recent_artists),
                        items = state.recentArtists,
                        showLoading = state.loading,
                        serverUrl = serverUrl,
                        focusKeeper = focusKeeper,
                        onFocused = { onItemFocused(it, "shelf_recent_artists") },
                        onOpen = { item, _ -> (item as? Artist)?.let(onOpenArtist) }
                    )
                }
            }
            homeItem(key = "shelf_recent_albums", contentType = "shelf", items = state.recentAlbums) { index, focusKeeper ->
                MotionShelf(
                    animate = index in motionWindow,
                    title = stringResource(R.string.home_recently_added),
                    items = state.recentAlbums,
                    showLoading = state.loading,
                    serverUrl = serverUrl,
                    focusKeeper = focusKeeper,
                    onFocused = { onItemFocused(it, "shelf_recent_albums") },
                    onLongPress = { albumMenu(it) },
                    onOpen = { item, _ -> (item as? CollectionItem)?.let(onOpenCollection) }
                )
            }
            homeItem(key = "shelf_atmos", contentType = "shelf", items = state.atmosAlbums) { index, focusKeeper ->
                MotionShelf(
                    animate = index in motionWindow,
                    title = stringResource(R.string.home_your_atmos),
                    items = state.atmosAlbums,
                    showLoading = state.loading,
                    serverUrl = serverUrl,
                    focusKeeper = focusKeeper,
                    onFocused = { onItemFocused(it, "shelf_atmos") },
                    badgeFor = { "ATMOS" },
                    onLongPress = { albumMenu(it) },
                    onOpen = { item, _ -> (item as? CollectionItem)?.let(onOpenCollection) }
                )
            }
            homeItem(key = "shelf_artists", contentType = "shelf", items = state.artists) { index, focusKeeper ->
                MotionShelf(
                    animate = index in motionWindow,
                    title = stringResource(R.string.kinds_artists),
                    items = state.artists,
                    showLoading = state.loading,
                    serverUrl = serverUrl,
                    focusKeeper = focusKeeper,
                    onFocused = { onItemFocused(it, "shelf_artists") },
                    onOpen = { item, _ -> (item as? Artist)?.let(onOpenArtist) }
                )
            }
            if (!state.playlists.isNullOrEmpty()) {
                homeItem(key = "shelf_playlists", contentType = "shelf", items = state.playlists) { index, focusKeeper ->
                    MotionShelf(
                        animate = index in motionWindow,
                        title = stringResource(R.string.kinds_playlists),
                        items = state.playlists,
                        showLoading = state.loading,
                        serverUrl = serverUrl,
                        focusKeeper = focusKeeper,
                        onFocused = { onItemFocused(it, "shelf_playlists") },
                        onLongPress = { albumMenu(it) },
                        onOpen = { item, _ -> (item as? CollectionItem)?.let(onOpenCollection) }
                    )
                }
            }
            homeItem(key = "bottomSpacer", contentType = "spacer") { _, _ ->
                Spacer(Modifier.height(140.dp)) // clear of the now-playing bar
            }
        }
        val savedCardAvailable = rows.firstOrNull { it.key == focusedShelfKey }?.items.orEmpty()
            .any { it.id == focusedCardId?.removePrefix("qa:") && keepForHome(it) }
        val shelfReady = homeShelfReady(focusTick, listState, rows.map { it.key }, focusedShelfKey,
            savedCardAvailable)
        RestoreFocusOnBack(focusTick, contentFocus, focusedCardId, focusedShelfKey?.let { keeperForShelf(it) },
            ready = (quickAccessItems.isNotEmpty() || itemsById.values.any { keepForHome(it) }) &&
                (focusedCardId == null || (savedCardAvailable && shelfReady) ||
                    (!savedCardAvailable && !state.loading)),
            cancelled = !state.loading && quickAccessItems.isEmpty() &&
                itemsById.values.none { keepForHome(it) })
        // Hero, pinned to the very top while quick access holds focus. A
        // structural pin, not scroll choreography: inside the LazyColumn it
        // fought bring-into-view races and could end up mid-viewport. When the
        // user selects the home-screen rows it collapses upward (reads as
        // scrolling away with the grid) and the rows get the full height;
        // highlighting any quick tile expands it right back. No scroll effect
        // is needed: the grid is the list's first item, so bring-into-view
        // lands the list at the top by itself.
        AnimatedVisibility(
            visible = heroShown,
            enter = expandVertically(
                animationSpec = AuraMotion.scheme.defaultSpatialSpec(),
                expandFrom = Alignment.Top
            ) + fadeIn(AuraMotion.scheme.defaultEffectsSpec()),
            exit = shrinkVertically(
                animationSpec = AuraMotion.scheme.defaultSpatialSpec(),
                shrinkTowards = Alignment.Top
            ) + fadeOut(AuraMotion.scheme.defaultEffectsSpec())
        ) {
            Column {
                if (activePreview != null) {
                    HomeLivePreviewHero(
                        item = activePreview,
                        serverUrl = serverUrl,
                        isAtmos = activePreview.id in atmosAlbumIds || (activePreview as? Track)?.albumId in atmosAlbumIds,
                        shareArtwork = artworkSource?.value == heroToken
                    )
                    Spacer(Modifier.height(AuraSpacing.md))
                }
            }
        }
        KeepHomeAtTop(listState, rows.map { it.key }, untouched = focusedShelfKey == null)
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            itemsIndexed(rows, key = { _, row -> row.key }, contentType = { _, row -> row.contentType }) { index, row ->
                row.content(this, index, keeperForShelf(row.key))
            }
        }
    }
}

/**
 * Shelves load in any order, and a keyed list stays anchored to the row it
 * showed first: rows arriving above it would end up off screen. Until a card
 * has held focus, Home stays at its first row instead.
 */
@Composable
internal fun KeepHomeAtTop(listState: LazyListState, rowKeys: List<String>, untouched: Boolean) {
    val shown = remember { mutableStateOf(rowKeys) }
    SideEffect {
        if (shown.value != rowKeys) {
            shown.value = rowKeys
            if (untouched) listState.requestScrollToItem(0)
        }
    }
}

@Composable
internal fun homeShelfReady(
    focusTick: Int,
    listState: LazyListState,
    rowKeys: List<String>,
    shelfKey: String?,
    cardAvailable: Boolean
): Boolean {
    var savedIndex by rememberSaveable { mutableStateOf(0) }
    var savedOffset by rememberSaveable { mutableStateOf(0) }
    var ready by remember(focusTick) { mutableStateOf(focusTick <= 0 || shelfKey == null) }
    LaunchedEffect(ready, listState, shelfKey) {
        if (!ready) return@LaunchedEffect
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == shelfKey }?.let { it.index to it.offset }
        }
            .collect { shelf ->
                if (shelf != null) {
                    savedIndex = shelf.first
                    savedOffset = shelf.second
                }
            }
    }
    LaunchedEffect(focusTick, rowKeys, shelfKey, cardAvailable) {
        val index = rowKeys.indexOf(shelfKey)
        if (ready || !cardAvailable || index < 0) return@LaunchedEffect
        val layout = snapshotFlow { listState.layoutInfo }.first {
            it.totalItemsCount == rowKeys.size && it.visibleItemsInfo.isNotEmpty()
        }
        if (index != savedIndex || layout.visibleItemsInfo.none { it.key == shelfKey }) {
            listState.scrollToItem(index, -savedOffset)
        }
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.key == shelfKey } }.first { it }
        ready = true
    }
    return ready
}

/**
 * Non-focusable live-preview hero banner at the top of Home: crossfades
 * backdrop art, metadata, and subtle tonal wash as D-pad focus moves.
 */
@Composable
private fun HomeLivePreviewHero(
    item: MediaItem,
    serverUrl: String,
    isAtmos: Boolean,
    shareArtwork: Boolean
) {
    val art = item.artwork
    AuraDynamicTheme(art?.url(serverUrl, maxWidth = 240)) {
        val colors = MaterialTheme.colorScheme
        val wash = colors.artworkWash

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AuraSpacing.screenHorizontal)
                // 200dp fits the worst case — eyebrow + DD+ ATMOS badge, a
                // TWO-line headlineLarge title and the artist line (~188dp) —
                // with margin. At 184dp a long title pushed the "ALBUM · 2025"
                // row out through the top of the banner.
                .height(200.dp)
                .clip(AuraShapes.cardHero)
                .background(Brush.horizontalGradient(listOf(wash, colors.surface)))
                .border(AuraSizes.hairline, AuraColors.FocusedFillSubtle, AuraShapes.cardHero)
        ) {
            AnimatedContent(
                targetState = item,
                transitionSpec = {
                    fadeIn(AuraMotion.scheme.defaultEffectsSpec()) togetherWith
                        fadeOut(AuraMotion.scheme.defaultEffectsSpec())
                },
                label = "heroArt",
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxWidth(0.55f)
                    .fillMaxHeight()
            ) { preview ->
                val url = preview.artwork?.url(serverUrl, maxWidth = 720)
                if (url != null) {
                    val glide = if (shareArtwork && preview == item && preview !is Track) {
                        val artworkKey = if (preview is Artist) artistArtworkKey(preview.id) else preview.id
                        Modifier.sharedArtwork(artworkKey, 0.dp)
                    } else Modifier
                    AsyncImage(
                        model = artworkRequest(url),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().then(glide)
                    )
                }
            }
            // Horizontal readability scrim so bright covers never wash out text.
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to wash,
                            0.45f to wash.copy(alpha = 0.92f),
                            0.75f to colors.background.copy(alpha = 0.55f),
                            1.0f to colors.background.copy(alpha = 0.25f)
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth(0.68f)
                    .padding(horizontal = AuraSpacing.xl, vertical = AuraSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(AuraSpacing.xs)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
                ) {
                    val typeLabel = when (item) {
                        is Album -> item.year?.let { stringResource(R.string.home_hero_album_year, it.toString()) }
                            ?: stringResource(R.string.home_hero_album)
                        is Artist -> stringResource(R.string.home_hero_artist)
                        is Playlist -> stringResource(R.string.home_hero_playlist)
                        is Track -> stringResource(R.string.home_hero_track)
                        is Genre -> ""
                    }
                    androidx.tv.material3.Text(
                        text = typeLabel,
                        color = colors.primary,
                        fontSize = AuraTypography.caption,
                        fontWeight = FontWeight.Bold
                    )
                    if (isAtmos) {
                        AtmosBadge()
                    }
                }
                androidx.tv.material3.Text(
                    text = item.name,
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = when (item) {
                    is Album -> item.albumArtist ?: item.artistNames
                    is Track -> listOfNotNull(item.artistNames.takeIf { it.isNotBlank() }, item.album).joinToString(" · ")
                    is Playlist -> item.childCount?.let { pluralStringResource(R.plurals.home_hero_playlist_tracks, it, it) }
                        ?: stringResource(R.string.kind_playlist)
                    is Artist -> ""
                    is Genre -> ""
                }
                if (subtitle.isNotBlank()) {
                    androidx.tv.material3.Text(
                        text = subtitle,
                        color = colors.onSurfaceVariant,
                        fontSize = AuraTypography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** Compact 2x4 Quick-Access shortcut grid below the Home hero. */
@Composable
private fun QuickAccessGrid(
    items: List<MediaItem>,
    serverUrl: String,
    atmosAlbumIds: Set<String>,
    focusKeeper: FocusKeeper,
    onFocused: (String) -> Unit,
    onOpen: (MediaItem, Long) -> Unit,
    onLongPress: (MediaItem) -> Unit
) {
    val rows = items.take(8).chunked(4)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AuraSpacing.screenHorizontal),
        verticalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
    ) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
            ) {
                rowItems.forEach { item ->
                    key(item.id) {
                        QuickAccessTile(
                            item = item,
                            serverUrl = serverUrl,
                            isAtmos = item.id in atmosAlbumIds || (item as? Track)?.albumId in atmosAlbumIds,
                            focusKeeper = focusKeeper,
                            onFocused = { onFocused("qa:${item.id}") },
                            onLongPress = { onLongPress(item) },
                            onClick = { token -> onOpen(item, token) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                repeat(4 - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun QuickAccessTile(
    item: MediaItem,
    serverUrl: String,
    isAtmos: Boolean,
    focusKeeper: FocusKeeper,
    onFocused: () -> Unit,
    onLongPress: () -> Unit,
    onClick: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.03f else 1f,
        animationSpec = AuraMotion.scheme.fastSpatialSpec(),
        label = "quickTileScale"
    )
    val bg by animateColorAsState(
        targetValue = if (focused) SurfaceHigh else Surface,
        animationSpec = AuraMotion.scheme.fastEffectsSpec(),
        label = "quickTileBg"
    )
    val thumbShape = if (item is Artist) CircleShape else RoundedCornerShape(8.dp)
    val artworkToken = currentCompositeKeyHashCode
    val shareArtwork = LocalArtworkSource.current?.value == artworkToken
    val artUrl = item.artwork?.url(serverUrl, maxWidth = 480)

    Row(
        modifier = modifier
            .height(64.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(AuraShapes.quickTile)
            .background(bg)
            .then(
                if (focused) Modifier.border(AuraSizes.focusBorder, Accent, AuraShapes.quickTile)
                else Modifier.border(AuraSizes.hairline, AuraColors.FocusedFillSubtle, AuraShapes.quickTile)
            )
            .focusRequester(focusKeeper.requesterFor("qa:${item.id}"))
            .contextMenuKeys(
                onLongPress,
                focusKeeper.requesterFor("qa:${item.id}"),
                openOnMenuKey = item is Album || item is Track
            )
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .clickable { onClick(artworkToken) }
            .padding(AuraSpacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (artUrl != null) {
            val artworkModifier = when {
                !shareArtwork || item is Track -> Modifier.clip(thumbShape)
                item is Artist -> Modifier.sharedArtistPortrait(item.id)
                else -> Modifier.sharedArtwork(item.id, 8.dp)
            }
            AsyncImage(
                model = artworkRequest(artUrl),
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(48.dp)
                    .then(artworkModifier)
                    .background(SurfaceHigh)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(thumbShape)
                    .background(SurfaceHigh),
                contentAlignment = Alignment.Center
            ) {
                androidx.tv.material3.Text(
                    item.name.take(1).uppercase(),
                    color = TextSecondary,
                    fontSize = AuraTypography.subtitle
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AuraSpacing.sm)
        ) {
            androidx.tv.material3.Text(
                text = item.name,
                color = TextPrimary,
                fontSize = AuraTypography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (isAtmos) {
            Box(
                Modifier
                    .padding(end = AuraSpacing.xs)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(Accent)
            )
        }
    }
}

@Composable
private fun MotionShelf(
    animate: Boolean,
    title: String,
    items: List<MediaItem>?,
    showLoading: Boolean,
    serverUrl: String,
    focusKeeper: FocusKeeper,
    onFocused: (String) -> Unit,
    onOpen: (MediaItem, Int) -> Unit,
    badgeFor: ((MediaItem) -> String?)? = null,
    onLongPress: ((MediaItem) -> Unit)? = null
) {
    ItemShelf(
        title = title,
        items = items,
        showLoading = showLoading,
        serverUrl = serverUrl,
        focusKeeper = focusKeeper,
        onFocused = onFocused,
        onOpen = onOpen,
        badgeFor = badgeFor,
        onLongPress = onLongPress,
        animate = animate
    )
}
