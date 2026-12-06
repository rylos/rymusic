@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.hans.aura.ui.smart

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.hans.aura.R
import com.hans.aura.data.LibraryIndex
import com.hans.aura.ui.common.FocusKeeper
import com.hans.aura.ui.common.requestFocusOnFrame
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.AuraTypography
import com.hans.aura.ui.theme.Surface
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/** Lists longer than this get the letter jump: an artist list can hold thousands of names. */
private const val JUMP_FROM = 30

/**
 * One-of-many picker. Focus opens on [selected] and stays inside; BACK dismisses.
 * In a long alphabetical list LEFT and RIGHT jump to the previous and next letter.
 */
@Composable
internal fun ChoiceDialog(
    title: String,
    options: List<String>,
    selected: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    BackHandler { onDismiss() }
    val scope = rememberCoroutineScope()
    val start = selected.coerceIn(0, maxOf(0, options.lastIndex))
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, start - 2))
    val keeper = remember { FocusKeeper() }
    val emptyFocus = remember { FocusRequester() }
    var focusedIndex by remember { mutableStateOf(start) }
    val jumps = options.size > JUMP_FROM
    LaunchedEffect(Unit) {
        (if (options.isEmpty()) emptyFocus else keeper.requesterFor("$start")).requestFocusOnFrame()
    }

    fun jump(forward: Boolean) {
        val target = letterJump(options, focusedIndex, forward)
        // Set at once, so a held key moves on before focus has caught up.
        focusedIndex = target
        scope.launch {
            listState.scrollToItem(maxOf(0, target - 2))
            keeper.requesterFor("$target").requestFocusOnFrame()
        }
    }

    Box(Modifier.fillMaxSize().background(AuraColors.DialogScrim), Alignment.Center) {
        Column(
            Modifier
                .width(AuraSizes.contextMenuWidth)
                .padding(vertical = AuraSpacing.xl)
                .clip(AuraShapes.dialog)
                .background(Surface)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup()
                .onPreviewKeyEvent { event ->
                    val forward = event.key == Key.DirectionRight
                    if (!jumps || (!forward && event.key != Key.DirectionLeft)) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) jump(forward)
                    true
                }
                .padding(AuraSpacing.lg)
        ) {
            Text(title, fontSize = AuraTypography.title, color = TextPrimary)
            if (jumps) {
                Text(stringResource(R.string.smart_choice_jump), fontSize = AuraTypography.label, color = TextSecondary)
            }
            Spacer(Modifier.height(AuraSpacing.md))
            if (options.isEmpty()) {
                Text(stringResource(R.string.smart_choice_empty), fontSize = AuraTypography.body, color = TextSecondary)
                Spacer(Modifier.height(AuraSpacing.md))
                ChoiceRow(stringResource(R.string.smart_cancel), false, Modifier.focusRequester(emptyFocus), {}, onDismiss)
                return@Column
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f, fill = false)) {
                itemsIndexed(options, key = { i, _ -> i }, contentType = { _, _ -> "choice" }) { i, option ->
                    ChoiceRow(
                        option, i == selected, Modifier.focusRequester(keeper.requesterFor("$i")),
                        onFocused = { focusedIndex = i }
                    ) { onPick(i) }
                }
            }
        }
    }
}

/** First entry of the next letter, or of this letter and then the previous one going back. */
internal fun letterJump(options: List<String>, from: Int, forward: Boolean): Int {
    fun letter(i: Int) = LibraryIndex.cleanValue(options[i]).firstOrNull()
    if (forward) return (from..options.lastIndex).firstOrNull { letter(it) != letter(from) } ?: from
    var target = maxOf(0, from - 1)
    while (target > 0 && letter(target - 1) == letter(target)) target--
    return target
}

@Composable
private fun ChoiceRow(
    label: String,
    selected: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = AuraShapes.control
    Box(
        modifier
            .fillMaxWidth()
            .height(AuraSizes.minTarget)
            .clip(shape)
            .background(if (focused) AuraColors.FocusedFill else Color.Transparent)
            .border(AuraSizes.focusBorder, if (focused) AuraColors.CursorRing else Color.Transparent, shape)
            .semantics { this.selected = selected }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .clickable(onClick = onClick)
            .padding(horizontal = AuraSpacing.md),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            label,
            fontSize = AuraTypography.body,
            color = if (selected) MaterialTheme.colorScheme.primary else TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
