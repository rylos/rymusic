package com.hans.aura.ui.player

import android.content.ComponentName
import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.ResumePoints
import com.hans.aura.data.Session
import com.hans.aura.model.Track
import com.hans.aura.playback.PlaybackService
import com.hans.aura.player.controller.PlaybackController
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
class PlayerConnectionResumeTest {
    @Test
    fun `retapping the active track in a new queue starts at the live position`() {
        val app = ApplicationProvider.getApplicationContext<AuraApp>()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        val account = Session("http://example.test", "resume-test", "test", "token", "device")
        val connection = PlayerConnection(app, app.jellyfin) { account }
        val track = Track(id = "song", name = "Song", durationMs = 180_000L)
        val livePosition = 42_000L
        ResumePoints.save(account, track.id, 35_000L)
        val engine = ExoPlayer.Builder(app).build()
        engine.setMediaItem(connection.toMediaItem(track, account.serverUrl), livePosition)
        var requestedStart: Long? = null
        val session = MediaSession.Builder(app, object : ForwardingPlayer(engine) {
            override fun getPlaybackState() = Player.STATE_READY
            override fun prepare() = Unit
            override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
                requestedStart = startPositionMs
                super.setMediaItems(mediaItems, startIndex, startPositionMs)
            }
        }).build()
        val future = MediaController.Builder(app, session.token).buildAsync()
        val looper = shadowOf(Looper.getMainLooper())
        try {
            looper.idle()
            val controller = future.get(5, TimeUnit.SECONDS)
            val playback = ReflectionHelpers.getField<PlaybackController>(connection, "playback")
            ReflectionHelpers.getField<MutableStateFlow<MediaController?>>(playback, "_controller").value = controller
            assertEquals(Player.STATE_READY, controller.playbackState)
            assertEquals(track.id, controller.currentMediaItem?.mediaId)
            assertEquals(livePosition, controller.currentPosition)

            val nextTrack = Track(id = "next", name = "Next")
            connection.playQueue(listOf(track, nextTrack), 0, resume = true)
            looper.idle()

            assertEquals(livePosition, requestedStart)
        } finally {
            connection.teardown()
            session.release()
            engine.release()
        }
    }
}
