package com.hans.aura.ui.home

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hans.aura.AuraApp
import com.hans.aura.data.HomeLayout
import com.hans.aura.data.HomeLayouts
import com.hans.aura.data.HomePins
import com.hans.aura.data.HomeSection
import com.hans.aura.data.LibraryFilter
import com.hans.aura.data.MusicSources
import com.hans.aura.ui.common.UiText
import com.hans.aura.ui.common.toUiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.hans.aura.data.SourceQueries
import com.hans.aura.model.Album
import com.hans.aura.model.Artist
import com.hans.aura.model.MediaItem
import com.hans.aura.model.Playlist

private const val TAG = "AURA_HOME"

/**
 * Home's shelves. `null` = unavailable, empty list = loaded empty (the shelf hides).
 *
 * Every shelf is answered by the installed MusicSource, so a backend that has no
 * playlists simply reports none and that shelf never appears.
 */
@Immutable
data class HomeUiState(
    val recentlyPlayed: List<MediaItem>? = null,
    val recentArtists: List<Artist>? = null,
    val recentAlbums: List<Album>? = null,
    val atmosAlbums: List<Album>? = null,
    val artists: List<Artist>? = null,
    val playlists: List<Playlist>? = null,
    val loading: Boolean = false,
    val error: UiText? = null,
    /** Only a backend with play history has these shelves at all. */
    val historyShelves: Boolean = false,
    /** Which sections to draw, and in what order. Shelves it does not need stay null. */
    val layout: HomeLayout = HomeLayout(),
    /** Pinned playlist ids; [pinned] holds those the server still has, in this order. */
    val pins: List<String> = emptyList(),
    val pinned: List<Playlist>? = null,
    /** False while some of [pins] have not been looked up yet. */
    val pinnedComplete: Boolean = false
) {
    /** No content to keep visible behind a full-page failure surface. */
    val allShelvesEmpty: Boolean
        get() = listOf(pinned, recentlyPlayed, recentArtists, recentAlbums, atmosAlbums, artists, playlists)
            .all { it.isNullOrEmpty() }

    val fullyCached: Boolean
        get() = HomeSection.entries.none(::missing)

    /** True when the layout needs [section] and its data has not arrived. */
    fun missing(section: HomeSection): Boolean = layout.needs(section) && when (section) {
        HomeSection.HERO, HomeSection.QUICK_ACCESS -> false
        HomeSection.PINNED -> pins.isNotEmpty() && !pinnedComplete
        HomeSection.RECENTLY_PLAYED, HomeSection.RECENT_ARTISTS -> historyShelves && items(section) == null
        else -> items(section) == null
    }

    /** What [section]'s row lists; null for an unloaded shelf. */
    fun items(section: HomeSection): List<MediaItem>? = when (section) {
        HomeSection.HERO -> null
        HomeSection.PINNED -> pinned
        HomeSection.QUICK_ACCESS -> quickAccess
        HomeSection.RECENTLY_PLAYED -> recentlyPlayed
        HomeSection.RECENT_ARTISTS -> recentArtists
        HomeSection.RECENT_ALBUMS -> recentAlbums
        HomeSection.ATMOS -> atmosAlbums
        HomeSection.ARTISTS -> artists
        HomeSection.PLAYLISTS -> playlists
    }

    /**
     * This state under another layout and pin list: drops shelves nothing shows
     * any more and fills the Pinned row from playlists that are already loaded.
     */
    internal fun arranged(layout: HomeLayout, pins: List<String>): HomeUiState {
        fun <T> List<T>?.ifNeeded(section: HomeSection) = takeIf { layout.needs(section) }
        val known = (playlists.orEmpty() + pinned.orEmpty()).associateBy { it.id }
        val complete = layout.needs(HomeSection.PINNED) &&
            pins.all { it in known || (pinnedComplete && it in this.pins) }
        return copy(
            layout = layout,
            pins = pins,
            pinned = pins.mapNotNull(known::get).takeIf { complete || it.isNotEmpty() }
                .ifNeeded(HomeSection.PINNED),
            pinnedComplete = complete,
            recentlyPlayed = recentlyPlayed.ifNeeded(HomeSection.RECENTLY_PLAYED),
            recentArtists = recentArtists.ifNeeded(HomeSection.RECENT_ARTISTS),
            recentAlbums = recentAlbums.ifNeeded(HomeSection.RECENT_ALBUMS),
            atmosAlbums = atmosAlbums.ifNeeded(HomeSection.ATMOS),
            artists = artists.ifNeeded(HomeSection.ARTISTS),
            playlists = playlists.ifNeeded(HomeSection.PLAYLISTS)
        )
    }

    /** Up to 8 distinct shortcut items for the 2x4 Home Quick-Access grid. */
    val quickAccess: List<MediaItem>
        get() = buildList {
            val seen = HashSet<String>()
            fun addUpTo(source: List<MediaItem>?, maxToAdd: Int) {
                var added = 0
                source?.forEach { item ->
                    if (size < 8 && added < maxToAdd && seen.add(item.id)) {
                        add(item)
                        added++
                    }
                }
            }
            addUpTo(recentAlbums, 3)
            addUpTo(playlists, 2)
            addUpTo(atmosAlbums, 2)
            addUpTo(recentlyPlayed, 2)
            listOf(recentAlbums, atmosAlbums, playlists, recentlyPlayed, artists).forEach { shelf ->
                shelf?.forEach { item ->
                    if (size < 8 && seen.add(item.id)) add(item)
                }
            }
        }
}

/**
 * Home's shelves: 24h LibraryCache reads/writes plus the queries that fill
 * them. Keeping this out of the composable means the shelves survive a visit to
 * a detail screen and BACK without a refetch.
 *
 * The queries go through [SourceQueries] rather than the server client, so the
 * same shelves work on any installed [com.hans.aura.data.MusicSource]. A shelf
 * the source cannot answer comes back empty instead of failing the screen.
 */
class HomeViewModel(private val app: AuraApp) : ViewModel() {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    // AppRoot's refreshKey starts at 0; the first LaunchedEffect(0) must not
    // double-load what init already fetched.
    private var refreshKeySeen = 0

    // Cache-key scope. The user id exists on every backend (non-Jellyfin builds
    // install a synthetic session), so the keys stay as they were.
    private val userId: String get() = app.jellyfin.auth.session?.userId ?: ""

    // Its own scope: this collector lives as long as the model, while the jobs
    // in viewModelScope are loads that finish.
    private val layoutScope = CoroutineScope(viewModelScope.coroutineContext + Job())

    init {
        _state.value = HomeUiState().arranged(HomeLayouts.current.value, currentPins())
        load()
        // Home stays alive behind the other tabs, so edits made in Settings or a
        // playlist menu reach it here. The replayed first value changes nothing.
        layoutScope.launch {
            combine(HomeLayouts.current, HomePins.revision) { layout, _ -> layout }
                .collect { onLayout(it, currentPins()) }
        }
    }

    override fun onCleared() = layoutScope.cancel()

    private fun currentPins(): List<String> = HomePins.ids(app.jellyfin.auth.session)

    private fun onLayout(layout: HomeLayout, pins: List<String>) {
        if (_state.value.layout == layout && _state.value.pins == pins) return
        _state.update { it.arranged(layout, pins) }
        if (_state.value.fullyCached) {
            loadJob?.cancel()
            _state.update { it.copy(loading = false, error = null) }
        } else {
            load(keepLoaded = true)
        }
    }

    /** Settings > Refresh library clears LibraryCache, then bumps this. */
    fun onRefreshKey(key: Int) {
        if (key == refreshKeySeen) return
        refreshKeySeen = key
        load()
    }

    fun retry() = load()

    /** [keepLoaded] only fills gaps; otherwise every shelf is read again from the cache. */
    private fun load(keepLoaded: Boolean = false) {
        loadJob?.cancel()
        val uid = userId
        val channelEpoch = com.hans.aura.tvchannel.HomeChannelPublisher.epoch
        val history = MusicSources.current?.hasPlayHistory == true
        _state.update { it.copy(loading = true, historyShelves = history) }
        loadJob = viewModelScope.launch {
            // Session cache first: a fully cached Home does no network at all.
            val old = _state.value
            val have = if (keepLoaded) old else {
                HomeUiState(historyShelves = history, layout = old.layout, pins = old.pins)
            }
            suspend fun <T> restored(section: HomeSection, loaded: List<T>?, cached: suspend () -> List<T>?) =
                if (have.missing(section)) cached() else loaded
            val cachedPins = restored(HomeSection.PINNED, null) {
                SourceQueries.cachedPlaylists(pinnedCacheKey(uid, have.pins))
            }
            _state.value = have.copy(
                loading = true,
                error = null,
                pinned = cachedPins?.inOrder(have.pins) ?: have.pinned,
                pinnedComplete = have.pinnedComplete || cachedPins != null,
                recentlyPlayed = restored(HomeSection.RECENTLY_PLAYED, have.recentlyPlayed) { SourceQueries.cachedItems("home_recent:$uid") },
                recentArtists = restored(HomeSection.RECENT_ARTISTS, have.recentArtists) { SourceQueries.cachedArtists("home_recent_artists:$uid") },
                recentAlbums = restored(HomeSection.RECENT_ALBUMS, have.recentAlbums) { SourceQueries.cachedAlbums("home_new:$uid") },
                atmosAlbums = restored(HomeSection.ATMOS, have.atmosAlbums) { SourceQueries.cachedAlbums("home_atmos:$uid") },
                artists = restored(HomeSection.ARTISTS, have.artists) { SourceQueries.cachedArtists("home_artists:$uid") },
                playlists = restored(HomeSection.PLAYLISTS, have.playlists) { SourceQueries.cachedPlaylists("home_playlists:$uid") }
            )
            if (_state.value.fullyCached) {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            try {
                withContext(Dispatchers.IO) { fetchMissing(uid) }
                val channelItems = (_state.value.atmosAlbums.orEmpty() + _state.value.recentAlbums.orEmpty())
                val serverUrl = app.jellyfin.auth.session?.serverUrl.orEmpty()
                if (channelItems.isNotEmpty() && serverUrl.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        com.hans.aura.tvchannel.HomeChannelPublisher.publish(app, channelItems, serverUrl, channelEpoch)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "shelf load failed: ${e.message}")
                _state.update { it.copy(error = e.toUiText()) }
            } finally {
                if (isActive) _state.update { it.copy(loading = false) }
            }
        }
    }

    /**
     * Unsupported shelves are empty; failed shelves stay unloaded for Retry.
     */
    private suspend fun <T : MediaItem> shelf(name: String, query: suspend () -> List<T>): List<T>? =
        runCatching { query() }
            .onFailure { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "shelf \"$name\" unavailable: ${e.message}")
                // Remembered only so an all-empty Home can explain itself; a
                // Home with other shelves loaded never shows this.
                _state.update { it.copy(error = it.error ?: e.toUiText()) }
            }
            .getOrNull()

    // The ids are part of the key: a list cached for other pins must not answer for these.
    private fun pinnedCacheKey(uid: String, pins: List<String>) = "home_pinned:$uid:${pins.joinToString(",")}"

    private fun List<Playlist>.inOrder(pins: List<String>): List<Playlist> {
        val byId = associateBy { it.id }
        return pins.mapNotNull(byId::get)
    }

    private suspend fun fetchMissing(uid: String) = coroutineScope {
        if (_state.value.missing(HomeSection.PINNED)) {
            val pins = _state.value.pins
            launch {
                // A lookup by id: a playlist deleted on the server is just not in the answer.
                val items = shelf("pinned") {
                    SourceQueries.playlists(
                        LibraryFilter.ItemsQuery(
                            includeItemTypes = "Playlist", ids = pins.joinToString(","),
                            recursive = true, limit = pins.size
                        ), cacheKey = pinnedCacheKey(uid, pins)
                    ).items
                }
                if (items != null) _state.update {
                    if (it.pins == pins) it.copy(pinned = items.inOrder(pins), pinnedComplete = true) else it
                }
            }
        }
        // Browse queries go through SourceQueries: the installed source decides
        // how (or whether) to answer, and hidden libraries still apply on Jellyfin.
        if (_state.value.missing(HomeSection.RECENTLY_PLAYED)) {
            launch {
                val items = shelf("recently played") { SourceQueries.recentlyPlayed(limit = 20, cacheKey = "home_recent:$uid") }
                _state.update { it.copy(recentlyPlayed = items) }
            }
        }
        if (_state.value.missing(HomeSection.RECENT_ARTISTS)) {
            launch {
                val items = shelf("recently played artists") { SourceQueries.recentArtists(limit = 20, cacheKey = "home_recent_artists:$uid") }
                _state.update { it.copy(recentArtists = items) }
            }
        }
        val recentAlbums = if (_state.value.missing(HomeSection.RECENT_ALBUMS)) {
            async {
                val items = shelf("recently added") {
                    SourceQueries.recentlyAddedAlbums(limit = 20, cacheKey = "home_new:$uid").items
                }
                _state.update { it.copy(recentAlbums = items) }
            }
        } else null
        if (_state.value.missing(HomeSection.ATMOS)) {
            launch {
                val items = shelf("atmos") {
                    // Reuse the session-cached AtmosCatalog — never a second
                    // whole-library scan. Its ids are matched against the already
                    // fetched "Recently added" page first (zero extra queries); only
                    // when that page holds no Atmos album do we page the album list.
                    val atmosIds = SourceQueries.atmosAlbumIds()
                    recentAlbums?.await()
                    SourceQueries.homeAtmosAlbums(atmosIds, "home_new:$uid", "home_atmos:$uid")
                }
                _state.update { it.copy(atmosAlbums = items) }
            }
        }
        if (_state.value.missing(HomeSection.ARTISTS)) {
            launch {
                val items = shelf("artists") { SourceQueries.artists(limit = 100, cacheKey = "home_artists:$uid").items }
                _state.update { it.copy(artists = items) }
            }
        }
        if (_state.value.missing(HomeSection.PLAYLISTS)) {
            launch {
                // Empty on a source without playlists: the shelf is then not drawn.
                val items = shelf("playlists") {
                    SourceQueries.playlists(limit = 50, cacheKey = "home_playlists:$uid").items
                }
                _state.update { it.copy(playlists = items) }
            }
        }
    }
}
