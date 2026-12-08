package com.hans.aura.ui.screensaver

import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.rememberLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hans.aura.AuraApp
import com.hans.aura.data.Prefs
import com.hans.aura.data.ScreensaverContent
import com.hans.aura.remote.MirrorServer
import com.hans.aura.ui.player.PlayerConnection
import com.hans.aura.ui.theme.AuraMotion
import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/**
 * The screensaver inside Aura (Settings > Screensaver, off by default).
 *
 * While music plays Aura keeps the screen awake, so the system never starts a
 * screensaver over it. This shows the same picture over the app instead. It takes
 * no focus: keys are stopped in `MainActivity.dispatchKeyEvent`, so whatever had
 * the focus underneath still has it afterwards.
 */
@Stable
class IdleScreensaver {
    internal val visibility = MutableTransitionState(false)

    val showing: Boolean get() = visibility.targetState

    /** True once nothing of the app shows through any more. */
    internal val covering: Boolean
        get() = visibility.targetState && visibility.currentState && visibility.isIdle

    /** Now Playing has the words of the current track up: somebody may be reading them. */
    var lyricsOnScreen by mutableStateOf(false)

    private var inputs by mutableIntStateOf(0)
    private var dismissKey = KeyEvent.KEYCODE_UNKNOWN

    /**
     * Sees every key before the app does. Null: not ours, carry on. Otherwise the
     * result of `dispatchKeyEvent`: true swallows the key, and false hands it to the
     * platform past the hidden screen, which might use a media key for itself.
     */
    fun onKey(event: KeyEvent): Boolean? {
        val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        return when {
            showing && isPlaybackKey(event.keyCode) -> false
            showing && pressed -> {
                dismissKey = event.keyCode
                dismiss()
                true
            }
            showing -> true
            // The rest of the press that closed it must not act on the app either.
            event.keyCode == dismissKey && !pressed -> {
                if (event.action == KeyEvent.ACTION_UP) dismissKey = KeyEvent.KEYCODE_UNKNOWN
                true
            }
            else -> {
                dismissKey = KeyEvent.KEYCODE_UNKNOWN
                inputs++
                null
            }
        }
    }

    internal fun dismiss() {
        inputs++
        show(false)
    }

    /**
     * Shows the screensaver after [IDLE_MS] without a key, as soon as music plays.
     * Navigation from a paired remote counts as use, and a pairing request needs
     * the screen. Lyrics stay uncovered, also when a track that has them starts
     * underneath, unless the screensaver shows lyrics itself. Hides it again when cancelled.
     */
    internal suspend fun watch(isPlaying: Flow<Boolean>, destination: () -> Any?) {
        try {
            combine(snapshotFlow { inputs to destination() }, MirrorServer.pairing, ::Pair)
                .collectLatest { (_, pairing) ->
                    show(false)
                    if (!Prefs.screensaverInApp || pairing != null) return@collectLatest
                    delay(IDLE_MS)
                    var wait = 0L
                    snapshotFlow { lyricsOnScreen }.collectLatest { lyrics ->
                        if (lyrics && Prefs.screensaverContent != ScreensaverContent.LYRICS) {
                            show(false)
                            wait = LYRICS_GAP_MS
                        } else {
                            delay(wait)
                            isPlaying.first { it }
                            show(true)
                        }
                    }
                }
        } finally {
            show(false)
        }
    }

    private fun show(value: Boolean) {
        if (visibility.targetState == value) return
        visibility.targetState = value
        AuraLog.i(AuraTag.DREAM, "in-app=${if (value) "on" else "off"}")
    }

    internal companion object {
        const val IDLE_MS = 5 * 60_000L

        /** The next track's lyrics may take this long to load, online lookup included. */
        const val LYRICS_GAP_MS = 20_000L
    }
}

/** The screensaver over the current screen, for screens that must tell it something. */
internal val LocalIdleScreensaver = staticCompositionLocalOf<IdleScreensaver?> { null }

/** Draws [state] over the app and runs its timer while the app is in front. */
@Composable
internal fun IdleScreensaverHost(
    app: AuraApp,
    player: PlayerConnection,
    state: IdleScreensaver,
    destination: () -> Any?
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state, player, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { state.watch(player.isPlaying, destination) }
    }
    AnimatedVisibility(
        visibleState = state.visibility,
        enter = fadeIn(AuraMotion.scheme.slowEffectsSpec()),
        exit = fadeOut(AuraMotion.scheme.fastEffectsSpec())
    ) {
        ScreensaverScreen(
            app,
            Modifier.pointerInput(state) { detectTapGestures { state.dismiss() } }
        )
    }
}

/**
 * The app underneath. While it is covered it is not drawn, and its lifecycle stops,
 * so Now Playing does not animate a second visualizer that nobody sees. Composition
 * and focus stay as they are.
 */
@Composable
internal fun BehindScreensaver(state: IdleScreensaver, content: @Composable BoxScope.() -> Unit) {
    val owner = rememberLifecycleOwner(
        maxLifecycle = if (state.covering) Lifecycle.State.CREATED else Lifecycle.State.RESUMED
    )
    CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalIdleScreensaver provides state) {
        Box(
            Modifier.fillMaxSize().drawWithContent { if (!state.covering) drawContent() },
            content = content
        )
    }
}
