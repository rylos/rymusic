package com.hans.aura.ui.screensaver

import android.content.ComponentName
import com.hans.aura.AuraApp
import com.hans.aura.data.Prefs
import com.hans.aura.data.ScreensaverContent
import com.hans.aura.data.Session
import com.hans.aura.data.VisualizerStyle
import com.hans.aura.model.Track
import com.hans.aura.playback.PlaybackService
import com.hans.aura.ui.player.PlayerConnection
import kotlinx.coroutines.flow.MutableStateFlow
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

/** A signed-in app whose connection reports [track], without a playback service. */
internal fun AuraApp.connectPlayer(track: Track?, playing: Boolean): PlayerConnection {
    Prefs.init(this)
    Prefs.screensaverContent = ScreensaverContent.COVER
    Prefs.screensaverInApp = false
    Prefs.visualizerStyle = VisualizerStyle.OFF
    jellyfin.auth.installSession(Session("http://example.test", "user", "test", "token", "device"))
    shadowOf(this).declareComponentUnbindable(ComponentName(this, PlaybackService::class.java))
    val player = PlayerConnection(this, jellyfin) { jellyfin.auth.session }
    player.setTrack(track)
    player.setPlaying(playing)
    container.player.value = player
    return player
}

internal fun PlayerConnection.setPlaying(playing: Boolean) {
    ReflectionHelpers.getField<MutableStateFlow<Boolean>>(this, "_isPlaying").value = playing
}

internal fun PlayerConnection.setTrack(track: Track?) {
    ReflectionHelpers.getField<MutableStateFlow<Track?>>(this, "_currentItem").value = track
}
