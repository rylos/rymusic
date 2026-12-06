package com.hans.aura.ui.nav

import androidx.navigation3.runtime.NavKey
import com.hans.aura.model.Album
import com.hans.aura.model.Genre as MediaGenre
import com.hans.aura.model.Playlist
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import com.hans.aura.model.Artist as MediaArtist
import com.hans.aura.model.CollectionItem
import com.hans.aura.model.MediaItem

/**
 * Every destination the app can show. Screens carry only their payload; all
 * per-screen metadata (saveable-state key, remote vocabulary, debug alias,
 * library kind) lives in [ScreenMeta] so no mapping is duplicated.
 *
 * Screens are [Serializable] because the back stack is persisted across
 * process death by `rememberNavBackStack`. Item screens save only id + type +
 * name: the full [CollectionItem]/[MediaArtist] stays in memory via
 * [Transient] and is re-hydrated by the destination's ViewModel after a
 * restore. Persisting the whole item would risk `TransactionTooLargeException`
 * (long overviews, image tags) with a deep stack.
 */
@Serializable
internal sealed interface Screen : NavKey {
    val meta: ScreenMeta

    @Serializable
    data object Home : Screen {
        override val meta = ScreenMeta.HOME
    }

    @Serializable
    data object Artists : Screen {
        override val meta = ScreenMeta.ARTISTS
    }

    @Serializable
    data object Albums : Screen {
        override val meta = ScreenMeta.ALBUMS
    }

    @Serializable
    data object Tracks : Screen {
        override val meta = ScreenMeta.TRACKS
    }

    @Serializable
    data object Liked : Screen {
        override val meta = ScreenMeta.LIKED
    }

    @Serializable
    data object Playlists : Screen {
        override val meta = ScreenMeta.PLAYLISTS
    }

    @Serializable
    data object Search : Screen {
        override val meta = ScreenMeta.SEARCH
    }

    @Serializable
    data object Settings : Screen {
        override val meta = ScreenMeta.SETTINGS
    }

    @Serializable
    data object NowPlaying : Screen {
        override val meta = ScreenMeta.NOWPLAYING
    }

    @Serializable
    data object Queue : Screen {
        override val meta = ScreenMeta.QUEUE
    }

    @Serializable
    data object Genres : Screen {
        override val meta = ScreenMeta.GENRES
    }

    @Serializable
    data class Genre(val name: String) : Screen {
        override val meta = ScreenMeta.GENRE
    }

    /** Rule editor; a blank [id] starts a new smart playlist. */
    @Serializable
    data class SmartPlaylistEditor(val id: String = "") : Screen {
        override val meta = ScreenMeta.SMART_EDITOR
    }

    @Serializable
    data class Collection(
        val id: String,
        val name: String,
        val kind: CollectionKind,
        @Transient private val fullItem: CollectionItem? = null
    ) : Screen {
        override val meta = ScreenMeta.COLLECTION

        constructor(item: CollectionItem) : this(
            id = item.id,
            name = item.name,
            kind = CollectionKind.of(item),
            fullItem = item
        )

        /** Full item for an in-process push; a display stub after a restore. */
        val item: CollectionItem get() = fullItem ?: kind.stub(id, name)
    }

    @Serializable
    data class Artist(
        val id: String,
        val name: String,
        @Transient private val fullItem: MediaArtist? = null
    ) : Screen {
        override val meta = ScreenMeta.ARTIST

        constructor(item: MediaArtist) : this(
            id = item.id,
            name = item.name,
            fullItem = item
        )

        /** Full artist for an in-process push; a stub after a restore. */
        val item: MediaArtist get() = fullItem ?: MediaArtist(id = id, name = name)
    }
}

/** Persisted kind of a [Screen.Collection]; the ViewModel loads the rest. */
@Serializable
internal enum class CollectionKind {
    ALBUM,
    PLAYLIST,
    GENRE;

    fun stub(id: String, name: String): CollectionItem = when (this) {
        ALBUM -> Album(id = id, name = name)
        PLAYLIST -> Playlist(id = id, name = name)
        GENRE -> MediaGenre(id = id, name = name)
    }

    companion object {
        fun of(item: CollectionItem): CollectionKind = when (item) {
            is Album -> ALBUM
            is Playlist -> PLAYLIST
            is MediaGenre -> GENRE
        }
    }
}

/**
 * The single source of truth for screen metadata.
 *
 *  - [keyPrefix]    first half of the SaveableStateProvider key; item/screen
 *                   screens append `:name` / `:id` (see [NavSpec.key]).
 *  - [mirrorKind]   the name a paired remote understands this screen by. The
 *                   remote's vocabulary is its own (no `col:` internals), and
 *                   Genres publish `albums` because a remote only knows
 *                   "browsing albums".
 *  - [routeName]    the route a remote may navigate TO (null = not addressable).
 *  - [debugAlias]   the name accepted by `--es aura_debug_screen` (null = none).
 *  - [libraryKind]  LibraryScreen kind when this screen lists a library.
 *  - [takesItem]    the screen wraps a domain item that must be resolved first.
 */
internal enum class ScreenMeta(
    val keyPrefix: String,
    val mirrorKind: String,
    val routeName: String? = null,
    val debugAlias: String? = null,
    val libraryKind: String? = null,
    val takesItem: Boolean = false
) {
    HOME("home", "home", "home", "home"),
    ARTISTS("artists", "artists", "artists", "artists", libraryKind = "Artists"),
    ALBUMS("albums", "albums", "albums", "albums", libraryKind = "Albums"),
    TRACKS("tracks", "tracks", "tracks", "tracks", libraryKind = "Tracks"),
    LIKED("liked", "tracks", debugAlias = "liked", libraryKind = "Tracks"),
    PLAYLISTS("playlists", "playlists", "playlists", "playlists", libraryKind = "Playlists"),
    SEARCH("search", "search", "search", "search"),
    SETTINGS("settings", "settings", "settings", "settings"),
    NOWPLAYING("nowplaying", "nowplaying", "nowplaying", "nowplaying"),
    QUEUE("queue", "queue", "queue", "queue"),
    GENRES("genres", "albums", debugAlias = "genres"),
    GENRE("genre", "albums"),
    SMART_EDITOR("smartedit", "playlists"),
    COLLECTION("col", "collection", "collection", takesItem = true),
    ARTIST("artist", "artist", "artist", takesItem = true);
}

/** Derived lookups — every screen↔string mapping in the app comes from here. */
internal object NavSpec {

    /** Screens with no payload, in one place so meta lookups stay data-driven. */
    private val simpleScreens: List<Screen> = listOf(
        Screen.Home, Screen.Artists, Screen.Albums, Screen.Tracks, Screen.Playlists,
        Screen.Search, Screen.Settings, Screen.NowPlaying, Screen.Queue, Screen.Genres, Screen.Liked
    )

    fun isLibraryScreen(screen: Screen): Boolean =
        screen is Screen.Albums || screen is Screen.Artists ||
            screen is Screen.Tracks || screen is Screen.Playlists

    /** Screens offered in Settings > Start screen, in display order. */
    val startScreens: List<Screen> = listOf(
        Screen.Home, Screen.Playlists, Screen.Albums, Screen.Artists,
        Screen.Tracks, Screen.Liked, Screen.Genres
    )

    /** Screen for a stored start-screen key; Home when unset or unknown. */
    fun startScreen(storedKey: String?): Screen =
        startScreens.firstOrNull { key(it) == storedKey } ?: Screen.Home

    /** Remote routes that replace the stack instead of pushing onto it. */
    private val rootRoutes = setOf(
        ScreenMeta.HOME, ScreenMeta.ARTISTS, ScreenMeta.ALBUMS, ScreenMeta.TRACKS,
        ScreenMeta.PLAYLISTS, ScreenMeta.SEARCH, ScreenMeta.SETTINGS
    )

    /**
     * Saveable-state key. Format is byte-identical to the pre-refactor keys:
     * `home`, `artists`, `albums`, `tracks`, `playlists`, `search`, `settings`,
     * `nowplaying`, `queue`, `genres`, `genre:NAME`, `col:ID`, `artist:ID`.
     */
    fun key(screen: Screen): String = when (screen) {
        is Screen.Genre -> "${screen.meta.keyPrefix}:${screen.name}"
        is Screen.SmartPlaylistEditor -> "${screen.meta.keyPrefix}:${screen.id}"
        is Screen.Collection -> "${screen.meta.keyPrefix}:${screen.item.id}"
        is Screen.Artist -> "${screen.meta.keyPrefix}:${screen.item.id}"
        else -> screen.meta.keyPrefix
    }

    fun libraryKind(screen: Screen): String? = screen.meta.libraryKind

    /** What a paired remote is told we are showing: name to item id. */
    fun mirrorPublish(screen: Screen): Pair<String, String?> = screen.meta.mirrorKind to when (screen) {
        is Screen.Collection -> screen.item.id
        is Screen.Artist -> screen.item.id
        else -> null
    }

    fun isRootRoute(screen: Screen): Boolean = screen.meta in rootRoutes

    /**
     * Tab roots whose ViewModels and scroll/focus state stay scoped to the
     * signed-in session so switching rail tabs does not reload or lose place.
     * Pushed destinations (Collection, Artist, Genre, Queue, NowPlaying) are
     * scoped per NavDisplay entry and cleared on pop.
     */
    fun isSessionScopedTabRoot(screen: Screen): Boolean = when (screen) {
        Screen.Home,
        Screen.Artists,
        Screen.Albums,
        Screen.Tracks,
        Screen.Liked,
        Screen.Playlists,
        Screen.Genres,
        Screen.Search,
        Screen.Settings -> true
        else -> false
    }

    /** True when a remote route needs an item fetched before it can be shown. */
    fun routeNeedsItem(route: String?): Boolean =
        route != null && ScreenMeta.entries.any { it.routeName == route && it.takesItem }

    /** Screen for a remote route; item screens need [resolvedItem] for [itemId]. */
    fun fromMirrorRoute(route: String?, itemId: String?, resolvedItem: MediaItem?): Screen? {
        if (route == null) return null
        val meta = ScreenMeta.entries.firstOrNull { it.routeName == route } ?: return null
        if (!meta.takesItem) return meta.resolve(null)
        // Ignore a resolved item that is not the one the remote asked for.
        if (itemId == null || resolvedItem == null || resolvedItem.id != itemId) return null
        return meta.resolve(resolvedItem)
    }

    /** Screen for an `--es aura_debug_screen <alias>` alias. */
    fun fromDebugScreen(alias: String?): Screen? {
        if (alias == null) return null
        val meta = ScreenMeta.entries.firstOrNull { it.debugAlias == alias } ?: return null
        return meta.resolve(null)
    }

    private fun ScreenMeta.resolve(item: MediaItem?): Screen? = when (this) {
        ScreenMeta.COLLECTION -> (item as? CollectionItem)?.let { Screen.Collection(it) }
        ScreenMeta.ARTIST -> (item as? MediaArtist)?.let { Screen.Artist(it) }
        else -> simpleScreens.firstOrNull { it.meta == this }
    }
}
