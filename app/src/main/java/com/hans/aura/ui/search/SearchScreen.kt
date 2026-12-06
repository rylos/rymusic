package com.hans.aura.ui.search

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.model.Album
import com.hans.aura.model.Artist
import com.hans.aura.model.CollectionItem
import com.hans.aura.model.Playlist
import com.hans.aura.model.Track
import com.hans.aura.ui.common.AuraTextField
import com.hans.aura.ui.common.ErrorPane
import com.hans.aura.ui.common.FocusKeeper
import com.hans.aura.ui.common.ItemShelf
import com.hans.aura.ui.common.RestoreFocusOnBack
import com.hans.aura.ui.common.contextMenuKeys
import com.hans.aura.ui.common.rememberAtmosAlbumIds
import com.hans.aura.ui.common.requestFocusOnFrame
import com.hans.aura.ui.common.resolve
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.theme.Accent
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.Border
import com.hans.aura.ui.theme.SurfaceHigh
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary
import kotlinx.coroutines.delay

// Search results render as home-style horizontal shelves (Artists / Albums /
// Tracks) stacked on one scrollable page — no tabs, all sections at once.
// The header and text field keep a 56dp inset; the shelf rows themselves
// bleed edge-to-edge (their inset lives inside the scroll row).
@Composable
fun SearchScreen(
    app: AuraApp,
    player: PlayerConnection,
    focusTick: Int,
    onBack: () -> Unit,
    onOpenCollection: (CollectionItem) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    /** A catalog import finished: re-read the libraries (AppRoot's refresh key). */
    onLibraryChanged: () -> Unit = {},
    viewModel: SearchViewModel = viewModel(
        key = "search:${app.jellyfin.auth.session?.userId ?: "anon"}",
        factory = viewModelFactory { initializer { SearchViewModel(app) } }
    )
) {
    val session = app.jellyfin.auth.session ?: return
    val state by viewModel.state.collectAsState()
    val query = state.query
    // Voice input and recent-chip removal keep the editor as their focus target.
    var focusFieldTick by remember { mutableIntStateOf(0) }
    var pendingRecentQuery by remember { mutableStateOf<String?>(null) }
    var voiceUnavailable by remember { mutableStateOf(false) }
    val voicePrompt = stringResource(R.string.search_voice_prompt)
    val current by player.current.collectAsState()
    val atmosAlbumIds = rememberAtmosAlbumIds(session.userId)
    val focusKeeper = remember { FocusKeeper() }
    var focusedResultId by rememberSaveable(query) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Only catalog-capable sources opt in; for the server-backed build this is false and
    // every catalog branch below disappears.
    val canImportCatalog = app.container.source.supportsCatalogImport

    LaunchedEffect(Unit) {
        com.hans.aura.ui.AppIntents.consumeSearchQuery()?.let { incoming ->
            viewModel.onQueryChange(incoming)
            viewModel.submit()
        }
    }

    // An import reached "ready": the ViewModel has dropped the source caches, so
    // the navigation host only has to re-read the library screens.
    LaunchedEffect(state.catalog.libraryChangedTick) {
        if (state.catalog.libraryChangedTick == 0) return@LaunchedEffect
        onLibraryChanged()
    }

    // Debug hook: the parent verifies chip state from logcat.
    LaunchedEffect(state.recentSearches) {
        Log.d("AURA_SEARCH", "history=${state.recentSearches.size}")
    }

    // Voice search: a TV without a speech service returns RESULT_CANCELED, so
    // both "no recogniser" and "cancelled" land here and only ever log +
    // show a one-line note. No busy state is entered, nothing can crash.
    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim()
        } else null
        if (!spoken.isNullOrBlank()) {
            viewModel.onQueryChange(spoken)
            focusFieldTick++
            viewModel.submit()
        } else {
            Log.d("AURA_SEARCH", "voice=unavailable")
            voiceUnavailable = true
        }
    }

    fun startVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PROMPT, voicePrompt)
        }
        // Feature detection: resolve first (emulators have no speech service),
        // then still guard launch, because resolution can succeed on packages
        // that fail to start.
        val resolvable = runCatching {
            context.packageManager.resolveActivity(intent, 0)
        }.getOrNull()
        if (resolvable == null) {
            Log.d("AURA_SEARCH", "voice=unavailable")
            voiceUnavailable = true
            return
        }
        runCatching { voiceLauncher.launch(intent) }.onFailure { e ->
            Log.d("AURA_SEARCH", "voice=unavailable (${e::class.java.simpleName})")
            voiceUnavailable = true
        }
    }

    // The one-line note clears itself so the screen never sits in a state.
    LaunchedEffect(voiceUnavailable) {
        if (voiceUnavailable) {
            delay(4000)
            voiceUnavailable = false
        }
    }

    val backFocus = remember { FocusRequester() }
    val resultsFocus = remember { FocusRequester() }
    LaunchedEffect(pendingRecentQuery, query, state.searching, state.catalog.loading) {
        val recentQuery = pendingRecentQuery ?: return@LaunchedEffect
        if (query != recentQuery) {
            pendingRecentQuery = null
            return@LaunchedEffect
        }
        if (state.searching || state.catalog.loading) return@LaunchedEffect
        if (!resultsFocus.requestFocusOnFrame()) backFocus.requestFocusOnFrame()
        pendingRecentQuery = null
    }

    Column(Modifier.fillMaxSize().padding(vertical = 32.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.search_title), style = MaterialTheme.typography.headlineLarge, color = TextPrimary)
            Spacer(Modifier.weight(1f))
            Button(onClick = onBack, modifier = Modifier.focusRequester(backFocus)) { Text(stringResource(R.string.action_back)) }
        }
        Spacer(Modifier.height(16.dp))

        val searchFieldFocus = remember { FocusRequester() }
        val recentFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            if (focusTick == 0) {
                focusedResultId = null
                searchFieldFocus.requestFocusOnFrame()
            }
        }
        RestoreFocusOnBack(
            focusTick = focusTick,
            containerRequester = searchFieldFocus,
            focusedId = focusedResultId,
            keeper = focusKeeper,
            ready = focusedResultId == null || !state.searching
        )
        LaunchedEffect(focusFieldTick) {
            if (focusFieldTick == 0) return@LaunchedEffect
            searchFieldFocus.requestFocusOnFrame()
        }

        val showRecent = query.isBlank() && state.recentSearches.isNotEmpty()

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 56.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AuraTextField(
                value = query,
                onValueChange = { viewModel.onQueryChange(it) },
                placeholder = stringResource(R.string.search_hint),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = { viewModel.submit() },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(searchFieldFocus)
                    // A focused material3 TextField eats D-pad arrows for caret
                    // movement before focus search runs (same trap as
                    // PlaylistDialogs' name field), so route DOWN to the recent
                    // chips here; ENTER/OK submits while the field keeps focus.
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.DirectionDown -> if (showRecent) {
                                recentFocus.requestFocus()
                                true
                            } else false
                            Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> {
                                viewModel.submit()
                                true
                            }
                            else -> false
                        }
                    }
            )
            Spacer(Modifier.width(16.dp))
            VoiceSearchButton(onClick = { startVoiceSearch() })
        }

        if (voiceUnavailable) {
            Text(
                stringResource(R.string.search_voice_unavailable), color = TextSecondary, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 56.dp, vertical = 6.dp)
            )
        }
        var tipDismissed by remember { mutableStateOf(com.hans.aura.data.Prefs.searchRemoteTipDismissed) }
        if (!tipDismissed) {
            RemoteSearchTipBanner(
                onDismiss = {
                    tipDismissed = true
                    com.hans.aura.data.Prefs.searchRemoteTipDismissed = true
                }
            )
        }
        Spacer(Modifier.height(8.dp))

        // Recent searches: only while the field is empty, so the chips never
        // compete with live results. OK re-runs, long-press removes.
        if (showRecent) {
            Text(
                stringResource(R.string.search_recent), style = MaterialTheme.typography.labelLarge, color = TextSecondary,
                modifier = Modifier.padding(horizontal = 56.dp)
            )
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Spacer(Modifier.width(56.dp))
                state.recentSearches.forEachIndexed { idx, term ->
                    RecentQueryChip(
                        text = term,
                        firstFocus = if (idx == 0) recentFocus else null,
                        onRun = {
                            // Keep a non-editing target focused while the chip disappears.
                            backFocus.requestFocus()
                            viewModel.onQueryChange(term)
                            viewModel.submit()
                            pendingRecentQuery = term
                        },
                        onRemove = {
                            viewModel.removeRecent(term)
                            focusFieldTick++
                        }
                    )
                }
                Spacer(Modifier.width(56.dp))
            }
            Text(
                stringResource(R.string.search_recent_hint), fontSize = 12.sp, color = TextSecondary,
                modifier = Modifier.padding(horizontal = 56.dp, vertical = 6.dp)
            )
        }

        Column(Modifier.fillMaxSize().focusRequester(resultsFocus).verticalScroll(rememberScrollState())) {
            val q = query.trim()
            when {
                q.length >= 2 && !state.searching && state.error != null && state.nothingAnywhere ->
                    ErrorPane(
                        message = stringResource(R.string.error_load),
                        detail = state.error?.resolve(),
                        onRetry = { viewModel.retry() }
                    )
                q.length >= 2 && !state.searching && state.nothingAnywhere -> Text(
                    stringResource(R.string.search_no_results, q), color = TextSecondary, fontSize = 15.sp,
                    modifier = Modifier.padding(horizontal = 56.dp, vertical = 8.dp)
                )
            }

            ItemShelf(
                title = stringResource(R.string.kinds_artists),
                items = state.artists,
                keepRightFocusAtEnd = true,
                serverUrl = session.serverUrl,
                focusKeeper = focusKeeper,
                onFocused = { focusedResultId = it },
                onOpen = { item, _ -> (item as? Artist)?.let(onOpenArtist) }
            )

            ItemShelf(
                title = stringResource(R.string.search_albums_playlists),
                items = state.albums,
                keepRightFocusAtEnd = true,
                serverUrl = session.serverUrl,
                focusKeeper = focusKeeper,
                onFocused = { focusedResultId = it },
                badgeFor = { if (it is Album && it.id in atmosAlbumIds) "ATMOS" else null },
                onLongPress = { item ->
                    if (item is Album || item is Playlist) {
                        com.hans.aura.ui.common.ContextMenuHost.open(
                            com.hans.aura.ui.common.ContextMenus.forAlbum(
                                app, player, scope, item, onOpenArtist = onOpenArtist
                            )
                        )
                    }
                },
                onOpen = { item, _ -> (item as? CollectionItem)?.let(onOpenCollection) }
            )

            ItemShelf(
                title = stringResource(R.string.kinds_tracks),
                items = state.tracks,
                keepRightFocusAtEnd = true,
                serverUrl = session.serverUrl,
                focusKeeper = focusKeeper,
                onFocused = { focusedResultId = it },
                showLoading = false,
                badgeFor = { track ->
                    if ((track as? Track)?.albumId?.let { it in atmosAlbumIds } == true) "ATMOS" else null
                },
                onLongPress = { item ->
                    (item as? Track)?.let { track ->
                        com.hans.aura.ui.common.ContextMenuHost.open(
                            com.hans.aura.ui.common.ContextMenus.forTrack(
                                app, player, scope, track,
                                onOpenArtist = onOpenArtist, onOpenCollection = onOpenCollection
                            )
                        )
                    }
                },
                onOpen = { _, idx ->
                    // Play the clicked track with the rest of the track results queued behind it.
                    state.tracks?.let { list ->
                        if (list.isNotEmpty()) {
                            player.playQueue(list, idx.coerceIn(0, list.lastIndex), resume = true)
                        }
                    }
                }
            )

            // Catalog-capable sources only: albums the catalog can import. Entirely absent for the
            // server-backed build (supportsCatalogImport defaults false).
            if (canImportCatalog) {
                CatalogShelf(
                    hits = state.catalog.hits,
                    serverUrl = session.serverUrl,
                    imports = state.catalog.imports,
                    onImport = { hit -> viewModel.importCatalogAlbum(hit) }
                )
            }

            Spacer(Modifier.height(120.dp)) // clear of the now-playing bar
        }
    }
}

/**
 * One recent-search chip. Focus ring + fill follow the app's language
 * (SurfaceHigh fill, amber border). OK re-runs, a held OK removes.
 * .onFocusChanged MUST precede .clickable or the ring never renders.
 */
@Composable
private fun RecentQueryChip(
    text: String,
    firstFocus: FocusRequester?,
    onRun: () -> Unit,
    onRemove: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = AuraShapes.pill
    Row(
        modifier = Modifier
            .then(if (firstFocus != null) Modifier.focusRequester(firstFocus) else Modifier)
            .clip(shape)
            .background(if (focused) SurfaceHigh else Border.copy(alpha = 0.35f))
            .then(if (focused) Modifier.border(2.dp, Accent, shape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .contextMenuKeys(onRemove)
            .clickable { onRun() }
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = if (focused) TextPrimary else TextSecondary, fontSize = 14.sp)
    }
}

/** Mic beside the query field; same focus language as the chips. */
/** Dismissible coachmark reminding users they can type searches from Aura Remote. */
@Composable
internal fun RemoteSearchTipBanner(onDismiss: () -> Unit) {
    var dismissFocused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 56.dp, vertical = 8.dp)
            .clip(AuraShapes.control)
            .background(SurfaceHigh.copy(alpha = 0.7f))
            .border(1.dp, Border, AuraShapes.control)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.search_remote_tip),
            color = TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        Box(
            modifier = Modifier
                .clip(AuraShapes.pill)
                .background(if (dismissFocused) Accent else SurfaceHigh)
                .border(
                    width = if (dismissFocused) 2.dp else 1.dp,
                    color = if (dismissFocused) TextPrimary else Border,
                    shape = AuraShapes.pill
                )
                .onFocusChanged { dismissFocused = it.isFocused }
                .clickable { onDismiss() }
                .padding(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                text = stringResource(R.string.search_remote_tip_dismiss),
                color = if (dismissFocused) com.hans.aura.ui.theme.AuraColors.OnAccent else TextPrimary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun VoiceSearchButton(onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = AuraShapes.pill
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (focused) SurfaceHigh else Border.copy(alpha = 0.35f))
            .then(if (focused) Modifier.border(2.dp, Accent, shape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(stringResource(R.string.search_voice), color = if (focused) TextPrimary else TextSecondary, fontSize = 14.sp)
    }
}
