package com.hans.aura.tvchannel

import android.content.ContentUris
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.tv.TvContract
import android.net.Uri
import android.util.Log
import com.hans.aura.R
import com.hans.aura.data.AuthStore
import com.hans.aura.model.Album
import com.hans.aura.data.Prefs
import java.util.concurrent.atomic.AtomicInteger

/**
 * Publishes an Android TV Home Screen preview channel ("Aura — Recent & Atmos")
 * via the platform TvContract ContentProvider URI contract.
 * Wrapped in runCatching so non-TV devices / Robolectric tests fail silently.
 */
object HomeChannelPublisher {
    private const val TAG = "AURA_CHANNEL"
    private val CHANNEL_URI = Uri.parse("content://android.media.tv/channel")
    private val PROGRAM_URI = Uri.parse("content://android.media.tv/preview_program")

    private val lock = Any()
    private val clears = AtomicInteger()

    /** Changes on every [clear]. Read it before loading what [publish] will show. */
    val epoch: Int get() = clears.get()

    /**
     * Publishes nothing once the channel was cleared after [epoch] was read, and
     * a publish already under way stops and is cleared with the rest: a signed-out
     * profile's albums must not stay on the launcher.
     */
    fun publish(context: Context, items: List<Album>, serverUrl: String, epoch: Int = this.epoch): Unit = synchronized(lock) {
        if (items.isEmpty() || serverUrl.isBlank() || epoch != this.epoch) return
        runCatching {
            val resolver = context.applicationContext.contentResolver
            val channelId = ensureChannel(context, resolver)
            if (channelId <= 0L) return

            deletePrograms(resolver, channelId)
            val distinct = items.distinctBy { it.id }.take(12)
            distinct.forEachIndexed { idx, item ->
                if (epoch != this.epoch) return
                val values = buildProgramValues(channelId, item, serverUrl, weight = distinct.size - idx)
                checkNotNull(resolver.insert(PROGRAM_URI, values))
            }
            Log.i(TAG, "published ${distinct.size} programs to channelId=$channelId")
            if (Prefs.tvBrowsableRequestedId != channelId) {
                Prefs.tvBrowsableRequestedId = channelId
                runCatching {
                    TvContract.requestChannelBrowsable(context.applicationContext, channelId)
                    Log.i(TAG, "requested browsability for channelId=$channelId")
                }.onFailure { e ->
                    Log.w(TAG, "channel browsability request failed for channelId=$channelId: ${e.message}")
                }
            }
        }.onFailure { e ->
            Log.d(TAG, "channel publish skipped: ${e.message}")
        }
    }

    fun clear(context: Context) {
        // Before taking the lock, so a running publish stops at its next program.
        clears.incrementAndGet()
        synchronized(lock) {
            runCatching {
                val channelId = Prefs.tvChannelId
                if (channelId > 0L) {
                    deletePrograms(context.applicationContext.contentResolver, channelId)
                    Log.i(TAG, "cleared programs for channelId=$channelId")
                }
            }
        }
    }

    private fun deletePrograms(resolver: ContentResolver, channelId: Long) {
        val uri = TvContract.buildPreviewProgramsUriForChannel(channelId)
        checkNotNull(resolver.query(uri, arrayOf("_id"), null, null, null)).use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow("_id")
            while (cursor.moveToNext()) {
                resolver.delete(TvContract.buildPreviewProgramUri(cursor.getLong(idColumn)), null, null)
            }
        }
    }

    private fun ensureChannel(context: Context, resolver: android.content.ContentResolver): Long {
        val existing = Prefs.tvChannelId
        val name = context.getString(R.string.channel_name)
        if (existing > 0L) {
            // The launcher stores the name: rewrite it so it follows the system language.
            runCatching {
                resolver.update(
                    TvContract.buildChannelUri(existing),
                    ContentValues().apply { put("display_name", name) },
                    null,
                    null
                )
            }.onFailure { Log.d(TAG, "channel rename skipped: ${it.message}") }
            return existing
        }
        val values = ContentValues().apply {
            put("type", "TYPE_PREVIEW")
            put("display_name", name)
            put("app_link_intent_uri", "aura://item/Home/home")
            put("internal_provider_id", "aura_recent_atmos")
            put("package_name", context.packageName)
        }
        val inserted = resolver.insert(CHANNEL_URI, values) ?: return -1L
        val id = runCatching { ContentUris.parseId(inserted) }.getOrDefault(-1L)
        if (id > 0L) {
            Prefs.tvChannelId = id
        }
        return id
    }

    internal fun buildProgramValues(
        channelId: Long,
        item: Album,
        serverUrl: String,
        weight: Int
    ): ContentValues = ContentValues().apply {
        put("channel_id", channelId)
        put("type", 0) // TYPE_ALBUM
        put("title", item.name)
        val author = item.albumArtist ?: item.artistNames
        if (author.isNotBlank()) put("short_description", author)
        val artwork = item.artwork
        if (artwork?.tag != null) {
            AuthStore.imageUrl(serverUrl, artwork.itemId, artwork.tag, maxWidth = 480)?.let {
                put("poster_art_uri", it)
            }
        }
        put("intent_uri", "aura://item/MusicAlbum/${item.id}")
        put("internal_provider_id", item.id)
        put("weight", weight)
    }
}
