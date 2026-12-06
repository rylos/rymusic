@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.hans.aura.ui.common

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.hans.aura.R
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.AuraTypography
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary
import kotlinx.coroutines.launch

@Composable
internal fun BioPreview(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = AuraShapes.control
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier
            .padding(top = AuraSpacing.sm)
            .fillMaxWidth()
            .clip(shape)
            .then(
                if (focused) Modifier
                    .background(AuraColors.FocusedFillSubtle)
                    .border(AuraSizes.focusBorder, AuraColors.CursorRing, shape)
                else Modifier
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = AuraSpacing.xs, vertical = AuraSpacing.xxs)
    ) {
        Text(
            text,
            fontSize = AuraTypography.label,
            color = if (focused) TextPrimary else colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Text(
            stringResource(R.string.bio_more),
            fontSize = AuraTypography.label,
            color = if (focused) TextPrimary else colors.primary,
            modifier = Modifier.padding(start = AuraSpacing.xxs)
        )
    }
}

/**
 * Scrollable full-text popup for long artist/album bios.
 *
 * TV focus is TRAPPED inside the panel, the D-pad scrolls the text directly
 * (focus starts on the text), and BACK closes. No Close button — BACK is the
 * dismiss path on TV.
 */
@Composable
fun BioDialog(title: String, subtitle: String?, text: String, onDismiss: () -> Unit) {
    BackHandler { onDismiss() }
    val textFocus = remember { FocusRequester() }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        textFocus.requestFocusOnFrame()
    }

    fun onTextKey(event: KeyEvent): Boolean {
        if (event.type != androidx.compose.ui.input.key.KeyEventType.KeyUp) return false
        val atTop = scroll.value <= 0f
        val atBottom = scroll.value >= scroll.maxValue
        return when (event.key) {
            Key.DirectionDown -> if (atBottom) false else {
                scope.launch { scroll.scrollBy(150f) }
                true
            }
            Key.DirectionUp -> if (atTop) false else {
                scope.launch { scroll.scrollBy(-150f) }
                true
            }
            else -> false
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(AuraColors.Scrim)
    ) {
        Column(
            Modifier
                .align(Alignment.Center)
                .widthIn(max = AuraSizes.bioWidth)
                .fillMaxHeight(0.85f)
                .clip(AuraShapes.dialog)
                .background(com.hans.aura.ui.theme.Surface)
                // Trap focus: the screen behind the dialog must never receive it.
                .focusProperties { onExit = { cancelFocusChange() } }
                .padding(AuraSpacing.xl)
        ) {
            androidx.tv.material3.Text(title, style = MaterialTheme.typography.headlineMedium, color = TextPrimary)
            subtitle?.let {
                androidx.tv.material3.Text(it, fontSize = AuraTypography.bodySmall, color = TextSecondary)
            }
            Spacer(Modifier.height(AuraSpacing.md))
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(scroll)
                    .focusRequester(textFocus)
                    .focusable()
                    .focusProperties {
                        up = FocusRequester.Cancel
                        down = FocusRequester.Cancel
                    }
                    .onKeyEvent(::onTextKey)
            ) {
                androidx.tv.material3.Text(
                    text,
                    fontSize = AuraTypography.bodySmall,
                    color = TextPrimary,
                    lineHeight = AuraTypography.lineHeight
                )
            }
        }
    }
}
