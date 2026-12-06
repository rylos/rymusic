package com.hans.aura.playback

import android.content.ComponentName
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.PlaybackProgressInfo
import com.hans.aura.data.PlaybackStartInfo
import com.hans.aura.data.Prefs
import com.hans.aura.data.Session
import com.hans.aura.model.Track
import com.hans.aura.model.VolumeNormalization
import com.hans.aura.player.controller.AutoplayPolicy
import com.hans.aura.player.controller.PlaybackController
import com.hans.aura.ui.player.PlayerConnection
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Every way a queue can be filled must hand the server's loudness data to the player. */
@RunWith(RobolectricTestRunner::class)
class QueueLoudnessTest {
    private val app = ApplicationProvider.getApplicationContext<AuraApp>()
    private val server = MockWebServer()
    private lateinit var account: Session
    @Volatile private var capabilities: String? = null

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path.endsWith("/InstantMix") ->
                        MockResponse().setBody("""{"Items":[${json("mix")}],"TotalRecordCount":1}""")
                    path.endsWith("/cast") -> MockResponse().setBody(json("cast"))
                    path == "/socket" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                    path == "/Sessions/Capabilities/Full" -> {
                        capabilities = request.body.readUtf8()
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        account = Session(server.url("/").toString().trimEnd('/'), "user", "test", "token", "device")
        app.jellyfin.auth.save(account)
    }

    @After
    fun tearDown() {
        app.jellyfin.auth.clear()
        server.shutdown()
    }

    private fun json(id: String) =
        """{"Id":"$id","Name":"$id","Type":"Audio","NormalizationGain":-6.0,"AlbumNormalizationGain":-9.0}"""

    private fun track(id: String) = Track(id = id, name = id, trackGainDb = -6f, albumGainDb = -9f)

    private fun assertQueue(player: Player, vararg ids: String) {
        val items = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        assertEquals(ids.toList(), items.map(MediaItem::mediaId))
        items.forEach {
            assertEquals(it.mediaId, linearGain(-6f), it.normalizationGain(VolumeNormalization.TRACK))
            assertEquals(it.mediaId, linearGain(-9f), it.normalizationGain(VolumeNormalization.ALBUM))
        }
    }

    private fun awaitMain(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out: $what", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
    }

    /** The UI's own commands, across the MediaController boundary into the session's player. */
    private fun withConnection(test: (PlayerConnection, MediaController, ExoPlayer) -> Unit) {
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        val connection = PlayerConnection(app, app.jellyfin) { account }
        val engine = ExoPlayer.Builder(app).build()
        val session = MediaSession.Builder(app, engine).build()
        val future = MediaController.Builder(app, session.token).buildAsync()
        try {
            awaitMain("controller") { future.isDone }
            val controller = future.get(1, TimeUnit.SECONDS)
            val playback = ReflectionHelpers.getField<PlaybackController>(connection, "playback")
            ReflectionHelpers.getField<MutableStateFlow<MediaController?>>(playback, "_controller")
                .value = controller
            test(connection, controller, engine)
        } finally {
            connection.teardown()
            session.release()
            engine.release()
        }
    }

    @Test
    fun `play, play next, add to queue and smart order`() = withConnection { connection, _, engine ->
        connection.playQueue(listOf(track("a"), track("b"), track("c")), 0, resume = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertQueue(engine, "a", "b", "c")

        connection.playNext(listOf(track("next")))
        connection.addToQueue(listOf(track("last")))
        shadowOf(Looper.getMainLooper()).idle()
        assertQueue(engine, "a", "next", "b", "c", "last")

        connection.applySmartOrder()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(5, engine.mediaItemCount)
        connection.restoreNormalOrder()
        shadowOf(Looper.getMainLooper()).idle()
        assertQueue(engine, "a", "next", "b", "c", "last")
    }

    @Test
    fun `resuming a track part-way`() = withConnection { connection, _, engine ->
        connection.playQueue(
            listOf(track("a").copy(durationMs = 180_000L, resumePositionMs = 60_000L)), 0, resume = true
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(60_000L, engine.currentPosition)
        assertQueue(engine, "a")
    }

    @Test
    fun `autoplay instant mix`() = withConnection { connection, controller, engine ->
        connection.playQueue(listOf(track("seed")), 0, resume = false)
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.getField<AutoplayPolicy>(connection, "autoplay").maybeContinue(controller)
        awaitMain("instant mix") { engine.mediaItemCount == 2 }
        assertQueue(engine, "seed", "mix")
    }

    @Test
    fun `the server still sees a fixed volume when normalization is on`() {
        Prefs.volumeNormalization = VolumeNormalization.TRACK
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            awaitMain("capabilities") { capabilities != null }
            assertTrue("$capabilities", "\"Play\"" in capabilities!! && "Volume" !in capabilities!!)
        } finally {
            service.destroy()
            Prefs.volumeNormalization = VolumeNormalization.OFF
        }
        assertEquals(100, PlaybackStartInfo("a", "s", mediaSourceId = "a").volumeLevel)
        assertEquals(100, PlaybackProgressInfo("a", "s", isPaused = false, positionTicks = 0, mediaSourceId = "a").volumeLevel)
    }

    @Test
    fun `Play On from another Jellyfin client`() {
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val player = ReflectionHelpers.getField<MediaSession>(service.get(), "mediaSession").player
            assertEquals(1f, player.volume)
            val remote = ReflectionHelpers.getField<PlaybackRemote>(service.get(), "remote")
            for ((index, command) in listOf("PlayNow", "PlayNext", "PlayLast").withIndex()) {
                ReflectionHelpers.callInstanceMethod<Unit>(
                    remote, "handle",
                    ClassParameter.from(
                        String::class.java,
                        """{"MessageType":"Play","Data":{"ItemIds":["cast"],"PlayCommand":"$command"}}"""
                    )
                )
                awaitMain(command) { player.mediaItemCount == index + 1 }
            }
            assertQueue(player, "cast", "cast", "cast")
            assertEquals(1f, player.volume)
        } finally {
            service.destroy()
        }
    }
}
