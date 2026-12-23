package com.adagiostream.android.ui.screens.m3us

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/**
 * beads_adagio-p624: every dialog on My M3Us and the playlist screen that changes the saved playlists stays open
 * with what was typed and says why when the save fails, closes once it is stored, and can't be confirmed twice.
 */
@RunWith(RobolectricTestRunner::class)
class PlaylistDialogsTest {
    @get:Rule
    val compose = createComposeRule()

    private val playlist = CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "Radio")))
    private var onDisk = listOf(playlist)
    private var full = false
    private var saves = 0
    /** While set, a save waits for it. */
    private var gate: CompletableDeferred<Unit>? = null
    private val manager = CustomPlaylistManager(
        mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } coAnswers {
                saves++
                gate?.await()
                if (full) throw IOException("full")
                onDisk = firstArg()
            }
        }, RuntimeEnvironment.getApplication(),
    )

    private fun myM3Us() = compose.setContent {
        val accounts = mockk<AccountManager> {
            every { accounts } returns MutableStateFlow(emptyList())
            every { accountsError } returns MutableStateFlow(null)
        }
        MyM3UsScreen(onPlaylistClick = {}, onEditAccount = {}, viewModel = MyM3UsViewModel(manager, accounts))
    }

    private fun detail() = compose.setContent {
        PlaylistDetailScreen(
            onBack = {},
            viewModel = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to playlist.id)), manager, mockk(relaxed = true)),
        )
    }

    private fun inDialog(text: String): SemanticsNodeInteraction =
        compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun confirm(label: String) = compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

    /** Fails once, then is retried: the dialog keeps [typed] and the reason, then closes with one change stored. */
    private fun failThenRetry(confirmLabel: String, typed: List<String>) {
        full = true
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        typed.forEach { inDialog(it).assertExists() }
        inDialog(CustomPlaylistManager.SAVE_ERROR).assertExists()

        full = false
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    /** A second confirm while the first save runs stores nothing more. */
    private fun confirmTwiceWhileSaving(confirmLabel: String) {
        gate = CompletableDeferred()
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        confirm(confirmLabel).assertIsNotEnabled()
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        gate!!.complete(Unit)
        compose.waitForIdle()
        assertEquals(1, saves)
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun openCreatePlaylist() {
        myM3Us()
        compose.onNodeWithContentDescription("Create playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Road Trip")
    }

    private fun openRenamePlaylist() {
        myM3Us()
        compose.onNodeWithContentDescription("Options for Mine").performClick()
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Road Trip")
    }

    private fun openAddGroup() {
        detail()
        compose.onNodeWithContentDescription("Add group").performClick()
        compose.onNodeWithText("Group name").performTextReplacement("Talk")
    }

    private fun openRenameGroup() {
        detail()
        compose.onNodeWithContentDescription("Options for Radio").performClick()
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Group name").performTextReplacement("Talk")
    }

    private fun openAddEntry() {
        detail()
        compose.onNodeWithContentDescription("Add stream to Radio").performClick()
        compose.onNodeWithText("Stream name").performTextReplacement("Jazz FM")
        compose.onNodeWithText("Stream URL").performTextReplacement("http://radio.example/jazz")
        compose.onNodeWithText("Logo URL (optional)").performTextReplacement("http://radio.example/logo.png")
    }

    @Test
    fun `create playlist keeps the name on a failed save and adds it once on retry`() {
        openCreatePlaylist()
        failThenRetry("Create", listOf("Road Trip"))
        assertEquals(listOf("Mine", "Road Trip"), onDisk.map { it.name })
    }

    @Test
    fun `create playlist can't be confirmed twice`() {
        openCreatePlaylist()
        confirmTwiceWhileSaving("Create")
        assertEquals(listOf("Mine", "Road Trip"), onDisk.map { it.name })
    }

    @Test
    fun `rename playlist keeps the name on a failed save`() {
        openRenamePlaylist()
        failThenRetry("Rename", listOf("Road Trip"))
        assertEquals(listOf("Road Trip"), onDisk.map { it.name })
    }

    @Test
    fun `rename playlist can't be confirmed twice`() {
        openRenamePlaylist()
        confirmTwiceWhileSaving("Rename")
    }

    @Test
    fun `add group keeps the name on a failed save and adds it once on retry`() {
        openAddGroup()
        failThenRetry("Create", listOf("Talk"))
        assertEquals(listOf("Radio", "Talk"), onDisk.single().groups.map { it.name })
    }

    @Test
    fun `add group can't be confirmed twice`() {
        openAddGroup()
        confirmTwiceWhileSaving("Create")
        assertEquals(listOf("Radio", "Talk"), onDisk.single().groups.map { it.name })
    }

    @Test
    fun `rename group keeps the name on a failed save`() {
        openRenameGroup()
        failThenRetry("Rename", listOf("Talk"))
        assertEquals(listOf("Talk"), onDisk.single().groups.map { it.name })
    }

    @Test
    fun `rename group can't be confirmed twice`() {
        openRenameGroup()
        confirmTwiceWhileSaving("Rename")
    }

    @Test
    fun `add entry keeps every field on a failed save and adds it once on retry`() {
        openAddEntry()
        failThenRetry("Add", listOf("Jazz FM", "http://radio.example/jazz", "http://radio.example/logo.png"))
        assertEquals(listOf("Jazz FM"), onDisk.single().groups.single().entries.map { it.name })
    }

    @Test
    fun `add entry can't be confirmed twice`() {
        openAddEntry()
        confirmTwiceWhileSaving("Add")
        assertEquals(listOf("Jazz FM"), onDisk.single().groups.single().entries.map { it.name })
    }
}
