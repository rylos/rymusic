package com.hans.aura.remote

import com.hans.aura.data.LibraryIndex
import com.hans.aura.data.Prefs
import com.hans.aura.data.SmartPlaylists
import com.hans.aura.data.toTracks
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Smart playlists for a paired remote. Jellyfin does not know them, so the mirror link is
 * the only place to read them; their tracks are ordinary Jellyfin items the remote can
 * play the way it plays any other list.
 */
class SmartPlaylistFeed(private val store: SmartPlaylists, private val index: LibraryIndex) {

    /** Empty while the index the playlists need is off, as on the TV. */
    suspend fun list(): JsonObject {
        val playlists = if (Prefs.libraryIndex) store.all() else emptyList()
        val entries = playlists.map { playlist ->
            val covers = index.smartCovers(playlist).orEmpty()
            buildJsonObject {
                put("id", playlist.id)
                put("name", playlist.name)
                put("covers", JsonArray(covers.map { cover ->
                    buildJsonObject {
                        put("itemId", cover.itemId)
                        put("tag", cover.tag)
                    }
                }))
            }
        }
        return buildJsonObject { put("playlists", JsonArray(entries)) }
    }

    /** HTTP status and body: 404 for an unknown playlist, 503 while the index cannot answer. */
    suspend fun tracks(id: String): Pair<Int, String> {
        val playlist = store.find(id) ?: return 404 to """{"error":"unknown playlist"}"""
        val tracks = (if (Prefs.libraryIndex) index.smartTracks(playlist.rules) else null)
            ?: return 503 to """{"error":"library index not ready"}"""
        return 200 to buildJsonObject {
            put("id", playlist.id)
            put("name", playlist.name)
            put("tracks", JsonArray(tracks.toTracks().map { track ->
                buildJsonObject {
                    put("id", track.id)
                    put("title", track.name)
                    put("artist", track.artistNames)
                }
            }))
        }.toString()
    }
}
