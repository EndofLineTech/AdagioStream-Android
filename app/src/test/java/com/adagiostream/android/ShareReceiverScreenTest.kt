package com.adagiostream.android

import android.content.Intent
import android.text.SpannableString
import android.text.style.StyleSpan
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Assert.assertEquals
import kotlinx.coroutines.CompletableDeferred
import com.adagiostream.android.ui.screens.m3us.SAVE_TIMEOUT_MS
import androidx.compose.ui.test.onNodeWithContentDescription
import org.robolectric.shadows.ShadowDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/** beads_adagio-b9s8, beads_adagio-deuc.2: the share-in screen closes only once the stream is stored. */
@RunWith(RobolectricTestRunner::class)
class ShareReceiverScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val url = "http://iptv.example.com:8080/live/alice/s3cret/12.ts"
    private val playlist = CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "Radio")))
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

    private fun show() = compose.setContent { ShareReceiverScreen(url, manager, onDone = { closed++ }) }

    @Test
    fun `the screen never shows the full address, and the saved entry keeps it (b9s8_1)`() {
        show()
        compose.onAllNodes(hasText("s3cret", substring = true)).assertCountEquals(0)
        compose.onAllNodes(hasText("alice", substring = true)).assertCountEquals(0)
        compose.onNodeWithText("Mine").performClick()
        compose.onAllNodes(hasText("s3cret", substring = true)).assertCountEquals(0)
        compose.onNodeWithText("Radio").performClick()
        compose.waitForIdle()

        assertEquals(url, onDisk.single().groups.single().entries.single().streamURL)
        assertEquals(1, closed)
    }

    private fun saveNamed(typed: String): String {
        show()
        compose.onNodeWithText("Stream name").performTextReplacement(typed)
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio").performClick()
        compose.waitForIdle()
        return onDisk.single().groups.single().entries.single().name
    }

    @Test
    fun `the name field starts as the host, never the login (l5g)`() {
        show()
        compose.onAllNodesWithText("iptv.example.com").assertCountEquals(2) // the field and the host line
    }

    @Test
    fun `an emptied name is saved as the host, as on iOS (l5g)`() {
        assertEquals("iptv.example.com", saveNamed("  "))
    }

    @Test
    fun `a typed name holding the login is saved as the host (l5g)`() {
        assertEquals("iptv.example.com", saveNamed("Listen: $url"))
    }

    @Test
    fun `a typed name is saved trimmed (l5g)`() {
        assertEquals("Jazz", saveNamed(" Jazz "))
    }

    @Test
    fun `a save that fails is shown and the screen stays open`() {
        full = true
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio").performClick()
        compose.waitForIdle()

        assertEquals(0, closed)
        compose.onNodeWithText("Could not save your playlists.").assertExists()
        compose.onNodeWithText("Radio").assertExists()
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
        compose.onNodeWithText("Select playlist:").assertExists()
    }

    @Test
    fun `a new group whose save fails keeps the screen open`() {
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

    @Test
    fun `a typed name is cut to the longest a name may be, so the saved state stays small (PR 117)`() {
        show()
        compose.onNodeWithText("Stream name").performTextReplacement("n".repeat(MAX_STREAM_NAME_LENGTH + 50))
        compose.onNodeWithText("n".repeat(MAX_STREAM_NAME_LENGTH)).assertExists()
    }

    @Test
    fun `rotation keeps the name and the chosen playlist (b9s8_3)`() {
        val restore = StateRestorationTester(compose)
        restore.setContent { ShareReceiverScreen(url, manager, onDone = { closed++ }) }
        compose.onNodeWithText("Stream name").performTextReplacement("Jazz")
        compose.onNodeWithText("Mine").performClick()

        restore.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("Jazz").assertExists()
        compose.onNodeWithText("Select group in \"Mine\":").assertExists()
    }

    @Test
    fun `rich text shares are read (b9s8_4_5)`() {
        val rich = SpannableString("Listen: $url").apply { setSpan(StyleSpan(1), 0, 6, 0) }
        assertEquals("Listen: $url", sharedText(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, rich)))
        assertEquals("", sharedText(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT, url)))
        assertEquals("", sharedText(Intent(Intent.ACTION_SEND)))
        assertEquals("", sharedText(null))
    }

    @Test
    fun `a share with several links says so, as on iOS (b9s8_4)`() {
        compose.setContent { NothingToSaveDialog(onDismiss = { closed++ }) }
        compose.onNodeWithText("Nothing to Save").assertExists()
        compose.onNodeWithText("Couldn't find a link in what you shared.").assertExists()
        compose.onNodeWithText("OK").performClick()
        assertEquals(1, closed)
    }

    @Test
    fun `the words around the link start as the name (4uvu)`() {
        compose.setContent { ShareReceiverScreen(url, manager, onDone = { closed++ }, name = "Jazz FM") }
        compose.onNodeWithText("Jazz FM").assertExists()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio").performClick()
        compose.waitForIdle()
        assertEquals("Jazz FM", onDisk.single().groups.single().entries.single().name)
    }

    @Test
    fun `a share with no link shows a hint and saves nothing (4uvu)`() {
        compose.setContent { ShareReceiverScreen(null, manager, onDone = { closed++ }) }
        compose.onNodeWithText(NO_LINK_HINT).assertExists()
        compose.onNodeWithText("Mine").assertIsNotEnabled().performClick()
        compose.onNodeWithText("New Playlist").assertIsNotEnabled()
        compose.onAllNodesWithText("Select group in", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, saves)
        assertEquals(1, closed)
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
        assertEquals(listOf("Radio", "Talk"), onDisk.single().groups.map { it.name })
        assertEquals(1, onDisk.single().groups[1].entries.size)
    }

    @Test
    fun `rotation keeps the new group dialog and its typed name (z1na)`() {
        val restore = StateRestorationTester(compose)
        restore.setContent { ShareReceiverScreen(url, manager, onDone = { closed++ }) }
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("New Group").performClick()
        compose.onNodeWithText("Group name").performTextReplacement("Talk")

        restore.emulateSavedInstanceStateRestore()

        compose.onNode(hasText("Talk") and hasAnyAncestor(isDialog())).assertExists()
    }

    /** 70sd: a New Playlist that is stored clears the failure shown before it. */
    @Test
    fun `a new playlist that is stored clears an earlier failure`() {
        full = true
        show()
        compose.onNodeWithText("Mine").performClick()
        compose.onNodeWithText("Radio").performClick()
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
        compose.onNode(isDialog()).assertDoesNotExist()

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
