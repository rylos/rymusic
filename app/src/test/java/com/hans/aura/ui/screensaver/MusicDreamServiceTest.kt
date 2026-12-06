package com.hans.aura.ui.screensaver

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.service.dreams.DreamService
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.Fixtures
import com.hans.aura.data.Prefs
import com.hans.aura.data.ScreensaverContent
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Drives the dream through the callbacks the platform makes, in its order. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class MusicDreamServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<AuraApp>()
    private val controller = Robolectric.buildService(MusicDreamService::class.java)
    private val dream: MusicDreamService get() = controller.get()

    @After
    fun disconnect() {
        app.container.player.value?.teardown()
        app.container.player.value = null
    }

    @Test
    fun onlyTheSystemCanBindIt() {
        val found = app.packageManager.queryIntentServices(
            Intent(DreamService.SERVICE_INTERFACE).setPackage(app.packageName), 0
        ).single().serviceInfo
        assertEquals(ComponentName(app, MusicDreamService::class.java), ComponentName(found.packageName, found.name))
        assertEquals("android.permission.BIND_DREAM_SERVICE", found.permission)
    }

    @Test
    fun itRunsWhileDreamingAndLeavesNothingBehind() {
        app.connectPlayer(Fixtures.domainTrack("Song"), playing = true)
        Prefs.screensaverContent = ScreensaverContent.VISUALIZER
        val activity = attach()
        val decor = activity.window.decorView
        val lifecycle = decor.findViewTreeLifecycleOwner()!!.lifecycle
        val model = ViewModelProvider(
            decor.findViewTreeViewModelStoreOwner()!!, ViewModelProvider.NewInstanceFactory()
        )[ClearedModel::class.java]
        assertEquals(Lifecycle.State.CREATED, lifecycle.currentState)

        dream.onDreamingStarted()
        idle()
        assertEquals(Lifecycle.State.RESUMED, lifecycle.currentState)
        assertTrue("composed and listening", app.container.audioTap.active)

        dream.onDreamingStopped()
        idle()
        assertFalse("tap closed", app.container.audioTap.active)

        dream.onDetachedFromWindow()
        controller.destroy()
        idle()
        assertEquals(Lifecycle.State.DESTROYED, lifecycle.currentState)
        assertTrue(model.cleared)
        assertTrue("the music goes on", app.container.player.value!!.isPlaying.value)
    }

    @Test
    fun aWindowThatVanishesWithoutAStopIsCleanedUpToo() {
        app.connectPlayer(Fixtures.domainTrack("Song"), playing = true)
        Prefs.screensaverContent = ScreensaverContent.VISUALIZER
        val first = attach()
        dream.onDreamingStarted()
        idle()
        val old = first.window.decorView.findViewTreeLifecycleOwner()!!.lifecycle
        dream.onDetachedFromWindow()
        idle()
        assertEquals(Lifecycle.State.DESTROYED, old.currentState)
        assertFalse(app.container.audioTap.active)

        // A display mode change: the platform makes a new window for the same service.
        val second = attach()
        dream.onDreamingStarted()
        idle()
        val new = second.window.decorView.findViewTreeLifecycleOwner()!!.lifecycle
        assertNotSame(old, new)
        assertEquals(Lifecycle.State.RESUMED, new.currentState)
        assertTrue(app.container.audioTap.active)
        dream.onDetachedFromWindow()
    }

    @Test
    fun mediaKeysStayWithThePlatformAndOthersWakeUp() {
        val activity = attach()
        dream.onDreamingStarted()
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_VOLUME_DOWN)) {
            assertFalse(dream.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            assertFalse(dream.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
        }
        assertTrue(dream.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertFalse("a key pressed before the dream", activity.isFinishing)
        assertTrue(dream.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(activity.isFinishing)
    }

    /** What DreamService does when its own DreamActivity reports in. */
    private fun attach(): Activity {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        ReflectionHelpers.setField(DreamService::class.java, dream, "mWindow", activity.window)
        ReflectionHelpers.setField(DreamService::class.java, dream, "mActivity", activity)
        ReflectionHelpers.setField(
            DreamService::class.java, dream, "mDreamManager",
            ReflectionHelpers.createNullProxy(Class.forName("android.service.dreams.IDreamManager"))
        )
        dream.onAttachedToWindow()
        val content = activity.window.decorView.findViewById<ViewGroup>(Window.ID_ANDROID_CONTENT)
        assertTrue(content.getChildAt(0) is ComposeView)
        return activity
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

    class ClearedModel : ViewModel() {
        var cleared = false
        override fun onCleared() {
            cleared = true
        }
    }
}
