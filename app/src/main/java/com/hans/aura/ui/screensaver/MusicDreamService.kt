package com.hans.aura.ui.screensaver

import android.service.dreams.DreamService
import android.view.KeyEvent
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.hans.aura.AuraApp
import com.hans.aura.ui.theme.AuraTheme
import com.hans.aura.util.AuraLog
import com.hans.aura.util.AuraTag

/**
 * Aura as the system screensaver, for whoever selects it in the TV's settings.
 *
 * It only looks at the player the app already has (`AppContainer.player`). It never
 * opens a connection of its own, because connecting is what starts the playback
 * service, and a second connection would also continue an ended queue twice.
 */
class MusicDreamService : DreamService() {

    private var owner: DreamOwner? = null

    // Runs again with a new window when a display mode change relaunches the dream.
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isFullscreen = true
        val app = application as AuraApp
        val owner = DreamOwner().also { this.owner = it }
        window.decorView.apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
        }
        setContentView(
            ComposeView(this).apply { setContent { AuraTheme { ScreensaverScreen(app) } } }
        )
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        owner?.moveTo(Lifecycle.State.RESUMED)
        AuraLog.i(AuraTag.DREAM, "dream=on")
    }

    override fun onDreamingStopped() {
        owner?.moveTo(Lifecycle.State.CREATED)
        AuraLog.i(AuraTag.DREAM, "dream=off")
        super.onDreamingStopped()
    }

    override fun onDetachedFromWindow() {
        destroyOwner()
        super.onDetachedFromWindow()
    }

    override fun onDestroy() {
        destroyOwner()
        super.onDestroy()
    }

    private fun destroyOwner() {
        owner?.destroy()
        owner = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = when {
        isPlaybackKey(event.keyCode) -> false
        // Not interactive, so the platform wakes up on any key it is given. A key
        // released here was pressed elsewhere, for example on "Start now".
        event.action == KeyEvent.ACTION_DOWN -> super.dispatchKeyEvent(event)
        else -> true
    }
}

/** What a ComposeView finds in an Activity and a dream window does not have. */
private class DreamOwner : SavedStateRegistryOwner, ViewModelStoreOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = savedState.savedStateRegistry
    override val viewModelStore = ViewModelStore()

    init {
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    fun moveTo(state: Lifecycle.State) {
        registry.currentState = state
    }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }
}
