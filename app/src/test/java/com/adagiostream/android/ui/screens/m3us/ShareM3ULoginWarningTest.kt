package com.adagiostream.android.ui.screens.m3us

import android.content.Intent
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * beads_adagio-ey0z (parity-ycn): a file with a login in a stream address is handed to another app only after a tap
 * on Share in the warning; Cancel shares nothing. A file without one is shared at once.
 */
@RunWith(RobolectricTestRunner::class)
class ShareM3ULoginWarningTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(vararg urls: String, logo: String? = null) {
        val entries = urls.map { CustomPlaylistEntry(name = "Station", streamURL = it, logoURL = logo) }
        val playlist = CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "Radio", entries = entries)))
        val manager = CustomPlaylistManager(
            mockk<PersistenceService> {
                coEvery { loadCustomPlaylistsResult() } returns Result.success(listOf(playlist))
                coEvery { pendingOldFavorites() } returns emptyList()
                coEvery { saveCustomPlaylists(any()) } returns Unit
            }, RuntimeEnvironment.getApplication(),
        )
        val vm = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to playlist.id)), manager, mockk(relaxed = true))
        compose.setContent { PlaylistDetailScreen(onBack = {}, viewModel = vm) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Share as M3U").performClick()
        compose.waitForIdle()
    }

    private fun started(): Intent? = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
    private fun sharedText(): String? =
        started()?.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)?.getStringExtra(Intent.EXTRA_TEXT)

    private fun assertWarning() {
        compose.onNode(hasText("Share with Logins?") and hasAnyAncestor(isDialog())).assertExists()
        compose.onNode(
            hasText("This file includes your login for these streams. Only share it with people you trust.") and
                hasAnyAncestor(isDialog()),
        ).assertExists()
    }

    @Test
    fun noLogin_sharesAtOnce() {
        show("https://radio.example/stream.mp3")
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(true, sharedText()?.contains("https://radio.example/stream.mp3"))
    }

    private fun assertWarnsBeforeSharing(url: String) {
        show("https://radio.example/stream.mp3", url)
        assertWarning()
        assertNull(started())
    }

    @Test
    fun userInfoLogin_warns() = assertWarnsBeforeSharing("http://bob:s3cret@iptv.example/live/1.ts")

    @Test
    fun xtreamPathLogin_warns() = assertWarnsBeforeSharing("http://iptv.example:8080/live/bob/s3cret/123.ts")

    @Test
    fun queryLogin_warns() = assertWarnsBeforeSharing("http://iptv.example/get.php?username=bob&password=s3cret")

    @Test
    fun logoLogin_warns() {
        show("https://radio.example/stream.mp3", logo = "https://cdn.example/logo.png?token=abc123")
        assertWarning()
        assertNull(started())
    }

    @Test
    fun cancel_sharesNothing() {
        show("http://iptv.example/get.php?username=bob&password=s3cret")
        button("Cancel").performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertNull(started())
    }

    @Test
    fun share_handsTheFileOver() {
        show("http://iptv.example/get.php?username=bob&password=s3cret")
        button("Share").performClick()
        compose.waitForIdle()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(true, sharedText()?.contains("username=bob&password=s3cret"))
    }
}
