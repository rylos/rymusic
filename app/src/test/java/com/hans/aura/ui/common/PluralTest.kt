package com.hans.aura.ui.common

import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import com.hans.aura.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Counts on TV screens must never read "1 songs". */
@RunWith(RobolectricTestRunner::class)
class PluralTest {
    private val resources = ApplicationProvider.getApplicationContext<AuraApp>().resources

    private fun count(id: Int, count: Int) = resources.getQuantityString(id, count, count)

    @Test
    fun `exactly one takes the singular`() {
        assertEquals("1 song", count(R.plurals.song_count, 1))
        assertEquals("1 album", count(R.plurals.album_count, 1))
        assertEquals("1 track", count(R.plurals.track_count, 1))
        assertEquals("1 artist", count(R.plurals.artist_count, 1))
        assertEquals("1 playlist", count(R.plurals.playlist_count, 1))
    }

    @Test
    fun `zero and many take the plural`() {
        assertEquals("0 songs", count(R.plurals.song_count, 0))
        assertEquals("2 songs", count(R.plurals.song_count, 2))
        assertEquals("0 tracks", count(R.plurals.track_count, 0))
        assertEquals("7 tracks", count(R.plurals.track_count, 7))
        assertEquals("3 artists", count(R.plurals.artist_count, 3))
        assertEquals("3 albums", count(R.plurals.album_count, 3))
        // No digit grouping, whatever the size of the library.
        assertEquals("2700 tracks", count(R.plurals.track_count, 2700))
    }
}
