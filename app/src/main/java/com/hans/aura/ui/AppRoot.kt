package com.hans.aura.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import com.hans.aura.AuraApp
import com.hans.aura.remote.MirrorPairingHost
import com.hans.aura.tvchannel.refreshHomeChannel
import com.hans.aura.ui.collection.ArtistScreen
import com.hans.aura.ui.collection.CollectionScreen
import com.hans.aura.ui.common.ContextMenuHosts
import com.hans.aura.ui.common.FocusHandoffHost
import com.hans.aura.ui.common.NavRequests
import com.hans.aura.ui.common.LocalArtworkTransition
import com.hans.aura.ui.common.LocalArtworkVisibility
import com.hans.aura.ui.common.LocalDestinationActive
import com.hans.aura.ui.common.LocalArtworkSource
import com.hans.aura.ui.common.LocalArtworkCorners
import com.hans.aura.ui.common.ArtworkCorners
import com.hans.aura.ui.common.DestinationFocusGate
import com.hans.aura.ui.genres.GenreScreen
import com.hans.aura.ui.genres.GenresScreen
import com.hans.aura.ui.home.HomeScreen
import com.hans.aura.ui.library.LibraryScreen
import com.hans.aura.ui.login.LoginScreen
import com.hans.aura.ui.nav.NavSpec
import com.hans.aura.ui.nav.Screen
import com.hans.aura.ui.nav.rememberNavState
import com.hans.aura.ui.nowplaying.NowPlayingScreen
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.queue.QueueScreen
import com.hans.aura.ui.screensaver.BehindScreensaver
import com.hans.aura.ui.screensaver.IdleScreensaver
import com.hans.aura.ui.screensaver.IdleScreensaverHost
import com.hans.aura.ui.search.SearchScreen
import com.hans.aura.ui.settings.SettingsScreen
import com.hans.aura.ui.smart.SmartPlaylistEditorScreen
import com.hans.aura.ui.shell.DebugWiring
import com.hans.aura.ui.shell.MirrorWiring
import com.hans.aura.ui.shell.NavigationRailLayout
import com.hans.aura.ui.shell.collapsedRailWidth
import com.hans.aura.ui.shell.RailDestination
import com.hans.aura.ui.shell.endSession
import com.hans.aura.ui.shell.rememberRailPlayback
import com.hans.aura.ui.shell.switchSession
import com.hans.aura.ui.theme.Canvas
import com.hans.aura.data.Prefs
import com.hans.aura.data.SourceQueries
import com.hans.aura.model.Artist
import com.hans.aura.model.Track
import com.hans.aura.ui.theme.AuraMotion
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * App shell: auth gate, then the navigation rail + a single destination host over the
 * back stack in [com.hans.aura.ui.nav.NavState]. All navigation intents arrive
 * through [com.hans.aura.ui.nav.NavActions]; remote and debug wiring live in
 * ui/shell.
 */
@Composable
fun AppRoot(screensaver: IdleScreensaver = remember { IdleScreensaver() }) {
    val app = LocalContext.current.applicationContext as AuraApp
    val sessionViewModels = viewModel { SessionViewModels() }
    var signedIn by remember { mutableStateOf(app.jellyfin.auth.isSignedIn) }
    // Bumped when a profile switch lands so this composable recomposes and the
    // session key below re-reads the now-active session. It is deliberately NOT
    // part of key(...): a counter restarts at 0 after process death / Activity
    // recreation, so the same profile's saved back stack would not be found.
    var sessionGeneration by remember { mutableIntStateOf(0) }

    if (!signedIn) {
        SignedOutGate(app) { signedIn = true }
        return
    }

    // Composition key of the signed-in subtree. The session identity (server +
    // user) is recreation-stable, so after process death / Activity recreation
    // with the same profile rememberNavBackStack finds this profile's saved
    // stack again. A switch to another profile changes the key and disposes the
    // old subtree (nav stack + saveable state): the new profile opens the start screen,
    // and signing out drops the old stack so it cannot come back on sign-in.
    val session = app.jellyfin.auth.session
    val sessionKey = remember(sessionGeneration, session) {
        SessionKey(
            serverUrl = session?.serverUrl.orEmpty(),
            userId = session?.userId.orEmpty()
        )
    }

    key(sessionKey) {
    val sessionOwner = sessionViewModels.owner
    val player = remember { PlayerConnection(app, app.jellyfin) { app.jellyfin.auth.session } }
    // Read once per session: changing the setting applies to the next launch.
    val startScreen = remember { NavSpec.startScreen(Prefs.startScreen) }
    val nav = rememberNavState(startScreen)
    LaunchedEffect(player) { app.container.player.value = player }

    val onSignedOut: () -> Unit = {
        sessionViewModels.reset()
        signedIn = false
    }
    val exitSession: (String, Boolean) -> Unit = { action, forgetServer ->
        endSession(app, player, action, forgetServer, onSignedOut)
    }
    val onSwitchProfile: (com.hans.aura.data.Session) -> Unit = { target ->
        switchSession(app, player, target) {
            sessionViewModels.reset()
            sessionGeneration++
        }
    }

    MirrorWiring(app = app, player = player, nav = nav)
    DebugWiring(app = app, player = player, nav = nav, endSession = exitSession)

    // System intents: Android TV Global Search + Home Screen Channel deep links.
    LaunchedEffect(Unit) {
        AppIntents.request.collect { req ->
            if (req == null) return@collect
            AppIntents.request.value = null
            when (req) {
                is AppIntentRequest.OpenSearch -> nav.openSearch()
                is AppIntentRequest.OpenItem -> {
                    if (req.type == "Home") {
                        nav.resetToHome()
                        return@collect
                    }
                    runCatching { SourceQueries.item(req.itemId) }
                        .onSuccess { item ->
                            when (item) {
                                is Artist -> nav.jumpTo(Screen.Artist(item), bumpFocus = true)
                                is Track -> player.playQueue(listOf(item), 0, resume = false)
                                is com.hans.aura.model.Album -> nav.jumpTo(Screen.Collection(item), bumpFocus = true)
                                is com.hans.aura.model.Playlist -> nav.jumpTo(Screen.Collection(item), bumpFocus = true)
                                is com.hans.aura.model.Genre -> nav.jumpTo(Screen.Collection(item), bumpFocus = true)
                                null -> Unit
                            }
                        }
                        .onFailure { android.util.Log.w("AURA_NAV", "intent open failed: ${it.message}") }
                }
            }
        }
    }

    // Nav breadcrumb: logcat `adb logcat -s AURA_NAV` shows exactly which
    // screen is up, so adb-driven verification doesn't need screenshots.
    LaunchedEffect(nav.entries.toList()) {
        android.util.Log.d(
            "AURA_NAV",
            "top=${NavSpec.key(nav.top)} stack=${nav.stack.joinToString(">") { NavSpec.key(it) }}"
        )
    }

    val isNonHomeRoot = nav.entries.size == 1 && nav.top != Screen.Home
    val backFocusesRail = isNonHomeRoot && NavSpec.isSessionScopedTabRoot(nav.top)
    BackHandler(enabled = isNonHomeRoot && !backFocusesRail, onBack = nav::resetToHome)

    // First playback of a session auto-opens Now Playing; BACK returns to
    // whatever screen started it. Later track changes don't re-push.
    var hadQueue by remember { mutableStateOf(false) }
    val currentForAutoShow by player.current.collectAsState()
    val queueForAutoShow by player.queue.collectAsState()
    LaunchedEffect(currentForAutoShow, queueForAutoShow) {
        if (currentForAutoShow == null) {
            hadQueue = false
        } else if (!hadQueue && queueForAutoShow.isNotEmpty()) {
            hadQueue = true
            nav.push(Screen.NowPlaying)
        }
    }

    // Explicit "show me what's playing" requests (e.g. tapping the track that is
    // already playing): push Now Playing instead of restarting the song.
    // drop(1) skips the replayed initial value (0) — a StateFlow collector fires
    // immediately, which pushed Now Playing on every cold start with nothing playing.
    LaunchedEffect(Unit) {
        NavRequests.openNowPlaying.drop(1).collect { nav.openNowPlaying() }
    }

    // Library selection: refresh the known /UserViews list once per launch when
    // something is hidden. A library added on the server must be visible by
    // default, not silently filtered out by a stale "known libraries" list.
    LaunchedEffect(Unit) {
        if (com.hans.aura.data.LibraryFilter.hidden().isNotEmpty()) {
            val session = app.jellyfin.auth.session ?: return@LaunchedEffect
            runCatching {
                app.container.media.refreshLibraryList()
                app.container.libraryIndex.refresh()
            }.onFailure { android.util.Log.w("AURA_LIBS", "library list refresh failed: ${it.message}") }
        }
    }

    // Home publishes the launcher channel when it loads; other start screens may never open it.
    LaunchedEffect(Unit) {
        if (startScreen != Screen.Home) session?.let { refreshHomeChannel(app, it) }
    }

    // Local library index (opt-in): catch up on launch, on every return to the app and
    // after the library selection changed. A no-op while the setting is off.
    LifecycleResumeEffect(sessionViewModels.refreshKey) {
        app.container.libraryIndex.refresh()
        onPauseOrDispose { }
    }

    // Keep the screen awake while music plays (no system screensaver mid-album;
    // IdleScreensaverHost below is the optional one of our own).
    KeepScreenOnWhilePlaying(player)

    // Session-scoped saveable state for rail tab roots (Home, Library, Search,
    // Settings) so switching tabs preserves scroll/focus. Pushed destinations
    // use NavDisplay's SaveableStateHolderNavEntryDecorator and are freed on pop.
    val tabStateHolder = rememberSaveableStateHolder()

    FocusHandoffHost(Modifier.fillMaxSize().background(Canvas)) {
        // The rail is pinned everywhere except Now Playing (user decision):
        // overlays no longer hide it — their own focus traps keep D-pad focus
        // inside the dialog, so suppressing the rail was redundant.
        val showRail = nav.top != Screen.NowPlaying
        fun destinationInset(screen: Screen) =
            if (screen == Screen.NowPlaying) 0.dp else collapsedRailWidth
        BehindScreensaver(screensaver) {
        SharedTransitionLayout {
            val artworkCorners = remember { mutableMapOf<String, ArtworkCorners>() }
            NavigationRailLayout(
                showRail = showRail,
                insetContent = false,
                backFocusesRail = backFocusesRail,
                selected = RailDestination.forStack(nav.stack),
                playback = rememberRailPlayback(player, app.jellyfin.auth.session?.serverUrl),
                artworkTransition = this@SharedTransitionLayout,
                shareRailArtwork = nav.shareRailArtwork,
                nowPlayingFocusTick = nav.railFocusTick,
                onSelect = { destination ->
                    when (destination) {
                        RailDestination.Search -> nav.openSearch()
                        RailDestination.NowPlaying -> nav.openNowPlaying(fromRail = true)
                        else -> nav.selectTab(destination.screen)
                    }
                }
            ) {
                val navTransition = {
                    fadeIn(AuraMotion.scheme.fastEffectsSpec()) togetherWith
                        fadeOut(AuraMotion.scheme.fastEffectsSpec())
                }
                NavDisplay(
                    backStack = nav.entries,
                    modifier = Modifier.fillMaxSize(),
                    onBack = nav::pop,
                    entryDecorators = listOf(
                        rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator(viewModelStoreOwner = sessionOwner)
                    ),
                    sharedTransitionScope = this@SharedTransitionLayout,
                    transitionSpec = { navTransition() },
                    popTransitionSpec = { navTransition() },
                    predictivePopTransitionSpec = { navTransition() },
                    entryProvider = { entry ->
                        val contentKey = if (NavSpec.isSessionScopedTabRoot(entry.screen)) {
                            NavSpec.key(entry.screen)
                        } else {
                            "${entry.id}:${NavSpec.key(entry.screen)}"
                        }
                        NavEntry(
                            key = entry,
                            contentKey = contentKey
                        ) {
                            val screen = entry.screen
                            val active = entry == nav.topEntry
                            val isTabRoot = NavSpec.isSessionScopedTabRoot(screen)
                            var entryFocusTick by remember { mutableIntStateOf(nav.contentFocusTick) }
                            var entryPendingFocus by remember { mutableStateOf(nav.pendingFocus) }
                            if (active) {
                                entryFocusTick = nav.contentFocusTick
                                entryPendingFocus = nav.pendingFocus
                            }
                            val renderDestination: @Composable () -> Unit = {
                                val artworkSource = rememberSaveable { mutableStateOf<Long?>(null) }
                                CompositionLocalProvider(
                                    LocalArtworkTransition provides this@SharedTransitionLayout,
                                    LocalArtworkVisibility provides LocalNavAnimatedContentScope.current,
                                    LocalDestinationActive provides active,
                                    LocalArtworkSource provides artworkSource,
                                    LocalArtworkCorners provides artworkCorners
                                ) {
                                    Box(Modifier.fillMaxSize().padding(start = destinationInset(screen))) {
                                        DestinationFocusGate(active, restoreFocus = isTabRoot && screen != Screen.Home) {
                                            DestinationHost(
                                                app = app,
                                                player = player,
                                                nav = nav,
                                                top = screen,
                                                focusTick = entryFocusTick,
                                                pendingFocus = entryPendingFocus,
                                                nowPlayingFromRail = entry.openedFromRail && nav.shareRailArtwork,
                                                endSession = exitSession,
                                                onSwitchProfile = onSwitchProfile,
                                                refreshKey = sessionViewModels.refreshKey,
                                                onRefreshKey = sessionViewModels::bumpRefreshKey
                                            )
                                        }
                                    }
                                }
                            }
                            if (isTabRoot) {
                                tabStateHolder.SaveableStateProvider(key = NavSpec.key(screen)) {
                                    CompositionLocalProvider(LocalViewModelStoreOwner provides sessionOwner) {
                                        renderDestination()
                                    }
                                }
                            } else {
                                renderDestination()
                            }
                        }
                    }
                )
            }
        }
        // Long-press context menus + their playlist picker, always on top.
        ContextMenuHosts(app)
        }

        IdleScreensaverHost(app, player, screensaver) { nav.topEntry }

        // Pairing consent (USB-debugging style): drawn last so nothing can sit
        // over it, and it owns focus while it is up.
        MirrorPairingHost()
    }
    }
}

/**
 * Recreation-stable identity of the signed-in session, used as the composition
 * key for the whole signed-in subtree. Both fields survive process death, so
 * the same profile rebuilds the same key (and restores its back stack), while
 * a different profile gets a different key (and a fresh stack).
 */
private data class SessionKey(
    val serverUrl: String,
    val userId: String
)

private class SessionViewModels : ViewModel() {
    var owner = newOwner()
        private set
    var refreshKey by mutableIntStateOf(0)
        private set

    fun bumpRefreshKey() {
        refreshKey++
    }

    fun reset() {
        owner.viewModelStore.clear()
        owner = newOwner()
        refreshKey = 0
    }

    override fun onCleared() {
        owner.viewModelStore.clear()
    }

    private fun newOwner(): ViewModelStoreOwner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
}

/** Signed-out branch: login screen (with debug Quick Connect hooks) + pairing. */
@Composable
private fun SignedOutGate(app: AuraApp, onSignedIn: () -> Unit) {
    // Debug deep link: --es aura_debug_screen quickconnect renders the
    // Quick Connect panel with a fake code (no network) so the layout can
    // be checked without a second Jellyfin client.
    val debugLink by DebugNav.request.collectAsState()
    Box(Modifier.fillMaxSize()) {
        // "Sign in again" leaves the server address behind, so the login
        // screen comes back with the URL already filled in; "change server"
        // clears it and this is null.
        LoginScreen(
            app = app,
            initialServerUrl = app.jellyfin.auth.lastServerUrl,
            debugDemoCode = if (debugLink?.screen == "quickconnect" && debugLink?.auth != "qcstart") "123456" else null,
            debugStartQuickConnect = debugLink?.screen == "quickconnect" && debugLink?.auth == "qcstart",
            onSignedIn = {
                onSignedIn()
                val s = app.jellyfin.auth.session
                android.util.Log.i(
                    "AURA_AUTH",
                    "signed in: server=${com.hans.aura.data.AuthStore.host(s?.serverUrl)} " +
                        "user=${s?.userName}"
                )
            }
        )
        // A remote can pair before anyone signs in on the TV.
        MirrorPairingHost()
    }
}

/** The one place a [Screen] turns into a screen composable. */
@Composable
private fun DestinationHost(
    app: AuraApp,
    player: PlayerConnection,
    nav: com.hans.aura.ui.nav.NavState,
    top: Screen,
    focusTick: Int,
    pendingFocus: Boolean,
    nowPlayingFromRail: Boolean,
    endSession: (String, Boolean) -> Unit,
    onSwitchProfile: (com.hans.aura.data.Session) -> Unit,
    refreshKey: Int,
    onRefreshKey: () -> Unit
) {
    val actions = nav.actions
    val scope = rememberCoroutineScope()
    when (top) {
        Screen.Home -> HomeScreen(
            app = app,
            player = player,
            onSignOut = { endSession("sign out", true) },
            onOpenSearch = actions::onOpenSearch,
            onOpenSettings = { nav.selectTab(Screen.Settings) },
            onOpenCollection = actions::onOpenCollection,
            onOpenArtist = actions::onOpenArtist,
            onPlayTrack = { _, queue, idx -> player.playQueue(queue, idx, resume = true) },
            refreshKey = refreshKey,
            focusTick = focusTick
        )

        Screen.Artists, Screen.Albums, Screen.Tracks, Screen.Playlists, Screen.Liked -> LibraryScreen(
            app = app, kind = requireNotNull(NavSpec.libraryKind(top)), player = player,
            refreshKey = refreshKey,
            focusTick = focusTick,
            onOpenCollection = actions::onOpenCollection,
            onOpenArtist = actions::onOpenArtist,
            onSwitchCategory = actions::onSwitchLibraryCategory,
            onEditSmartPlaylist = actions::onEditSmartPlaylist,
            likedOnly = top == Screen.Liked,
            initialFocus = pendingFocus
        )

        Screen.Settings -> SettingsScreen(
            app = app,
            player = player,
            onRefreshLibrary = {
                scope.launch {
                    app.container.source.refreshAll()
                    onRefreshKey()
                }
            },
            onSignInAgain = { endSession("sign in again", false) },
            onChangeServer = { endSession("change server", true) },
            onSignOut = { endSession("sign out", true) },
            onLibrariesChanged = onRefreshKey,
            onSwitchProfile = onSwitchProfile
        )

        Screen.Search -> SearchScreen(
            app = app,
            player = player,
            focusTick = if (pendingFocus) 0 else focusTick,
            onBack = actions::onBack,
            onOpenCollection = actions::onOpenCollection,
            onOpenArtist = actions::onOpenArtist,
            // A catalog import just landed in the library: same key Settings uses.
            onLibraryChanged = onRefreshKey
        )

        Screen.NowPlaying -> NowPlayingScreen(
            app = app,
            player = player,
            onBack = actions::onBack,
            onOpenQueue = actions::onOpenQueue,
            onOpenAlbum = actions::onOpenCollection,
            onOpenArtist = actions::onOpenArtist,
            fromRail = nowPlayingFromRail
        )

        Screen.Queue -> QueueScreen(player = player, onBack = actions::onBack, initialFocus = pendingFocus)

        Screen.Genres -> GenresScreen(
            app = app,
            player = player,
            onBack = actions::onBack,
            onOpenGenre = actions::onOpenGenre,
            focusTick = focusTick,
            initialFocus = pendingFocus
        )

        is Screen.Genre -> GenreScreen(
            app = app,
            player = player,
            genreName = top.name,
            onBack = actions::onBack,
            onOpenCollection = actions::onOpenCollection,
            focusTick = focusTick,
            initialFocus = pendingFocus
        )

        is Screen.Collection -> CollectionScreen(
            app = app,
            collection = top.item,
            player = player,
            onBack = actions::onBack,
            focusTick = focusTick,
            initialFocus = pendingFocus,
            onOpenArtist = actions::onOpenArtist,
            onEditSmartPlaylist = actions::onEditSmartPlaylist
        )

        is Screen.SmartPlaylistEditor -> SmartPlaylistEditorScreen(
            app = app,
            playlistId = top.id,
            onBack = actions::onBack,
            initialFocus = pendingFocus
        )

        is Screen.Artist -> ArtistScreen(
            app = app,
            artist = top.item,
            player = player,
            onBack = actions::onBack,
            focusTick = focusTick,
            initialFocus = pendingFocus,
            onOpenCollection = actions::onOpenCollection,
            onOpenArtist = actions::onOpenArtist
        )
    }
}

/** Keeps the display awake while audio is playing (no screensaver mid-album). */
@Composable
private fun KeepScreenOnWhilePlaying(player: PlayerConnection) {
    val isPlayingNow by player.isPlaying.collectAsState()
    val activity = LocalActivity.current
    LaunchedEffect(isPlayingNow) {
        activity?.window?.let { w ->
            if (isPlayingNow) {
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
}
