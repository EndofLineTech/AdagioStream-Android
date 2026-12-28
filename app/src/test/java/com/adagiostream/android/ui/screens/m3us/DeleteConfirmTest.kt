package com.adagiostream.android.ui.screens.m3us

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** beads_adagio-wkr9 (parity-ve8): a custom playlist or group is deleted only after Delete in the confirmation, as on iOS. */
@RunWith(RobolectricTestRunner::class)
class DeleteConfirmTest {
    @get:Rule
    val compose = createComposeRule()

    private val playlist = CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "Radio")))
    private val manager = CustomPlaylistManager(
        mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } returns Result.success(listOf(playlist))
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } returns Unit
        }, RuntimeEnvironment.getApplication(),
    )

    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
    private fun inDialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun showPlaylists() {
        val accounts = mockk<AccountManager> {
            every { accounts } returns MutableStateFlow(emptyList())
            every { accountsError } returns MutableStateFlow(null)
        }
        compose.setContent { MyM3UsScreen(onPlaylistClick = {}, onEditAccount = {}, viewModel = MyM3UsViewModel(manager, accounts)) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Options for Mine").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitForIdle()
        inDialog("Delete Playlist").assertExists()
        inDialog("Are you sure you want to delete \"Mine\"? This can't be undone.").assertExists()
    }

    private fun showGroups() {
        val vm = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to playlist.id)), manager, mockk(relaxed = true))
        compose.setContent { PlaylistDetailScreen(onBack = {}, viewModel = vm) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Options for Radio").performClick()
        compose.onNodeWithText("Delete Group").performClick()
        compose.waitForIdle()
        inDialog("Delete Group").assertExists()
        inDialog("Are you sure you want to delete \"Radio\"? Its channels will be removed.").assertExists()
    }

    @Test
    fun playlist_cancelKeepsIt() {
        showPlaylists()
        button("Cancel").performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(1, manager.playlists.value.size)
    }

    @Test
    fun playlist_deleteRemovesIt() {
        showPlaylists()
        button("Delete").performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(0, manager.playlists.value.size)
    }

    @Test
    fun group_cancelKeepsIt() {
        showGroups()
        button("Cancel").performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(1, manager.playlists.value.single().groups.size)
    }

    @Test
    fun group_deleteRemovesIt() {
        showGroups()
        button("Delete").performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(0, manager.playlists.value.single().groups.size)
    }

    /** parity-7c3: the tab's copy is iOS's. */
    @Test
    fun list_copyMatchesIos() {
        val accounts = mockk<AccountManager> {
            every { accounts } returns MutableStateFlow(emptyList())
            every { accountsError } returns MutableStateFlow(null)
        }
        compose.setContent { MyM3UsScreen(onPlaylistClick = {}, onEditAccount = {}, viewModel = MyM3UsViewModel(manager, accounts)) }
        compose.waitForIdle()
        compose.onNodeWithText("Custom M3Us").assertExists()
        compose.onNodeWithText("1 groups, 0 channels").assertExists()
        compose.runOnIdle { manager.deletePlaylist(playlist.id) }
        compose.waitForIdle()
        compose.onNodeWithText("No Playlists").assertExists()
        compose.onNodeWithText("Tap + to create a custom playlist or add an M3U.").assertExists()
    }
}
