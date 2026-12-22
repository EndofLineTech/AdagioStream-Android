package com.adagiostream.android.service.player

import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import com.google.common.util.concurrent.MoreExecutors
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.epgKey
import com.adagiostream.android.testutil.TestFixtures.makeChannel
import android.os.Looper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.verify
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class CarBrowseCallbackTest {
    private val service = AudioPlaybackService()
    private val callback = service.LibraryCallback()

    /** beads_adagio-aoq: Media3 drops a refused subscription, and every refresh of that list with it. */
    @Test
    fun `opening a list subscribes the car to its changes`() {
        val result = callback.onSubscribe(mockk(relaxed = true), mockk(relaxed = true), "Any group", null).get()
        assertEquals(LibraryResult.RESULT_SUCCESS, result.resultCode)
    }

    /** beads_adagio-uwh */
    @Test
    fun `the car shows the programme of a channel without a guide id`() {
        val now = System.currentTimeMillis()
        val channel = makeChannel(name = "Jazz FM", epgChannelID = null, xtreamStreamId = 7).copy(accountId = "x")
        service.accountManager = mockk(relaxed = true) {
            every { channels } returns MutableStateFlow(listOf(channel))
            every { feedMetadata } returns MutableStateFlow(emptyMap())
            every { epgEntries } returns
                MutableStateFlow(mapOf(channel.epgKey() to listOf(EPGEntry("stream:7", "Late Night", null, now - 60_000, now + 600_000))))
        }
        service.espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }

        val found = callback.onGetSearchResult(mockk(), mockk(relaxed = true), "jazz", 0, 10, null).get().value!!
        assertEquals(listOf("Late Night"), found.map { it.mediaMetadata.subtitle.toString() })
    }

    private fun root(
        accountsProblem: String?,
        shownGroups: List<ChannelGroup> = emptyList(),
        shownPlaylists: List<CustomPlaylist> = emptyList(),
    ): List<Pair<String, String>> {
        service.accountManager = mockk(relaxed = true) {
            every { groups } returns MutableStateFlow(shownGroups)
            every { channels } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(emptyList())
            every { lovedTracks } returns MutableStateFlow(emptyList())
            coEvery { storedAccountsProblem() } returns accountsProblem
        }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(shownPlaylists) }
        val result = callback.onGetChildren(mockk(), mockk(relaxed = true), "root", 0, 100, null)
        shadowOf(Looper.getMainLooper()).idle()
        return result.get().value!!.map { it.mediaMetadata.title.toString() to it.mediaMetadata.subtitle.toString() }
    }

    /** beads_adagio-4gk: as CarPlay says, not an ordinary empty list. */
    @Test
    fun `the car says when the saved accounts can't be read`() {
        assertEquals(listOf("Can't read your accounts" to "Open Adagio Stream on your phone"), root("Your saved accounts can't be read"))
        assertEquals(listOf("Favorites" to "No favorites yet"), root(null))
    }

    /** As on CarPlay: only when nothing else is there. */
    @Test
    fun `the car shows playlists and groups that are there, not the accounts message`() {
        val problem = "Your saved accounts can't be read"
        val playlist = CustomPlaylist(
            name = "Mine",
            groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(CustomPlaylistEntry(name = "Cam", streamURL = "http://h/1.ts")))),
        )
        assertEquals(listOf("Favorites" to "No favorites yet", "Mine" to "1 streams"), root(problem, shownPlaylists = listOf(playlist)))
        val group = ChannelGroup(name = "News", channels = listOf(makeChannel()))
        assertEquals(listOf("Favorites" to "No favorites yet", "News" to "1 channels"), root(problem, shownGroups = listOf(group)))
    }

    @Test
    fun `the car's root is refreshed when the accounts become unreadable or readable again`() {
        val problem = MutableStateFlow<String?>(null)
        service.accountManager = mockk(relaxed = true) {
            every { unreadableAccountsError } returns problem
            every { groups } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(emptyList())
        }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        val car = mockk<MediaSession.ControllerInfo>()
        val session = mockk<MediaLibraryService.MediaLibrarySession>(relaxed = true) {
            every { connectedControllers } returns listOf(car)
        }
        service.mediaLibrarySession = session

        service.refreshRootWhenAccountsProblemChanges()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { session.notifyChildrenChanged(car, "root", any(), any()) }

        problem.value = "Your saved accounts can't be read"
        shadowOf(Looper.getMainLooper()).idle()
        problem.value = null
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 2) { session.notifyChildrenChanged(car, "root", 1, null) }
    }

    /** beads_adagio-mg1w: Media3 plays after the answer; a tap that found nothing must not resume what was paused. */
    @Test
    fun `a tap on a channel that is gone does not resume what was paused`() {
        // Real flows: the player collects them, and a relaxed mock's throw leaks into a later test's coroutines.
        val wrapper = mockk<VLCPlayerWrapper>(relaxed = true) {
            every { playbackSource } returns MutableStateFlow(null)
            every { timeShiftStatus } returns MutableStateFlow<TimeShiftStatus?>(null)
            every { playbackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Paused)
            every { currentChannel } returns MutableStateFlow<Channel?>(null)
            every { channelList } returns MutableStateFlow(emptyList())
        }
        service.vlcPlayerWrapper = wrapper
        service.accountManager = mockk(relaxed = true) { every { channels } returns MutableStateFlow(emptyList()) }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        val player = VLCSessionPlayer(wrapper)
        service.sessionPlayer = player
        val tap = MediaItem.Builder().setMediaId("acct-gone:7").build()

        val answer = callback.onAddMediaItems(mockk(), mockk(relaxed = true), listOf(tap))
        var ignoredWhenAnswered: Boolean? = null
        answer.addListener({ ignoredWhenAnswered = player.ignoresPlay }, MoreExecutors.directExecutor())
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(true, ignoredWhenAnswered)
        assertEquals(false, player.ignoresPlay)
        verify(exactly = 0) { wrapper.play(any()) }
    }
}
