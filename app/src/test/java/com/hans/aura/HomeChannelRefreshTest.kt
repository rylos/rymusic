package com.hans.aura

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.hans.aura.data.ItemsResponse
import com.hans.aura.data.JellyfinItem
import com.hans.aura.data.LibraryCache
import com.hans.aura.data.LibraryFilter
import com.hans.aura.data.MusicSource
import com.hans.aura.data.MusicSources
import com.hans.aura.data.Prefs
import com.hans.aura.data.Session
import com.hans.aura.playback.PlaybackService
import com.hans.aura.tvchannel.refreshHomeChannel
import com.hans.aura.ui.AppRoot
import com.hans.aura.ui.theme.AuraTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.atomic.AtomicInteger

/** The launcher channel must stay current when the app does not open on Home. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [HomeChannelPublisherTest.BrowsableRequests::class])
class HomeChannelRefreshTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<AuraApp>()
    private val session = Session("http://example.test", "user", "Test", "token", "device")
    private val provider = HomeChannelPublisherTest.PreviewProvider()
    private val albumQueries = AtomicInteger()
    private var atmosFails = false

    @Before
    fun setUp() {
        Prefs.init(app)
        Prefs.file()!!.edit().clear().commit()
        Prefs.tvChannelId = 7L
        LibraryCache.clear()
        ShadowContentResolver.registerProviderInternal("android.media.tv", provider)
        HomeChannelPublisherTest.BrowsableRequests.onRequest = {}
        val source = MusicSources.current!!
        MusicSources.install(object : MusicSource by source {
            override val hasPlayHistory = false
            override suspend fun atmosAlbumIds(): Set<String> =
                if (atmosFails) error("scan failed") else setOf("atmos")
            override suspend fun browse(query: LibraryFilter.ItemsQuery, cachePrefix: String?): ItemsResponse {
                if (query.includeItemTypes != "MusicAlbum") return ItemsResponse()
                albumQueries.incrementAndGet()
                val items = listOf("new", "atmos").map { JellyfinItem(id = it, name = it, type = "MusicAlbum") }
                return ItemsResponse(items = items)
            }
        })
    }

    @After
    fun tearDown() {
        app.jellyfin.auth.clear()
        MusicSources.reset()
        LibraryCache.clear()
        Prefs.file()!!.edit().clear().commit()
    }

    private fun published() = provider.inserted.map { it.getAsString("internal_provider_id") }

    @Test
    fun launchOnAnotherScreenPublishesTheChannel() {
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        app.jellyfin.auth.installSession(session)
        Prefs.startScreen = "playlists"
        compose.setContent { AuraTheme { AppRoot() } }
        compose.waitUntil(5_000) { published().size == 2 }
        assertEquals(listOf("atmos", "new"), published())
    }

    @Test
    fun cachedAlbumsAreNeitherFetchedNorPublishedAgain() = runBlocking {
        refreshHomeChannel(app, session)
        val queries = albumQueries.get()
        refreshHomeChannel(app, session)
        assertEquals(queries, albumQueries.get())
        assertEquals(listOf("atmos", "new"), published())
    }

    @Test
    fun failedAtmosScanStillPublishesRecentAlbums() = runBlocking {
        atmosFails = true
        refreshHomeChannel(app, session)
        assertEquals(listOf("new", "atmos"), published())
    }
}
