package com.hans.aura.data

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Everything Home can show, declared in the default order. [key] is both the
 * persisted name and the row's lazy-list key, so it must never change.
 */
enum class HomeSection(val key: String) {
    /** The preview banner. Pinned above the list, so it can be hidden but not moved. */
    HERO("hero"),
    PINNED("shelf_pinned"),
    QUICK_ACCESS("quickAccess"),
    RECENTLY_PLAYED("shelf_recent_played"),
    RECENT_ARTISTS("shelf_recent_artists"),
    RECENT_ALBUMS("shelf_recent_albums"),
    ATMOS("shelf_atmos"),
    ARTISTS("shelf_artists"),
    PLAYLISTS("shelf_playlists");

    companion object {
        fun of(key: String): HomeSection? = entries.firstOrNull { it.key == key }
    }
}

/** Order and visibility of Home's sections. The default value is the stock Home. */
@Immutable
data class HomeLayout(
    val order: List<HomeSection> = HomeSection.entries,
    val hidden: Set<HomeSection> = emptySet()
) {
    /** The list rows to draw, top to bottom ([HomeSection.HERO] is not a list row). */
    val rows: List<HomeSection> get() = order.filter { it != HomeSection.HERO && it !in hidden }

    fun shows(section: HomeSection): Boolean = section !in hidden

    /**
     * Whether [section]'s data must be loaded. Quick access keeps its main
     * sources alive when their own rows are hidden, so it still has something
     * to offer; Atmos albums and artists only join it while their rows show.
     */
    fun needs(section: HomeSection): Boolean = shows(section) ||
        (shows(HomeSection.QUICK_ACCESS) && section in quickAccessSources)

    fun toggled(section: HomeSection): HomeLayout =
        copy(hidden = if (section in hidden) hidden - section else hidden + section)

    fun canMove(section: HomeSection, to: Int): Boolean =
        section != HomeSection.HERO && to in 1..order.lastIndex && to != order.indexOf(section)

    /** Moves [section] to index [to] of [order]; index 0 belongs to the hero. */
    fun moved(section: HomeSection, to: Int): HomeLayout =
        if (!canMove(section, to)) this
        else copy(order = (order - section).toMutableList().apply { add(to, section) })

    companion object {
        private val quickAccessSources =
            setOf(HomeSection.RECENTLY_PLAYED, HomeSection.RECENT_ALBUMS, HomeSection.PLAYLISTS)

        /**
         * Rebuilds a layout from stored keys. Keys this version does not know are
         * ignored; a section the stored layout does not know follows the section
         * it follows by default.
         */
        fun merge(orderKeys: List<String>, hiddenKeys: Set<String>): HomeLayout {
            val order = orderKeys.mapNotNull(HomeSection::of).distinct().toMutableList()
            order.remove(HomeSection.HERO)
            order.add(0, HomeSection.HERO)
            HomeSection.entries.zipWithNext { previous, section ->
                if (section !in order) order.add(order.indexOf(previous) + 1, section)
            }
            return HomeLayout(order, hiddenKeys.mapNotNull(HomeSection::of).toSet())
        }
    }
}

/** The app-wide Home layout: [Prefs] mirrored as a flow so a kept-alive Home follows edits. */
object HomeLayouts {
    private val _current = MutableStateFlow(HomeLayout())
    val current: StateFlow<HomeLayout> = _current.asStateFlow()

    /** Call once at startup, after Prefs.init. */
    fun load() {
        _current.value = HomeLayout.merge(Prefs.homeRowOrder, Prefs.homeHiddenRows)
    }

    fun update(layout: HomeLayout) {
        // A default order is stored as "none", so it keeps following later versions' default.
        Prefs.homeRowOrder = if (layout.order == HomeSection.entries) emptyList() else layout.order.map { it.key }
        Prefs.homeHiddenRows = layout.hidden.mapTo(mutableSetOf()) { it.key }
        _current.value = layout
    }

    fun reset() = update(HomeLayout())
}

/**
 * Playlists pinned to Home, per server and user, in the order they were pinned.
 * Only ids are stored. A playlist deleted on the server keeps its id here and is
 * simply not drawn, so a server that is briefly missing a library loses no pins.
 */
object HomePins {
    private val _revision = MutableStateFlow(0)

    /** Changes on every edit; read [ids] for the profile at hand. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun ids(session: Session?): List<String> = session?.let(Prefs::homePins).orEmpty()

    fun toggle(session: Session, playlistId: String) {
        val pins = ids(session)
        Prefs.setHomePins(session, if (playlistId in pins) pins - playlistId else pins + playlistId)
        _revision.value++
    }
}
