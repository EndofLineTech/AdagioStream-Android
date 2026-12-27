package com.adagiostream.android.ui.screens.groups

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import com.adagiostream.android.R
import com.adagiostream.android.service.account.AccountManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** beads_adagio-hma (parity-t68.49): a custom-only group's locked switch says why, in the words iOS uses. */
@RunWith(RobolectricTestRunner::class)
class GroupManagementCustomOnlyA11yTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a custom-only group's switch is on, locked, and says why`() {
        val accountManager = mockk<AccountManager>(relaxed = true) {
            every { allGroupNames } returns MutableStateFlow(setOf("News"))
            every { customGroupChannelCounts } returns MutableStateFlow(mapOf("Mine" to 2))
            every { groupChannelCounts } returns MutableStateFlow(mapOf("News" to 3))
            every { favoriteGroupNames } returns MutableStateFlow(emptyList())
            every { enabledGroupNames } returns MutableStateFlow(null)
            every { unreadableAccountsError } returns MutableStateFlow(null)
        }
        compose.setContent { GroupManagementScreen(onBack = {}, viewModel = GroupManagementViewModel(accountManager)) }
        compose.waitForIdle()

        val why = RuntimeEnvironment.getApplication().getString(R.string.custom_group_always_shown)
        assertEquals("Your channels, always shown", why)
        compose.onNodeWithContentDescription(why).assertIsOn().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Enable News").assertExists() // a provider group keeps its label
        compose.onNodeWithContentDescription("Enable Mine").assertDoesNotExist()
    }
}
