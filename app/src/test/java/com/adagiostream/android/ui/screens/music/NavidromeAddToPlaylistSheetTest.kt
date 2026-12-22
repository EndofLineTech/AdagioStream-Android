package com.adagiostream.android.ui.screens.music

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.navidrome.NavidromePlaylist
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.LibraryTrackPlayer
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import com.adagiostream.android.service.player.MusicQueueManager
import com.adagiostream.android.service.player.PlaybackSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** beads_adagio-qvab: the Navidrome Add to Playlist sheet stays open and busy until the server answers. */
@RunWith(RobolectricTestRunner::class)
class NavidromeAddToPlaylistSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val answer = CompletableDeferred<Unit>()
    private var closed = 0
    private val api = mockk<NavidromeApi> {
        coEvery { getPlaylists() } returns listOf(NavidromePlaylist(id = "p1", name = "Road Trip", songCount = 2))
        coEvery { updatePlaylist(any(), any(), any(), any()) } coAnswers { answer.await() }
    }
    private val viewModel = NavidromePlaylistViewModel(
        accountRepository = object : AccountRepository {
            override val accounts: StateFlow<List<Account>> = MutableStateFlow(
                listOf(Account(id = "a", name = "Music", type = AccountType.Subsonic("https://music.example.test", "listener", "secret"))),
            )
        },
        navidromeApiFactory = NavidromeApiFactory { _, _, _ -> api },
        musicPlaybackCoordinator = MusicPlaybackCoordinator(
            MusicQueueManager(),
            object : LibraryTrackPlayer {
                override fun playLibraryTrack(streamUrl: String, source: PlaybackSource.Library, startPositionMs: Long) {}
                override fun stop() {}
            },
        ),
        persistenceService = mockk<PersistenceService> { every { settings } returns MutableStateFlow(AppSettings()) },
        libraryRepository = mockk(relaxed = true) { every { starChanges } returns MutableSharedFlow() },
    )

    @Test
    fun `the sheet closes only once the server answers`() {
        compose.setContent { AddToPlaylistSheet(trackId = "t1", onDismiss = { closed++ }, viewModel = viewModel) }

        compose.onNodeWithText("Road Trip").performClick()
        compose.waitForIdle()
        assertEquals("still waiting for the server", 0, closed)
        compose.onNodeWithContentDescription("Adding to playlist").assertExists()

        answer.complete(Unit)
        compose.waitUntil(5_000) { closed == 1 }
        assertEquals(1, closed)
    }
}
