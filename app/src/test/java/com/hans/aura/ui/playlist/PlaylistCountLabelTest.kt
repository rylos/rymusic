package com.hans.aura.ui.playlist

import androidx.test.core.app.ApplicationProvider
import com.hans.aura.AuraApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlaylistCountLabelTest {
    private val resources = ApplicationProvider.getApplicationContext<AuraApp>().resources

    @Test
    fun `missing count has no label`() {
        assertNull(playlistCountLabel(resources, null))
    }

    @Test
    fun `zero count is not missing`() {
        assertEquals("0 tracks", playlistCountLabel(resources, 0))
    }

    @Test
    fun `known counts use singular and plural`() {
        assertEquals("1 track", playlistCountLabel(resources, 1))
        assertEquals("5 tracks", playlistCountLabel(resources, 5))
    }
}
