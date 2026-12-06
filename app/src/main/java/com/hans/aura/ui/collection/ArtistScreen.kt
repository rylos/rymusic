@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.hans.aura.ui.collection

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.MaterialTheme
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.model.Artist
import com.hans.aura.model.CollectionItem
import com.hans.aura.data.Mixes
import com.hans.aura.data.artistArtwork
import com.hans.aura.ui.common.ArtworkCard
import com.hans.aura.ui.common.artworkRequest
import com.hans.aura.ui.common.resolve
import com.hans.aura.ui.common.sharedArtistPortrait
import com.hans.aura.ui.common.url
import com.hans.aura.ui.common.BioPreview
import com.hans.aura.ui.common.ErrorPane
import com.hans.aura.ui.common.TrackRow
import com.hans.aura.ui.common.filterPillShape
import com.hans.aura.ui.common.requestFocusOnFrame
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraDynamicTheme
import com.hans.aura.ui.theme.AuraMotion
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.Canvas
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.util.PerfTrace
import kotlinx.coroutines.launch

private enum class ArtistTab(@param:StringRes val label: Int) {
    DISCOGRAPHY(R.string.artist_tab_discography),
    POPULAR(R.string.artist_tab_popular),
    SIMILAR(R.string.artist_tab_similar)
}

private val artistGridCardSize = 176.dp

/** Artist page: 2-column split with fixed artist pane + tabbed right pane. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ArtistScreen(
    app: AuraApp,
    artist: Artist,
    player: PlayerConnection,
    onBack: () -> Unit,
    focusTick: Int = 0,
    initialFocus: Boolean = false,
    onOpenCollection: (CollectionItem) -> Unit,
    onOpenArtist: (Artist) -> Unit = {},
    viewModel: ArtistViewModel = viewModel(
        factory = viewModelFactory { initializer { ArtistViewModel(app, artist.id) } }
    )
) {
    val session = app.jellyfin.auth.session ?: return
    val state by viewModel.state.collectAsState()
    val contentReady =
        state.albums != null || state.topTracks != null || state.error != null
    LaunchedEffect(contentReady) { if (contentReady) { withFrameNanos { }; PerfTrace.endScreenLoad() } }
    val shownArtist = state.shown(artist)
    val artUrl = shownArtist.artwork?.url(session.serverUrl, maxWidth = 480)
    AuraDynamicTheme(artUrl) {
        ArtistContent(
            app, artist, player, onBack, focusTick, initialFocus,
            onOpenCollection, onOpenArtist, viewModel, state, artUrl
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtistContent(
    app: AuraApp,
    artist: Artist,
    player: PlayerConnection,
    onBack: () -> Unit,
    focusTick: Int,
    initialFocus: Boolean,
    onOpenCollection: (CollectionItem) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    viewModel: ArtistViewModel,
    state: ArtistUiState,
    artUrl: String?
) {
    val session = app.jellyfin.auth.session ?: return
    val current by player.current.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    val shownArtist = state.shown(artist)
    val artwork = shownArtist.artistArtwork(session.serverUrl)
    val atmosAlbumIds = state.atmosAlbumIds
    var showBioDialog by remember { mutableStateOf(false) }
    var sourceBio by remember(artist.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(artist.id) {
        sourceBio = runCatching { com.hans.aura.data.MusicSources.current?.artistBio(artist.id) }
            .getOrNull()
    }
    val bio = sourceBio?.takeIf { it.isNotBlank() } ?: state.overview

    val contentFocus = remember { FocusRequester() }
    val leftFocus = remember { FocusRequester() }
    val bioFocus = remember { FocusRequester() }
    val focusKeeper = remember { com.hans.aura.ui.common.FocusKeeper() }
    var focusedId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastFocusSection by remember { mutableStateOf("") }
    fun logFocus(section: String, id: String) {
        if (lastFocusSection == section) return
        lastFocusSection = section
        android.util.Log.d("AURA_ARTIST", "focus=$section id=$id artist=${artist.id}")
    }
    val visibleAlbums = state.visibleAlbums
    val visibleTracks = state.visibleTopTracks
    val similarArtists = state.similar.orEmpty()

    val availableTabs = remember(visibleAlbums, visibleTracks, similarArtists) {
        buildList {
            if (visibleAlbums.isNotEmpty() || (visibleTracks.isEmpty() && similarArtists.isEmpty())) {
                add(ArtistTab.DISCOGRAPHY)
            }
            if (visibleTracks.isNotEmpty()) add(ArtistTab.POPULAR)
            if (similarArtists.isNotEmpty()) add(ArtistTab.SIMILAR)
        }
    }
    var selectedTab by rememberSaveable(artist.id) { mutableStateOf(ArtistTab.DISCOGRAPHY) }
    val activeTab = if (selectedTab in availableTabs) selectedTab else availableTabs.first()
    val contentReady = when (activeTab) {
        ArtistTab.DISCOGRAPHY -> visibleAlbums.isNotEmpty()
        ArtistTab.POPULAR -> visibleTracks.isNotEmpty()
        ArtistTab.SIMILAR -> similarArtists.isNotEmpty()
    }
    val emptyResult = !contentReady && state.focusContentSettled
    if (!initialFocus) {
        com.hans.aura.ui.common.RestoreFocusOnBack(focusTick, contentFocus, focusedId, focusKeeper,
            ready = contentReady, cancelled = emptyResult)
    }
    com.hans.aura.ui.common.InitialFocusOnPush(initialFocus, contentFocus,
        ready = contentReady, cancelled = emptyResult, fallbackRequester = leftFocus)

    DetailBackdrop(
        imageUrl = artwork.bannerUrl,
        imageAlpha = 0.22f,
        washAlpha = 0.80f,
        midAlpha = 0.86f
    ) {

        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = AuraSpacing.screenHorizontal, vertical = AuraSpacing.lg),
            horizontalArrangement = Arrangement.spacedBy(AuraSpacing.xl)
        ) {
            // Left pane (~35%): circular portrait, title/logo, bio, and actions.
            Column(
                modifier = Modifier
                    .weight(0.35f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.Top
            ) {
                if (artUrl != null) {
                    AsyncImage(
                        model = artworkRequest(artUrl),
                        contentDescription = shownArtist.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(180.dp)
                            .sharedArtistPortrait(shownArtist.id)
                            .background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh)
                    )
                    Spacer(Modifier.height(AuraSpacing.md))
                }
                ArtistTitle(shownArtist.name, artwork.logoUrl)
                bio?.let { text ->
                    BioPreview(text, Modifier.focusRequester(bioFocus)) { showBioDialog = true }
                }
                Spacer(Modifier.height(AuraSpacing.md))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
                ) {
                    ArtistRadioButton(
                        modifier = Modifier
                            .focusRequester(leftFocus)
                            .focusProperties { right = contentFocus },
                        onClick = {
                            scope.launch {
                                Mixes.playMix(
                                    media = app.container.media,
                                    player = player,
                                    kind = Mixes.Kind.ARTIST,
                                    seed = shownArtist
                                )
                            }
                        }
                    )
                    if (!com.hans.aura.data.AtmosFilter.on) {
                        com.hans.aura.ui.common.AtmosFilterPill(
                            selected = state.atmosView,
                            onClick = { viewModel.toggleAtmos() }
                        )
                    }
                    androidx.tv.material3.Button(
                        modifier = Modifier.focusProperties { right = contentFocus },
                        onClick = onBack
                    ) {
                        androidx.tv.material3.Text(stringResource(R.string.action_back))
                    }
                }
            }

            // Right pane (~65%): sub-filter pills + content list/grid.
            Column(
                modifier = Modifier
                    .weight(0.65f)
                    .fillMaxHeight()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    availableTabs.forEach { tab ->
                        ArtistTabPill(
                            label = stringResource(tab.label),
                            selected = tab == activeTab,
                            onClick = { selectedTab = tab }
                        )
                    }
                }
                Spacer(Modifier.height(AuraSpacing.md))

                if (state.error != null && !state.hasContent) {
                    ErrorPane(
                        message = stringResource(R.string.error_load),
                        detail = state.error?.resolve(),
                        onRetry = { viewModel.retry() }
                    )
                } else {
                    when (activeTab) {
                        ArtistTab.DISCOGRAPHY -> ArtistGrid(contentFocus, leftFocus) {
                            items(
                                items = visibleAlbums,
                                key = { "album_${it.id}" },
                                contentType = { "album" }
                            ) { album ->
                                ArtworkCard(
                                    item = album,
                                    serverUrl = session.serverUrl,
                                    size = artistGridCardSize,
                                    badge = "ATMOS".takeIf { album.id in atmosAlbumIds },
                                    focusKeeper = focusKeeper,
                                    onFocused = {
                                        focusedId = it
                                        logFocus("albums", it)
                                    }
                                ) { onOpenCollection(album) }
                            }
                        }

                        ArtistTab.POPULAR -> LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .focusRequester(contentFocus)
                                .focusRestorer()
                                .focusProperties { left = leftFocus },
                            contentPadding = PaddingValues(bottom = AuraSizes.bottomBarClearance)
                        ) {
                            itemsIndexed(
                                items = visibleTracks,
                                key = { _, t -> "top_${t.id}" },
                                contentType = { _, _ -> "track" }
                            ) { i, track ->
                                TrackRow(
                                    index = i + 1,
                                    track = track,
                                    isCurrent = track.id == current?.id,
                                    atmos = track.albumId?.let { it in atmosAlbumIds } == true,
                                    onClick = { player.playQueue(visibleTracks, i, resume = true) },
                                    focusKeeper = focusKeeper,
                                    onFocused = {
                                        focusedId = it
                                        logFocus("top", it)
                                    },
                                    onLongPress = {
                                        com.hans.aura.ui.common.ContextMenuHost.open(
                                            com.hans.aura.ui.common.ContextMenus.forTrack(
                                                app, player, scope, track,
                                                onOpenArtist = null, onOpenCollection = onOpenCollection
                                            )
                                        )
                                    }
                                )
                            }
                        }

                        ArtistTab.SIMILAR -> ArtistGrid(contentFocus, leftFocus) {
                            items(
                                items = similarArtists,
                                key = { "similar_${it.id}" },
                                contentType = { "artist" }
                            ) { similar ->
                                ArtworkCard(
                                    item = similar,
                                    serverUrl = session.serverUrl,
                                    size = artistGridCardSize,
                                    focusKeeper = focusKeeper,
                                    onFocused = {
                                        focusedId = it
                                        logFocus("similar", it)
                                    }
                                ) { onOpenArtist(similar) }
                            }
                        }
                    }
                }
            }
        }

        val shownBio = bio
        if (showBioDialog && shownBio != null) {
            com.hans.aura.ui.common.BioDialog(
                title = shownArtist.name,
                subtitle = stringResource(R.string.kind_artist),
                text = shownBio,
                onDismiss = {
                    showBioDialog = false
                    scope.launch { bioFocus.requestFocusOnFrame() }
                }
            )
        }
    }
}

@Composable
private fun ArtistGrid(
    contentFocus: FocusRequester,
    leftFocus: FocusRequester,
    content: LazyGridScope.() -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(contentFocus)
            .focusRestorer()
            .focusProperties { left = leftFocus },
        contentPadding = PaddingValues(
            vertical = AuraMotion.artworkFocusInset(artistGridCardSize),
            horizontal = AuraSpacing.xs
        ),
        horizontalArrangement = Arrangement.spacedBy(AuraSpacing.md),
        verticalArrangement = Arrangement.spacedBy(AuraSpacing.lg)
    ) {
        content()
        item { Spacer(Modifier.height(AuraSizes.bottomBarClearance)) }
    }
}

@Composable
private fun ArtistTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val shape = filterPillShape(selected, focused)
    val fill by animateColorAsState(
        if (focused) AuraColors.FocusedFill else AuraColors.PillBackground,
        animationSpec = AuraMotion.scheme.fastEffectsSpec(),
        label = "artistTabFill"
    )
    val borderColor = when {
        focused -> TextPrimary
        selected -> Color.Transparent
        else -> AuraColors.FocusedFillSubtle
    }
    Box(
        Modifier
            .semantics { this.selected = selected }
            .clip(shape)
            .background(if (selected) colors.secondaryContainer else fill)
            .border(if (focused) AuraSizes.focusBorder else AuraSizes.hairline, borderColor, shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .padding(horizontal = AuraSpacing.md, vertical = AuraSpacing.xs)
    ) {
        androidx.tv.material3.Text(
            text = label,
            color = when {
                selected -> colors.onSecondaryContainer
                else -> colors.onSurface
            },
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun ArtistTitle(name: String, logoUrl: String?) {
    if (logoUrl != null) {
        val context = LocalContext.current
        val request = remember(context, logoUrl) {
            ImageRequest.Builder(context)
                .data(logoUrl)
                .size(640, 160)
                .bitmapConfig(android.graphics.Bitmap.Config.ARGB_8888)
                .build()
        }
        val painter = rememberAsyncImagePainter(request)
        if (painter.state is AsyncImagePainter.State.Success) {
            Image(
                painter = painter,
                contentDescription = name,
                contentScale = ContentScale.Fit,
                alignment = Alignment.CenterStart,
                modifier = Modifier.widthIn(max = 320.dp).height(64.dp)
            )
            return
        }
    }
    androidx.tv.material3.Text(name, style = MaterialTheme.typography.headlineLarge, color = TextPrimary)
}

@Composable
private fun ArtistRadioButton(
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val shape = AuraShapes.control
    Box(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .clip(shape)
            .background(if (focused) TextPrimary else colors.primary)
            .border(3.dp, if (focused) TextPrimary else Color.Transparent, shape)
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        androidx.tv.material3.Text(
            stringResource(R.string.action_radio),
            color = if (focused) Canvas else colors.onPrimary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
    }
}
