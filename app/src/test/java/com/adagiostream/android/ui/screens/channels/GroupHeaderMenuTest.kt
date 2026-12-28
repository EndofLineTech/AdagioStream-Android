package com.adagiostream.android.ui.screens.channels

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.adagiostream.android.ui.components.FAVORITE_GROUP_STAR_TAG
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** parity-cjw: a favourite group's header has a star, and its menu uses iOS wording. */
@RunWith(RobolectricTestRunner::class)
class GroupHeaderMenuTest {
    @get:Rule
    val compose = createComposeRule()

    private var toggles = 0
    private val header = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)

    private fun show(isFavorite: Boolean) {
        compose.setContent {
            GroupHeaderWithMenu(
                name = "News", count = 3, isExpanded = false, isFavorite = isFavorite,
                onToggle = { toggles++ }, onToggleFavorite = {}, onHide = {},
            )
        }
    }

    @Test
    fun `a touch long-press on a favourite group opens Unfavorite Group and Hide Group`() {
        show(isFavorite = true)
        compose.onNodeWithTag(FAVORITE_GROUP_STAR_TAG, useUnmergedTree = true).assertExists()
        compose.onNode(header).performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Unfavorite Group").assertExists()
        compose.onNodeWithText("Hide Group").assertExists()
        assertEquals(0, toggles) // a long-press does not also expand
    }

    @Test
    fun `TalkBack's long-press on any other group opens Favorite Group, with no star`() {
        show(isFavorite = false)
        compose.onNodeWithTag(FAVORITE_GROUP_STAR_TAG, useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(header).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        compose.onNodeWithText("Favorite Group").assertExists()
    }

    @Test
    fun `a tap still expands the group and opens no menu`() {
        show(isFavorite = false)
        compose.onNode(header).performClick()
        compose.waitForIdle()
        assertEquals(1, toggles)
        compose.onNodeWithText("Favorite Group").assertDoesNotExist()
    }
}
