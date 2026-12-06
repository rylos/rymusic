package com.hans.aura.data

import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

@Serializable
enum class SmartField {
    GENRE, ARTIST, YEARS, FAVORITE, NEVER_PLAYED, NOT_PLAYED_FOR, PLAYED_AT_LEAST, PLAYED_AT_MOST, ADDED_WITHIN
}

/** [text] is a genre or artist name; [from] is a first year, a number of days or a count; [to] a last year. */
@Serializable
data class SmartRule(val field: SmartField, val text: String = "", val from: Int = 0, val to: Int = 0)

@Serializable
enum class SmartSort(internal val order: String) {
    RANDOM("RANDOM()"),
    RECENTLY_ADDED("dateCreatedMs DESC, sortName"),
    MOST_PLAYED("playCount DESC, sortName"),
    /** Never played counts as longest ago. */
    LEAST_RECENTLY_PLAYED("lastPlayedMs, sortName"),
    YEAR("year DESC, album, sortName"),
    /** The name itself: a track's SortName starts with its disc and track number. */
    TITLE("cleanName, sortName")
}

/** No rule at all matches every track. */
@Serializable
data class SmartRules(
    val rules: List<SmartRule> = emptyList(),
    val matchAll: Boolean = true,
    val sort: SmartSort = SmartSort.RANDOM,
    val limit: Int = 100
)

@Serializable
data class SmartPlaylist(val id: String, val name: String, val rules: SmartRules)

/** The smart playlist's rules hold, but nothing can evaluate them right now. */
class SmartPlaylistUnavailableException(message: String) : IllegalStateException(message)

/**
 * Rule-based playlists that live only in Aura, per server and user.
 *
 * They are the user's own work, not a cache: sign-out, profile switch and a library
 * refresh leave them alone. Their tracks are never stored, [LibraryIndex] finds them
 * on every open. Ids carry [PREFIX] so [MediaRepository] can answer for them wherever
 * a playlist id is accepted, and no request for one ever reaches the server.
 */
class SmartPlaylists(
    private val session: () -> Session?,
    /** What a profile starts with until its first change. */
    private val readyMade: () -> List<SmartPlaylist>
) {
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    private fun owner(): String? = session()?.let { "${it.serverUrl.trimEnd('/')}|${it.userId}" }

    fun all(): List<SmartPlaylist> {
        val stored = Prefs.smartPlaylists(owner() ?: return emptyList()) ?: return readyMade()
        return parse(stored).orEmpty().mapNotNull(::decode)
    }

    private fun parse(stored: String): JsonArray? =
        runCatching { jellyfinJson.parseToJsonElement(stored) as JsonArray }.getOrNull()

    /** One by one: an entry this version cannot read must not hide the others. */
    private fun decode(entry: JsonElement): SmartPlaylist? =
        runCatching { jellyfinJson.decodeFromJsonElement<SmartPlaylist>(entry) }.getOrNull()

    fun find(id: String): SmartPlaylist? = all().firstOrNull { it.id == id }

    /** Adds [playlist], or replaces the one with its id in place. */
    fun save(playlist: SmartPlaylist) = write { list ->
        if (list.any { it.id == playlist.id }) list.map { if (it.id == playlist.id) playlist else it } else list + playlist
    }

    /** Puts a copy called [name] right behind the original. */
    fun duplicate(id: String, name: String): SmartPlaylist? {
        val copy = find(id)?.copy(id = newId(), name = name) ?: return null
        write { list -> list.flatMap { if (it.id == id) listOf(it, copy) else listOf(it) } }
        return copy
    }

    fun delete(id: String) = write { list -> list.filterNot { it.id == id } }

    /**
     * Entries [change] leaves alone go back as they were stored: a newer version may have
     * written some that cannot be read here, or with fields unknown here.
     */
    @Synchronized
    private fun write(change: (List<SmartPlaylist>) -> List<SmartPlaylist>) {
        val owner = owner() ?: return
        val stored = Prefs.smartPlaylists(owner)
        val entries = stored?.let(::parse)
        if (stored != null && entries == null) {
            AuraLog.w(AuraTag.INDEX, "stored smart playlists are unreadable, keeping a copy")
            Prefs.keepUnreadableSmartPlaylists(owner, stored)
        }
        val (readable, unreadable) = entries.orEmpty().map { it to decode(it) }.partition { it.second != null }
        val unchanged = readable.associate { (entry, playlist) -> playlist to entry }
        val playlists = change(if (stored == null) readyMade() else readable.mapNotNull { it.second })
        Prefs.setSmartPlaylists(owner, JsonArray(
            playlists.map { unchanged[it] ?: jellyfinJson.encodeToJsonElement(it) } + unreadable.map { it.first }
        ).toString())
        _revision.update { it + 1 }
    }

    companion object {
        private const val PREFIX = "smart:"
        fun isSmart(id: String): Boolean = id.startsWith(PREFIX)
        fun newId(): String = PREFIX + UUID.randomUUID()

        /** Ids are fixed so a restored screen still finds them before the first change is stored. */
        fun readyMade(favorites: String, neverPlayed: String, forgotten: String, recent: String) = listOf(
            SmartPlaylist("${PREFIX}favorites", favorites, SmartRules(listOf(SmartRule(SmartField.FAVORITE)))),
            SmartPlaylist("${PREFIX}never-played", neverPlayed, SmartRules(listOf(SmartRule(SmartField.NEVER_PLAYED)))),
            SmartPlaylist("${PREFIX}forgotten", forgotten, SmartRules(
                // Without the second rule this would be mostly tracks that were never played.
                listOf(SmartRule(SmartField.NOT_PLAYED_FOR, from = 90), SmartRule(SmartField.PLAYED_AT_LEAST, from = 1)),
                sort = SmartSort.LEAST_RECENTLY_PLAYED
            )),
            SmartPlaylist("${PREFIX}recent", recent, SmartRules(
                listOf(SmartRule(SmartField.ADDED_WITHIN, from = 30)), sort = SmartSort.RECENTLY_ADDED
            ))
        )
    }
}

/** A condition over `index_items`; names that no longer exist simply match nothing. */
internal fun SmartRules.toSql(nowMs: Long): Pair<String, List<Any>> {
    if (rules.isEmpty()) return "1" to emptyList()
    val args = mutableListOf<Any>()
    fun daysAgo(days: Int) = nowMs - TimeUnit.DAYS.toMillis(days.toLong())
    val clauses = rules.map { rule ->
        when (rule.field) {
            SmartField.GENRE -> "pk IN (SELECT itemPk FROM index_genres WHERE cleanName = ?)"
                .also { args.add(LibraryIndex.cleanValue(rule.text)) }
            SmartField.ARTIST -> "pk IN (SELECT itemPk FROM index_artists WHERE cleanName = ?)"
                .also { args.add(LibraryIndex.cleanValue(rule.text)) }
            SmartField.YEARS -> "year BETWEEN ? AND ?".also { args.addAll(listOf(rule.from, rule.to)) }
            SmartField.FAVORITE -> "favorite = 1"
            SmartField.NEVER_PLAYED -> "playCount = 0"
            SmartField.NOT_PLAYED_FOR -> "(lastPlayedMs IS NULL OR lastPlayedMs < ?)".also { args.add(daysAgo(rule.from)) }
            SmartField.PLAYED_AT_LEAST -> "playCount >= ?".also { args.add(rule.from) }
            SmartField.PLAYED_AT_MOST -> "playCount <= ?".also { args.add(rule.from) }
            SmartField.ADDED_WITHIN -> "dateCreatedMs >= ?".also { args.add(daysAgo(rule.from)) }
        }
    }
    // Parenthesised: a NULL column makes one clause unknown, never the whole condition.
    return clauses.joinToString(if (matchAll) " AND " else " OR ") { "($it)" } to args
}
