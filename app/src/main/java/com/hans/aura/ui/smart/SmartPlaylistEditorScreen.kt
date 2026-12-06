package com.hans.aura.ui.smart

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.hans.aura.AuraApp
import com.hans.aura.R
import com.hans.aura.data.SmartField
import com.hans.aura.data.SmartRule
import com.hans.aura.data.SmartSort
import com.hans.aura.ui.common.AuraTextField
import com.hans.aura.ui.common.ConfirmDialog
import com.hans.aura.ui.common.FocusKeeper
import com.hans.aura.ui.common.InitialFocusOnPush
import com.hans.aura.ui.common.requestFocusOnFrame
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.AuraTypography
import com.hans.aura.ui.theme.SurfaceHigh
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary
import kotlinx.coroutines.launch

private class Choice(
    val title: String,
    val options: List<String>,
    val selected: Int,
    /** Focus id of the control to go back to. */
    val invoker: String,
    val onPick: (Int) -> Unit
)

/**
 * Rule editor, made for a remote: every value is picked from a list or stepped, and
 * only the name can be typed. One control per action, so LEFT/RIGHT always moves the
 * cursor and OK always acts.
 */
@Composable
internal fun SmartPlaylistEditorScreen(
    app: AuraApp,
    playlistId: String,
    onBack: () -> Unit,
    initialFocus: Boolean = false,
    viewModel: SmartPlaylistEditorViewModel = viewModel(
        factory = viewModelFactory { initializer { SmartPlaylistEditorViewModel(app, playlistId) } }
    )
) {
    val state by viewModel.state.collectAsState()
    if (!state.indexOn) {
        IndexOffer(initialFocus, onAccept = viewModel::enableIndex, onDecline = onBack)
        return
    }

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val keeper = remember { FocusKeeper() }
    val keyboard = LocalSoftwareKeyboardController.current
    var choice by remember { mutableStateOf<Choice?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    // Accepting the offer replaces the screen's content, which needs focus like a push does.
    InitialFocusOnPush(true, keeper.requesterFor(MATCH))
    BackHandler(enabled = choice == null && !confirmDiscard) {
        if (viewModel.dirty) confirmDiscard = true else onBack()
    }

    fun focus(id: String, row: Int? = null) {
        scope.launch {
            if (!keeper.requesterFor(id).requestFocusOnFrame() && row != null) {
                listState.scrollToItem(row)
                keeper.requesterFor(id).requestFocusOnFrame()
            }
        }
    }

    val fieldNames = SmartField.entries.map { stringResource(it.label) }
    val sortNames = SmartSort.entries.map { stringResource(it.label) }

    fun chooseName(field: SmartField, current: String, invoker: String, onPick: (String) -> Unit) {
        val names = (if (field == SmartField.GENRE) state.genres else state.artists).orEmpty()
        choice = Choice(fieldNames[field.ordinal], names, names.indexOf(current), invoker) { onPick(names[it]) }
    }

    // Explicit, because rows hold different controls: a search by position skips rows
    // that have nothing straight above or below the cursor.
    val rowIds = listOf(NAME, MATCH) + state.rules.map { ruleId(it.key) } + listOf(ADD, ORDER, LIMIT, SAVE)
    fun Modifier.rowKeys(id: String) = onPreviewKeyEvent { event ->
        val by = when (event.key) {
            Key.DirectionDown -> 1
            Key.DirectionUp -> -1
            else -> return@onPreviewKeyEvent false
        }
        val target = rowIds.indexOf(id) + by
        if (event.type != KeyEventType.KeyDown || target !in rowIds.indices) return@onPreviewKeyEvent false
        // The title is row 0 and takes no focus.
        focus(rowIds[target], row = target + 1)
        true
    }

    fun addRule(rule: SmartRule) {
        val key = viewModel.add(rule)
        focus(ruleId(key), row = FIRST_RULE_ROW + state.rules.size)
    }

    fun removeRule(draft: DraftRule) {
        val at = state.rules.indexOf(draft)
        val next = state.rules.getOrNull(at + 1) ?: state.rules.getOrNull(at - 1)
        scope.launch {
            // Move first: focus on a row that disappears would fall back to the rail.
            keeper.requesterFor(next?.let { ruleId(it.key) } ?: ADD).requestFocusOnFrame()
            viewModel.remove(draft.key)
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = AuraSpacing.screenHorizontal, end = AuraSpacing.screenHorizontal,
                top = AuraSpacing.lg, bottom = AuraSizes.bottomBarClearance
            ),
            verticalArrangement = Arrangement.spacedBy(AuraSpacing.xs)
        ) {
            item(key = "title", contentType = "title") {
                Text(
                    stringResource(if (state.isNew) R.string.smart_title_new else R.string.smart_title_edit),
                    style = MaterialTheme.typography.headlineLarge, color = TextPrimary
                )
                state.matches.let { matches ->
                    Text(
                        if (matches == null) stringResource(R.string.smart_building)
                        else pluralStringResource(R.plurals.smart_matches, matches, matches),
                        fontSize = AuraTypography.bodySmall, color = TextSecondary
                    )
                }
            }
            item(key = "name", contentType = "name") {
                AuraTextField(
                    value = state.name,
                    onValueChange = viewModel::setName,
                    placeholder = stringResource(R.string.smart_name),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    onKeyboardAction = {
                        keyboard?.hide()
                        focus(MATCH)
                    },
                    modifier = Modifier
                        .widthIn(max = AuraSizes.dialogWidth)
                        .fillMaxWidth()
                        .focusRequester(keeper.requesterFor(NAME))
                        .rowKeys(NAME)
                )
            }
            item(key = "match", contentType = "row") {
                EditorRow(stringResource(R.string.smart_match), Modifier.rowKeys(MATCH)) {
                    EditorButton(
                        stringResource(if (state.settings.matchAll) R.string.smart_match_all else R.string.smart_match_any),
                        Modifier.focusRequester(keeper.requesterFor(MATCH))
                    ) { viewModel.change(state.settings.copy(matchAll = !state.settings.matchAll)) }
                }
            }
            items(state.rules, key = { "rule:${it.key}" }, contentType = { "row" }) { draft ->
                val rule = draft.rule
                val first = Modifier.focusRequester(keeper.requesterFor(ruleId(draft.key)))
                EditorRow(fieldNames[rule.field.ordinal], Modifier.rowKeys(ruleId(draft.key))) {
                    when (rule.field) {
                        SmartField.GENRE, SmartField.ARTIST -> EditorButton(rule.text, first) {
                            chooseName(rule.field, rule.text, ruleId(draft.key)) {
                                viewModel.change(draft.key, rule.copy(text = it))
                            }
                        }
                        SmartField.YEARS -> {
                            Stepper(rule.from.toString(), first) {
                                viewModel.change(draft.key, SmartPlaylistEditorViewModel.stepFirstYear(rule, it))
                            }
                            Text("\u2013", fontSize = AuraTypography.body, color = TextSecondary)
                            Stepper(rule.to.toString()) {
                                viewModel.change(draft.key, SmartPlaylistEditorViewModel.stepLastYear(rule, it))
                            }
                        }
                        SmartField.NOT_PLAYED_FOR, SmartField.ADDED_WITHIN -> Stepper(
                            pluralStringResource(R.plurals.smart_days, rule.from, rule.from), first
                        ) { viewModel.change(draft.key, SmartPlaylistEditorViewModel.step(rule, it)) }
                        SmartField.PLAYED_AT_LEAST, SmartField.PLAYED_AT_MOST -> Stepper(
                            pluralStringResource(R.plurals.smart_times, rule.from, rule.from), first
                        ) { viewModel.change(draft.key, SmartPlaylistEditorViewModel.step(rule, it)) }
                        SmartField.FAVORITE, SmartField.NEVER_PLAYED -> Unit
                    }
                    // A rule without a value has only this button to hold its focus id.
                    val bare = rule.field == SmartField.FAVORITE || rule.field == SmartField.NEVER_PLAYED
                    EditorButton(stringResource(R.string.smart_remove), if (bare) first else Modifier) { removeRule(draft) }
                }
            }
            item(key = "add", contentType = "button") {
                val title = stringResource(R.string.smart_add_rule)
                EditorButton(title, Modifier.focusRequester(keeper.requesterFor(ADD)).rowKeys(ADD)) {
                    choice = Choice(title, fieldNames, selected = 0, invoker = ADD) { picked ->
                        val field = SmartField.entries[picked]
                        if (field == SmartField.GENRE || field == SmartField.ARTIST) {
                            chooseName(field, "", ADD) { addRule(SmartRule(field, text = it)) }
                        } else {
                            addRule(SmartPlaylistEditorViewModel.newRule(field))
                        }
                    }
                }
            }
            item(key = "order", contentType = "row") {
                val title = stringResource(R.string.smart_order)
                EditorRow(title, Modifier.rowKeys(ORDER)) {
                    EditorButton(sortNames[state.settings.sort.ordinal], Modifier.focusRequester(keeper.requesterFor(ORDER))) {
                        choice = Choice(title, sortNames, state.settings.sort.ordinal, ORDER) {
                            viewModel.change(state.settings.copy(sort = SmartSort.entries[it]))
                        }
                    }
                }
            }
            item(key = "limit", contentType = "row") {
                EditorRow(stringResource(R.string.smart_limit), Modifier.rowKeys(LIMIT)) {
                    Stepper(
                        pluralStringResource(R.plurals.smart_tracks, state.settings.limit, state.settings.limit),
                        Modifier.focusRequester(keeper.requesterFor(LIMIT))
                    ) {
                        viewModel.change(state.settings.copy(
                            limit = SmartPlaylistEditorViewModel.step(
                                SmartPlaylistEditorViewModel.LIMITS, state.settings.limit, it
                            )
                        ))
                    }
                }
            }
            item(key = "done", contentType = "button") {
                Row(
                    Modifier.padding(top = AuraSpacing.md).rowKeys(SAVE),
                    horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
                ) {
                    EditorButton(
                        stringResource(R.string.smart_save), Modifier.focusRequester(keeper.requesterFor(SAVE)), primary = true
                    ) {
                        viewModel.save()
                        onBack()
                    }
                    EditorButton(stringResource(R.string.smart_cancel), Modifier.focusRequester(keeper.requesterFor(CANCEL))) {
                        if (viewModel.dirty) confirmDiscard = true else onBack()
                    }
                }
            }
        }

        choice?.let { open ->
            // One list can follow another; each starts with its own focus and position.
            key(open) {
                ChoiceDialog(
                    title = open.title,
                    options = open.options,
                    selected = open.selected,
                    onPick = { picked ->
                        choice = null
                        open.onPick(picked)
                        // A pick may open the next list or add a row, which take focus themselves.
                        if (choice == null && open.invoker != ADD) focus(open.invoker)
                    },
                    onDismiss = {
                        choice = null
                        focus(open.invoker)
                    }
                )
            }
        }
        if (confirmDiscard) {
            ConfirmDialog(
                title = stringResource(R.string.smart_discard_title),
                message = stringResource(R.string.smart_discard_message),
                confirmLabel = stringResource(R.string.smart_discard),
                cancelLabel = stringResource(R.string.smart_keep_editing),
                onConfirm = onBack,
                onDismiss = {
                    confirmDiscard = false
                    focus(CANCEL, row = FIRST_RULE_ROW + state.rules.size + ROWS_AFTER_RULES)
                }
            )
        }
    }
}

private const val NAME = "name"
private const val MATCH = "match"
private const val ADD = "add"
private const val ORDER = "order"
private const val LIMIT = "limit"
private const val SAVE = "save"
private const val CANCEL = "cancel"
private fun ruleId(key: Int) = "rule:$key"

/** Title, name and match come first; add, order and limit stand between the rules and the last row. */
private const val FIRST_RULE_ROW = 3
private const val ROWS_AFTER_RULES = 3

private val SmartField.label: Int
    get() = when (this) {
        SmartField.GENRE -> R.string.smart_field_genre
        SmartField.ARTIST -> R.string.smart_field_artist
        SmartField.YEARS -> R.string.smart_field_years
        SmartField.FAVORITE -> R.string.smart_field_favorite
        SmartField.NEVER_PLAYED -> R.string.smart_field_never_played
        SmartField.NOT_PLAYED_FOR -> R.string.smart_field_not_played_for
        SmartField.PLAYED_AT_LEAST -> R.string.smart_field_played_at_least
        SmartField.PLAYED_AT_MOST -> R.string.smart_field_played_at_most
        SmartField.ADDED_WITHIN -> R.string.smart_field_added_within
    }

private val SmartSort.label: Int
    get() = when (this) {
        SmartSort.RANDOM -> R.string.smart_sort_random
        SmartSort.RECENTLY_ADDED -> R.string.smart_sort_recently_added
        SmartSort.MOST_PLAYED -> R.string.smart_sort_most_played
        SmartSort.LEAST_RECENTLY_PLAYED -> R.string.smart_sort_least_recently_played
        SmartSort.YEAR -> R.string.smart_sort_year
        SmartSort.TITLE -> R.string.smart_sort_title
    }

@Composable
private fun EditorRow(label: String, modifier: Modifier, controls: @Composable () -> Unit) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)
    ) {
        Text(label, Modifier.weight(1f), fontSize = AuraTypography.body, color = TextPrimary)
        controls()
    }
}

@Composable
private fun Stepper(value: String, modifier: Modifier = Modifier, onStep: (Int) -> Unit) {
    val less = stringResource(R.string.smart_less)
    val more = stringResource(R.string.smart_more)
    EditorButton("\u2212", modifier.semantics { contentDescription = "$less, $value" }, onHold = { onStep(-it) }) { onStep(-1) }
    Text(value, fontSize = AuraTypography.body, color = TextPrimary)
    EditorButton("+", Modifier.semantics { contentDescription = "$more, $value" }, onHold = onStep) { onStep(1) }
}

/** [onHold] gets the step size of every key repeat; a long hold takes bigger steps. */
@Composable
private fun EditorButton(
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    onHold: ((Int) -> Unit)? = null,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val shape = AuraShapes.control
    Box(
        modifier
            .defaultMinSize(minWidth = AuraSizes.minTarget, minHeight = AuraSizes.minTarget)
            .clip(shape)
            .background(
                when {
                    primary -> colors.primary
                    focused -> AuraColors.FocusedFill
                    else -> SurfaceHigh
                }
            )
            .border(AuraSizes.focusBorderLoud, if (focused) AuraColors.CursorRing else Color.Transparent, shape)
            .onPreviewKeyEvent { event ->
                if (onHold == null || (event.key != Key.DirectionCenter && event.key != Key.Enter)) {
                    return@onPreviewKeyEvent false
                }
                // Acting on key-down leaves nothing for the release, so a hold never steps once too often.
                if (event.type == KeyEventType.KeyDown) {
                    val repeats = event.nativeKeyEvent.repeatCount
                    if (repeats == 0) onClick() else onHold(if (repeats > FAST_AFTER_REPEATS) FAST_STEP else 1)
                }
                true
            }
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = AuraSpacing.md),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = AuraTypography.body,
            color = if (primary) colors.onPrimary else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = AuraSizes.npChipMaxWidth)
        )
    }
}

private const val FAST_AFTER_REPEATS = 20
private const val FAST_STEP = 5

/** Shown in place of the editor while the index is off: the one thing that has to happen first. */
@Composable
private fun IndexOffer(initialFocus: Boolean, onAccept: () -> Unit, onDecline: () -> Unit) {
    val acceptFocus = remember { FocusRequester() }
    InitialFocusOnPush(initialFocus, acceptFocus)
    Box(Modifier.fillMaxSize().padding(AuraSpacing.screenHorizontal), Alignment.Center) {
        Column(Modifier.widthIn(max = AuraSizes.dialogWidth)) {
            Text(stringResource(R.string.smart_offer_title), fontSize = AuraTypography.title, color = TextPrimary)
            Spacer(Modifier.height(AuraSpacing.sm))
            Text(stringResource(R.string.smart_offer_message), fontSize = AuraTypography.body, color = TextSecondary)
            Spacer(Modifier.height(AuraSpacing.lg))
            Row(horizontalArrangement = Arrangement.spacedBy(AuraSpacing.sm)) {
                EditorButton(
                    stringResource(R.string.smart_offer_accept), Modifier.focusRequester(acceptFocus),
                    primary = true, onClick = onAccept
                )
                EditorButton(stringResource(R.string.smart_offer_decline), onClick = onDecline)
            }
        }
    }
}
