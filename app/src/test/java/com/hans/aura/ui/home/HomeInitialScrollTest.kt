package com.hans.aura.ui.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Rows that load late land above the ones already drawn. */
@RunWith(RobolectricTestRunner::class)
class HomeInitialScrollTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun untouchedHomeShowsItsFirstRowWhenShelvesArriveOutOfOrder() =
        assertEquals("quickAccess", firstRowAfterLateShelves(untouched = true))

    @Test
    fun homeInUseKeepsTheRowTheUserIsOn() =
        assertEquals("recentlyAdded", firstRowAfterLateShelves(untouched = false))

    private fun firstRowAfterLateShelves(untouched: Boolean): Any {
        val listState = LazyListState()
        val rows = mutableStateOf(listOf("recentlyAdded", "playlists", "artists"))
        compose.setContent {
            KeepHomeAtTop(listState, rows.value, untouched)
            LazyColumn(Modifier.height(300.dp), state = listState) {
                items(rows.value, key = { it }) { Box(Modifier.fillMaxWidth().height(200.dp)) }
            }
        }
        compose.runOnIdle { rows.value = listOf("quickAccess", "recentlyPlayed") + rows.value }
        return compose.runOnIdle { listState.layoutInfo.visibleItemsInfo.first().key }
    }
}
