package com.hans.aura.ui.smart

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.Prefs
import com.hans.aura.data.SmartField
import com.hans.aura.data.SmartPlaylist
import com.hans.aura.data.SmartPlaylists
import com.hans.aura.data.SmartRule
import com.hans.aura.data.SmartRules
import java.time.Year
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** [key] identifies the row for focus and lazy layout while rules come and go. */
@Immutable
data class DraftRule(val key: Int, val rule: SmartRule)

@Immutable
data class SmartEditorState(
    val indexOn: Boolean,
    val isNew: Boolean,
    val name: String = "",
    val rules: List<DraftRule> = emptyList(),
    /** Everything but the rules themselves. */
    val settings: SmartRules = SmartRules(),
    /** Null until the index can answer. */
    val genres: List<String>? = null,
    val artists: List<String>? = null,
    val matches: Int? = null
) {
    val definition: SmartRules get() = settings.copy(rules = rules.map { it.rule })
}

class SmartPlaylistEditorViewModel(private val app: AuraApp, playlistId: String) : ViewModel() {
    private val store = app.container.smartPlaylists
    private val index = app.container.libraryIndex
    private val original = store.find(playlistId)
    private var nextKey = 0
    private var countJob: Job? = null

    private val _state = MutableStateFlow(SmartEditorState(
        indexOn = Prefs.libraryIndex,
        isNew = original == null,
        name = original?.name.orEmpty(),
        rules = original?.rules?.rules.orEmpty().map { DraftRule(nextKey++, it) },
        settings = original?.rules?.copy(rules = emptyList()) ?: SmartRules()
    ))
    val state: StateFlow<SmartEditorState> = _state.asStateFlow()
    private val initial = _state.value

    val dirty: Boolean get() = _state.value.let { it.name != initial.name || it.definition != initial.definition }

    init {
        // Emits at once, and again when a first sync fills the lists.
        viewModelScope.launch {
            index.revision.collect {
                val genres = index.genreNames()
                val artists = index.artistNames()
                _state.update { it.copy(genres = genres, artists = artists) }
                count()
            }
        }
    }

    fun enableIndex() {
        Prefs.libraryIndex = true
        index.refresh()
        _state.update { it.copy(indexOn = true) }
    }

    fun setName(name: String) = _state.update { it.copy(name = name) }

    fun change(settings: SmartRules) {
        _state.update { it.copy(settings = settings) }
        count()
    }

    /** Returns the new row's key. */
    fun add(rule: SmartRule): Int {
        val key = nextKey++
        _state.update { it.copy(rules = it.rules + DraftRule(key, rule)) }
        count()
        return key
    }

    fun change(key: Int, rule: SmartRule) {
        _state.update { state -> state.copy(rules = state.rules.map { if (it.key == key) it.copy(rule = rule) else it }) }
        count()
    }

    fun remove(key: Int) {
        _state.update { state -> state.copy(rules = state.rules.filterNot { it.key == key }) }
        count()
    }

    fun save() {
        val state = _state.value
        store.save(SmartPlaylist(
            id = original?.id ?: SmartPlaylists.newId(),
            // Typing is never required.
            name = state.name.trim().ifEmpty { app.getString(R.string.smart_default_name) },
            rules = state.definition
        ))
    }

    private fun count() {
        countJob?.cancel()
        countJob = viewModelScope.launch {
            // A held stepper changes the rules many times a second.
            delay(COUNT_DELAY_MS)
            val matches = index.smartMatches(_state.value.definition)
            _state.update { it.copy(matches = matches) }
        }
    }

    companion object {
        private const val COUNT_DELAY_MS = 150L
        val LIMITS = listOf(10, 25, 50, 100, 200, 300, 500, 1000)
        private val DAYS = listOf(1, 2, 3, 5, 7, 10, 14, 21, 30, 45, 60, 90, 120, 180, 270, 365, 730, 1095)
        private const val FIRST_YEAR = 1900
        private const val MAX_PLAYS = 999

        /** A rule with a useful starting value; genre and artist get theirs from the list. */
        fun newRule(field: SmartField): SmartRule = when (field) {
            SmartField.YEARS -> Year.now().value.let { SmartRule(field, from = it - 10, to = it) }
            SmartField.NOT_PLAYED_FOR -> SmartRule(field, from = 90)
            SmartField.ADDED_WITHIN -> SmartRule(field, from = 30)
            SmartField.PLAYED_AT_LEAST, SmartField.PLAYED_AT_MOST -> SmartRule(field, from = 5)
            else -> SmartRule(field)
        }

        /** The next value of [steps] in the direction of [by]; a value off the list joins it. */
        fun step(steps: List<Int>, value: Int, by: Int): Int =
            (if (by > 0) steps.firstOrNull { it > value } else steps.lastOrNull { it < value }) ?: value

        fun step(rule: SmartRule, by: Int): SmartRule = when (rule.field) {
            SmartField.NOT_PLAYED_FOR, SmartField.ADDED_WITHIN -> rule.copy(from = step(DAYS, rule.from, by))
            SmartField.PLAYED_AT_LEAST -> rule.copy(from = (rule.from + by).coerceIn(1, MAX_PLAYS))
            SmartField.PLAYED_AT_MOST -> rule.copy(from = (rule.from + by).coerceIn(0, MAX_PLAYS))
            else -> rule
        }

        /** Moving one end past the other takes it along, so the range is never empty. */
        fun stepFirstYear(rule: SmartRule, by: Int): SmartRule {
            val from = (rule.from + by).coerceIn(FIRST_YEAR, Year.now().value)
            return rule.copy(from = from, to = maxOf(rule.to, from))
        }

        fun stepLastYear(rule: SmartRule, by: Int): SmartRule {
            val to = (rule.to + by).coerceIn(FIRST_YEAR, Year.now().value)
            return rule.copy(from = minOf(rule.from, to), to = to)
        }
    }
}
