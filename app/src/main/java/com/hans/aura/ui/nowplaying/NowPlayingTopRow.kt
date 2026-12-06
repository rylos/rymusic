@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.hans.aura.ui.nowplaying

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import com.hans.aura.R
import com.hans.aura.model.Track
import com.hans.aura.ui.common.ContextMenuHost
import com.hans.aura.ui.player.PlayerConnection.Companion.isAtmos
import com.hans.aura.ui.theme.AuraColors
import com.hans.aura.ui.theme.AuraShapes
import com.hans.aura.ui.theme.AuraSizes
import com.hans.aura.ui.theme.AuraSpacing
import com.hans.aura.ui.theme.AuraTypography
import com.hans.aura.ui.theme.TextPrimary
import com.hans.aura.ui.theme.TextSecondary

/**
 * Now Playing chrome above the fold: Back on the left, Atmos badge centred,
 * then Queue / Add to playlist / Lyrics(Track) on the right.
 *
 * [visible] is driven by the lyrics auto-hide. [lyricsMode] switches the
 * last button's label and insets the row itself (the lyrics branch has no
 * Column padding).
 */
@Composable
internal fun NowPlayingTopRow(
    visible: Boolean,
    lyricsMode: Boolean,
    item: Track?,
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    onFindLyrics: (() -> Unit)?,
    onToggleLyrics: () -> Unit,
    lyricsToggleFocus: FocusRequester? = null,
    findLyricsFocus: FocusRequester? = null
) {
    if (!visible) return
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                // Lyrics view has no Column padding; inset the controls row itself.
                if (lyricsMode) {
                    Modifier.padding(
                        start = AuraSpacing.npHorizontal,
                        end = AuraSpacing.npHorizontal,
                        top = AuraSpacing.xl
                    )
                } else Modifier
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        NpControlButton(label = stringResource(R.string.action_back), onClick = onBack)
        Spacer(Modifier.weight(1f))
        if (isAtmos(item)) AtmosBadge()
        Spacer(Modifier.weight(1f))
        NpControlButton(label = stringResource(R.string.np_queue), onClick = onOpenQueue)
        Spacer(Modifier.width(AuraSpacing.sm))
        NpControlButton(
            label = stringResource(R.string.menu_add_to_playlist),
            enabled = item != null,
            onClick = { item?.let { ContextMenuHost.openPicker(listOf(it)) } }
        )
        Spacer(Modifier.width(AuraSpacing.sm))
        if (onFindLyrics != null) {
            NpControlButton(
                label = stringResource(R.string.np_find_lyrics),
                modifier = findLyricsFocus?.let { Modifier.focusRequester(it) } ?: Modifier,
                onClick = onFindLyrics
            )
            Spacer(Modifier.width(AuraSpacing.sm))
        }
        NpControlButton(
            label = stringResource(if (lyricsMode) R.string.np_show_track else R.string.np_show_lyrics),
            modifier = lyricsToggleFocus?.let { Modifier.focusRequester(it) } ?: Modifier,
            onClick = onToggleLyrics
        )
        Spacer(Modifier.width(AuraSpacing.sm))
    }
    // 24dp, and it now actually renders (a Box used to swallow this spacer).
    // 32dp pushed the transport's bottom row (Radio) off-screen.
    Spacer(Modifier.height(AuraSpacing.lg))
}

@Composable
fun AtmosBadge() {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .background(colors.tertiaryContainer, AuraShapes.badge)
            .padding(horizontal = AuraSpacing.sm, vertical = AuraSpacing.xxs)
    ) {
        androidx.tv.material3.Text(
            "DD+ \u2022 ATMOS",
            color = colors.onTertiaryContainer,
            fontSize = AuraTypography.caption,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/**
 * Top-row control on Now Playing. The tv-material Button's focused state is a
 * barely-visible tint on a dark screen, so these draw the app's cursor language
 * explicitly: light grey outline + lifted fill, and the border thickens the
 * moment focus lands.
 */
@Composable
internal fun NpControlButton(
    label: String,
    enabled: Boolean = true,
    active: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val shape = AuraShapes.control
    val bg by animateColorAsState(
        when {
            !enabled -> AuraColors.GlassFillMuted
            focused -> AuraColors.FocusedFill
            else -> AuraColors.PillBackgroundRaised
        },
        label = "npControlBg"
    )
    Box(
        modifier
            .clip(shape)
            .background(bg)
            .border(
                width = if (focused) AuraSizes.focusBorderLoud else 0.dp,
                color = if (focused) AuraColors.CursorRing else Color.Transparent,
                shape = shape
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(enabled = enabled, onClickLabel = label) { onClick() }
            .padding(horizontal = AuraSpacing.md, vertical = AuraSpacing.sm)
    ) {
        androidx.tv.material3.Text(
            label,
            color = when {
                !enabled -> TextSecondary
                active -> colors.primary
                else -> TextPrimary
            },
            fontSize = AuraTypography.bodySmall,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}
