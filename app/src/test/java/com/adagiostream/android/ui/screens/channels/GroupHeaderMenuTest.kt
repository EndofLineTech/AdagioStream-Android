package com.adagiostream.android.ui.screens.channels

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.SemanticsMatcher
import com.adagiostream.android.ui.components.FAVORITE_GROUP_STAR_TAG
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** parity-cjw: a favourite group's header has a star, and its menu uses iOS wording. */
@RunWith(RobolectricTestRunner::class)
class GroupHeaderMenuTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(isFavorite: Boolean) {
        compose.setContent {
            GroupHeaderWithMenu(
                name = "News", count = 3, isExpanded = false, isFavorite = isFavorite,
                onToggle = {}, onToggleFavorite = {}, onHide = {},
            )
        }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
    }

    @Test
    fun `a favourite group shows a star and offers Unfavorite Group and Hide Group`() {
        show(isFavorite = true)
        compose.onNodeWithTag(FAVORITE_GROUP_STAR_TAG, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Unfavorite Group").assertExists()
        compose.onNodeWithText("Hide Group").assertExists()
    }

    @Test
    fun `any other group has no star and offers Favorite Group`() {
        show(isFavorite = false)
        compose.onNodeWithTag(FAVORITE_GROUP_STAR_TAG, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Favorite Group").assertExists()
    }
}
