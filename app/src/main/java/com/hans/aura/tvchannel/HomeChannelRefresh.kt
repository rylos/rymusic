package com.hans.aura.tvchannel

import android.content.Context
import android.util.Log
import com.hans.aura.data.Session
import com.hans.aura.data.SourceQueries
import com.hans.aura.model.Album
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Keeps the launcher channel current in a session that does not open on Home,
 * where HomeViewModel would publish it. Same queries and cache keys as Home's
 * two album shelves: nothing is fetched or published while both are cached, and
 * a later visit to Home reuses what this loaded.
 */
internal suspend fun refreshHomeChannel(context: Context, session: Session) = withContext(Dispatchers.IO) {
    val epoch = HomeChannelPublisher.epoch
    val recentKey = "home_new:${session.userId}"
    val atmosKey = "home_atmos:${session.userId}"
    val cachedRecent = SourceQueries.cachedAlbums(recentKey)
    val cachedAtmos = SourceQueries.cachedAlbums(atmosKey)
    if (cachedRecent != null && cachedAtmos != null) return@withContext

    val recent = cachedRecent ?: albums("recently added") {
        SourceQueries.recentlyAddedAlbums(limit = 20, cacheKey = recentKey).items
    }
    val atmos = cachedAtmos ?: albums("atmos") {
        SourceQueries.homeAtmosAlbums(SourceQueries.atmosAlbumIds(), recentKey, atmosKey)
    }
    // A profile switch cancels this without clearing the channel; a sign-out changes the epoch.
    ensureActive()
    HomeChannelPublisher.publish(context, atmos + recent, session.serverUrl, epoch)
}

/** One failed query leaves the other's albums to publish. */
private suspend fun albums(name: String, query: suspend () -> List<Album>): List<Album> =
    try {
        query()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("AURA_CHANNEL", "$name unavailable: ${e.message}")
        emptyList()
    }
