package org.tegro.yamp.presentation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Music tab's page swap: a list keeps its position while a page covers it, and Back returns to it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ListStateRetentionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun aListKeepsItsPositionAcrossAPageSwap() {
        var onPage by mutableStateOf(false)
        lateinit var list: LazyListState
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            // The same boundary MainScreen uses: a key per screen, so the tab's state is saved while a page covers it.
            holder.SaveableStateProvider(if (onPage) "page" else "root") {
                if (onPage) {
                    Text("album")
                } else {
                    val state = rememberLazyListState()
                    list = state
                    LazyColumn(Modifier.fillMaxSize(), state = state) {
                        items(100) { Text("row $it") }
                    }
                }
            }
        }
        compose.onNodeWithText("row 0").fetchSemanticsNode()
        compose.onNode(hasScrollAction()).performScrollToIndex(40)
        compose.runOnIdle { onPage = true }
        compose.onNodeWithText("album").fetchSemanticsNode()
        compose.runOnIdle { onPage = false }
        compose.runOnIdle { assertEquals(40, list.firstVisibleItemIndex) }
    }
}
