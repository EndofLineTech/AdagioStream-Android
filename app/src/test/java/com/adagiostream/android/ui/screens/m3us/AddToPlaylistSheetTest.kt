package com.adagiostream.android.ui.screens.m3us

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Assert.assertEquals
import kotlinx.coroutines.CompletableDeferred
import androidx.compose.ui.test.onNodeWithContentDescription
import org.robolectric.shadows.ShadowDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/** beads_adagio-deuc.2: the Add to Playlist sheet closes only once the channel is stored. */
@RunWith(RobolectricTestRunner::class)
class AddToPlaylistSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val channel = Channel(id = "c1", name = "Jazz FM", streamURL = "http://radio.example/jazz", group = "Radio")
    private val playlist = CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "Radio Group")))
    private var onDisk = listOf(playlist)
    private var full = false
    private var readable = true
    private var closed = 0
    private var saves = 0
    /** While set, a save waits for it. */
    private var gate: CompletableDeferred<Unit>? = null
    private val manager = CustomPlaylistManager(
        mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers {
                if (readable) Result.success(onDisk) else Result.failure(IOException("busy"))
            }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } coAnswers {
                saves++
                gate?.await()
                if (full) throw IOException("full")
                onDisk = firstArg()
            }
        }, RuntimeEnvironment.getApplication(),
    )

    private fun show() = compose.setContent {
        val playlists by manager.playlists.collectAsState()
        AddToPlaylistSheet(channel, manager, playlists, onDismiss = { closed++ })
    }

    @Test
    fun `the sheet closes once the channel is stored`() {
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio Group").performClick()
        compose.waitForIdle()

        assertEquals(1, closed)
        assertEquals("Jazz FM", onDisk.single().groups.single().entries.single().name)
    }

    @Test
    fun `a save that fails is shown and the sheet stays open`() {
        full = true
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio Group").performClick()
        compose.waitForIdle()

        assertEquals(0, closed)
        compose.onNodeWithText("Could not save your playlists.").assertExists()
    }

    @Test
    fun `a new playlist that is not saved does not go on to the group step`() {
        full = true
        show()
        compose.onNodeWithText("New Playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Lost")
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Could not save your playlists.").assertExists()
        compose.onAllNodesWithText("Select group in", substring = true).assertCountEquals(0)
        assertEquals(0, closed)
    }

    @Test
    fun `a new group whose save fails keeps the sheet open`() {
        full = true
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("New Group").performClick()
        compose.onNodeWithText("Group name").performTextReplacement("Lost")
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()

        assertEquals(0, closed)
        compose.onNodeWithText("Could not save your playlists.").assertExists()
    }

    /** deuc.1/2: while the stored playlists can't be read, the screen says that, not only that the save failed. */
    @Test
    fun `a playlist that can't be saved because the stored ones can't be read says why`() {
        readable = false
        manager.retryLoad() // the read at launch may be done already
        show()
        compose.onNodeWithText("New Playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Lost")
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Your playlists can't be read right now. Restart your phone and try again. If this keeps happening, start over with Settings → Advanced → Delete All My Data.").assertExists()
        assertEquals(0, closed)
    }

    /** z1na: the typed name stays in the dialog with the reason, shown once, until a retry stores it. */
    private fun keptInDialog(typed: String) {
        compose.onNode(hasText(typed) and hasAnyAncestor(isDialog())).assertExists()
        compose.onNode(hasText(CustomPlaylistManager.SAVE_ERROR) and hasAnyAncestor(isDialog())).assertExists()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(1)
    }

    @Test
    fun `a new playlist whose save fails keeps the typed name in its dialog, and a retry stores it`() {
        full = true
        show()
        compose.onNodeWithText("New Playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Road Trip")
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        keptInDialog("Road Trip")

        full = false
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Playlist name").assertCountEquals(0)
        compose.onNodeWithText("Select group in \"Road Trip\":").assertExists()
        assertEquals(listOf("Mine", "Road Trip"), onDisk.map { it.name })
    }

    @Test
    fun `a new group whose save fails keeps the typed name in its dialog, and a retry stores it once`() {
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("New Group").performClick()
        compose.onNodeWithText("Group name").performTextReplacement("Talk")
        full = true
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        keptInDialog("Talk")
        assertEquals(0, closed)

        full = false
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        assertEquals(1, closed)
        assertEquals(listOf("Radio Group", "Talk"), onDisk.single().groups.map { it.name })
        assertEquals(1, onDisk.single().groups[1].entries.size)
    }

    /** 70sd: a New Playlist that is stored clears the failure shown before it. */
    @Test
    fun `a new playlist that is stored clears an earlier failure`() {
        full = true
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio Group").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(CustomPlaylistManager.SAVE_ERROR).assertExists()

        full = false
        compose.onNodeWithContentDescription("Back to playlists").performClick()
        compose.onNodeWithText("New Playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Road Trip")
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Select group in \"Road Trip\":").assertExists()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(0)
    }

    /** 70sd: Back closes a dialog whose save hangs, after a while; its late failure then shows on the screen. */
    @Test
    fun `a hung new playlist can be closed after a while, and its late failure shows on the screen`() {
        show()
        compose.onNodeWithText("New Playlist").performClick()
        compose.onNodeWithText("Playlist name").performTextReplacement("Road Trip")
        full = true
        gate = CompletableDeferred()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Create").performClick()
        compose.mainClock.advanceTimeBy(SAVE_TIMEOUT_MS + 500)
        @Suppress("DEPRECATION") compose.runOnUiThread { ShadowDialog.getLatestDialog().onBackPressed() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        // The sheet is a dialog too.
        compose.onAllNodesWithText("Playlist name").assertCountEquals(0)

        gate!!.complete(Unit)
        compose.waitForIdle()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(1)
        compose.onNodeWithText("Select playlist:").assertExists()
        assertEquals(1, saves)
        assertEquals(0, closed)
    }

    /** 70sd: a New Group closed while it hung and then stored adds nothing more, and the screen stays. */
    @Test
    fun `a hung new group closed after a while saves nothing more once it is stored`() {
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("New Group").performClick()
        compose.onNodeWithText("Group name").performTextReplacement("Talk")
        gate = CompletableDeferred()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Create").performClick()
        compose.mainClock.advanceTimeBy(SAVE_TIMEOUT_MS + 500)
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()

        gate!!.complete(Unit)
        compose.waitForIdle()
        assertEquals(1, saves)
        assertEquals(0, closed)
        assertEquals(0, onDisk.single().groups[1].entries.size)
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(0)
    }
}
