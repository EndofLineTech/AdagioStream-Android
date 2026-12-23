package com.adagiostream.android.ui.screens.m3us

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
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
    private val manager = CustomPlaylistManager(
        mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers {
                if (readable) Result.success(onDisk) else Result.failure(IOException("busy"))
            }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers {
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

        compose.onNodeWithText("Your playlists can't be read right now. Unlock the device and try again.").assertExists()
        assertEquals(0, closed)
    }
}
