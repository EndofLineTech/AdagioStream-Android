package com.adagiostream.android.ui.screens.m3us

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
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
import org.robolectric.shadows.ShadowDialog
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

    /** Set when a test checks that a rotation keeps the dialog. */
    private var restore: StateRestorationTester? = null
    private fun show(content: @Composable () -> Unit) =
        restore?.setContent(content) ?: compose.setContent(content)

    private val myM3UsViewModel by lazy {
        val accounts = mockk<AccountManager> {
            every { accounts } returns MutableStateFlow(emptyList())
            every { accountsError } returns MutableStateFlow(null)
        }
        MyM3UsViewModel(manager, accounts)
    }
    private fun myM3Us() = show { MyM3UsScreen(onPlaylistClick = {}, onEditAccount = {}, viewModel = myM3UsViewModel) }

    private val detailViewModel by lazy {
        PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to playlist.id)), manager, mockk(relaxed = true))
    }
    private fun detail() = show { PlaylistDetailScreen(onBack = {}, viewModel = detailViewModel) }

    private fun inDialog(text: String): SemanticsNodeInteraction =
        compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun confirm(label: String) = compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

    /** The reason, once, in the dialog, under a field marked as in error (z1na). */
    private fun assertFailureShown() {
        inDialog(CustomPlaylistManager.SAVE_ERROR).assertExists()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(1)
        compose.onAllNodes(hasSetTextAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
            .assertCountEquals(1)
        // Read with the field, so a screen reader on it hears why.
        compose.onNode(hasSetTextAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
            .assert(hasText(CustomPlaylistManager.SAVE_ERROR))
            // The reason itself, not M3's "Invalid input" as well (70sd).
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, CustomPlaylistManager.SAVE_ERROR))
    }

    private fun errorNodeId() =
        compose.onNodeWithText(CustomPlaylistManager.SAVE_ERROR, useUnmergedTree = true).fetchSemanticsNode().id

    /**
     * Fails twice, then is retried: the dialog keeps [typed] and the reason, which is gone while the next save runs
     * (so it is announced again), then closes with one change stored.
     */
    private fun failThenRetry(confirmLabel: String, typed: List<String>) {
        full = true
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        typed.forEach { inDialog(it).assertExists() }
        assertFailureShown()

        gate = CompletableDeferred()
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(0)
        gate!!.complete(Unit)
        gate = null
        compose.waitForIdle()
        assertFailureShown()

        full = false
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    /** A second confirm, in the same frame or while the first save runs, stores nothing more. */
    private fun confirmTwiceWhileSaving(confirmLabel: String) {
        gate = CompletableDeferred()
        // Both taps before the button can be redrawn as disabled.
        compose.mainClock.autoAdvance = false
        confirm(confirmLabel).performSemanticsAction(SemanticsActions.OnClick)
        confirm(confirmLabel).performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        confirm(confirmLabel).assertIsNotEnabled()
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        gate!!.complete(Unit)
        compose.waitForIdle()
        assertEquals(1, saves)
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    /** Neither Cancel nor Back closes the dialog while it saves, so a failure is still shown in it with [typed]. */
    private fun dismissWhileSavingThenFail(confirmLabel: String, typed: List<String>) {
        full = true
        gate = CompletableDeferred()
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        confirm("Cancel").assertIsNotEnabled()
        confirm("Cancel").performSemanticsAction(SemanticsActions.OnClick)
        @Suppress("DEPRECATION") compose.runOnUiThread { ShadowDialog.getLatestDialog().onBackPressed() }
        compose.waitForIdle()
        gate!!.complete(Unit)
        compose.waitForIdle()
        typed.forEach { inDialog(it).assertExists() }
        assertFailureShown()
    }

    /**
     * 70sd: a save that hangs lets Cancel or Back close the dialog after [SAVE_TIMEOUT_MS] (a test clock, no real
     * wait). Its late failure then shows once, on the screen behind, and nothing is saved again.
     */
    private fun hangThenCloseThenFail(confirmLabel: String, close: () -> Unit) {
        full = true
        gate = CompletableDeferred()
        compose.mainClock.autoAdvance = false
        confirm(confirmLabel).performClick()
        compose.mainClock.advanceTimeBy(SAVE_TIMEOUT_MS - 500)
        confirm("Cancel").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        confirm("Cancel").assertIsEnabled()
        close()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()

        gate!!.complete(Unit)
        compose.waitForIdle()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(1)
        assertEquals(1, saves)
    }

    private fun backPressed() {
        @Suppress("DEPRECATION") compose.runOnUiThread { ShadowDialog.getLatestDialog().onBackPressed() }
    }

    /** 70sd: the same reason twice is a new node each time, so it is announced again even with no frame between. */
    private fun sameFailureTwiceIsNewNode(confirmLabel: String) {
        full = true
        confirm(confirmLabel).performClick()
        compose.waitForIdle()
        val first = errorNodeId()
        compose.mainClock.autoAdvance = false
        confirm(confirmLabel).performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertFailureShown()
        assert(errorNodeId() != first) { "the second failure reused the first one's node" }
    }

    @Test
    fun `a hung create lets Cancel close it after a while, and its late failure shows on My M3Us`() {
        openCreatePlaylist()
        hangThenCloseThenFail("Create") { confirm("Cancel").performClick() }
        assertEquals(listOf("Mine"), onDisk.map { it.name })
    }

    @Test
    fun `a hung add group lets Back close it after a while, and its late failure shows on the playlist`() {
        openAddGroup()
        hangThenCloseThenFail("Create", ::backPressed)
    }

    @Test
    fun `a hung add entry lets Cancel close it after a while, and its late failure shows on the playlist`() {
        openAddEntry()
        hangThenCloseThenFail("Add") { confirm("Cancel").performClick() }
    }

    @Test
    fun `a hung save that then succeeds stores once and leaves the screen as it is`() {
        openCreatePlaylist()
        gate = CompletableDeferred()
        compose.mainClock.autoAdvance = false
        confirm("Create").performClick()
        compose.mainClock.advanceTimeBy(SAVE_TIMEOUT_MS + 500)
        confirm("Cancel").performClick()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        // Opened again before the first save is done: a late success must not close this one.
        compose.onNodeWithContentDescription("Create playlist").performClick()
        gate!!.complete(Unit)
        compose.waitForIdle()
        compose.onNode(isDialog()).assertExists()
        compose.onAllNodesWithText(CustomPlaylistManager.SAVE_ERROR).assertCountEquals(0)
        assertEquals(1, saves)
        assertEquals(listOf("Mine", "Road Trip"), onDisk.map { it.name })
    }

    @Test
    fun `the same failure twice in create is announced each time`() {
        openCreatePlaylist()
        sameFailureTwiceIsNewNode("Create")
    }

    @Test
    fun `the same failure twice in add entry is announced each time`() {
        openAddEntry()
        sameFailureTwiceIsNewNode("Add")
    }

    /** A rotation keeps the dialog open with [typed] (z1na). */
    private fun rotationKeeps(open: () -> Unit, typed: List<String>) {
        restore = StateRestorationTester(compose)
        open()
        restore!!.emulateSavedInstanceStateRestore()
        typed.forEach { inDialog(it).assertExists() }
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
        assertEquals(listOf("Road Trip"), onDisk.map { it.name })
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
        assertEquals(listOf("Talk"), onDisk.single().groups.map { it.name })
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

    @Test
    fun `create playlist can't be closed while saving, and a failure shows in it`() {
        openCreatePlaylist()
        dismissWhileSavingThenFail("Create", listOf("Road Trip"))
    }

    @Test
    fun `rename playlist can't be closed while saving, and a failure shows in it`() {
        openRenamePlaylist()
        dismissWhileSavingThenFail("Rename", listOf("Road Trip"))
    }

    @Test
    fun `add group can't be closed while saving, and a failure shows in it`() {
        openAddGroup()
        dismissWhileSavingThenFail("Create", listOf("Talk"))
    }

    @Test
    fun `rename group can't be closed while saving, and a failure shows in it`() {
        openRenameGroup()
        dismissWhileSavingThenFail("Rename", listOf("Talk"))
    }

    @Test
    fun `add entry can't be closed while saving, and a failure shows in it`() {
        openAddEntry()
        dismissWhileSavingThenFail("Add", listOf("Jazz FM", "http://radio.example/jazz"))
    }

    @Test
    fun `a rotation keeps the create playlist dialog`() {
        rotationKeeps(::openCreatePlaylist, listOf("Road Trip"))
    }

    @Test
    fun `a rotation keeps the rename playlist dialog`() {
        rotationKeeps(::openRenamePlaylist, listOf("Road Trip"))
    }

    @Test
    fun `a rotation keeps the add group dialog`() {
        rotationKeeps(::openAddGroup, listOf("Talk"))
    }

    @Test
    fun `a rotation keeps the rename group dialog`() {
        rotationKeeps(::openRenameGroup, listOf("Talk"))
    }

    @Test
    fun `a rotation keeps the add entry dialog`() {
        rotationKeeps(::openAddEntry, listOf("Jazz FM", "http://radio.example/jazz", "http://radio.example/logo.png"))
    }
}
