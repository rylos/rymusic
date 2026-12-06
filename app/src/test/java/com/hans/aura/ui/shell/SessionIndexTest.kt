package com.hans.aura.ui.shell

import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.data.IndexScope
import com.hans.aura.data.Session
import com.hans.aura.playback.PlaybackService
import com.hans.aura.ui.player.PlayerConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The library index is session data: both ways out of a session must drop it. */
@RunWith(RobolectricTestRunner::class)
class SessionIndexTest {
    private lateinit var app: AuraApp
    private lateinit var player: PlayerConnection
    private val session = Session("http://localhost:1", "anna", "Anna", "token", "device")

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.jellyfin.auth.installSession(session)
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        player = PlayerConnection(app, app.jellyfin) { session }
    }

    @After
    fun tearDown() = app.jellyfin.auth.clear()

    private val dao get() = app.container.cacheDatabase.libraryIndexDao()

    private fun indexIsDroppedBy(leave: () -> Unit) = runBlocking {
        withContext(Dispatchers.IO) { dao.insertScope(IndexScope(key = "old", ready = true)) }
        leave()
        withTimeout(5_000) { while (withContext(Dispatchers.IO) { dao.scope("old") } != null) delay(10) }
    }

    @Test
    fun `signing out drops the index`() =
        indexIsDroppedBy { endSession(app, player, "sign out", forgetServer = true) {} }

    @Test
    fun `switching profile drops the index`() =
        indexIsDroppedBy { switchSession(app, player, session.copy(userId = "bert")) {} }
}
