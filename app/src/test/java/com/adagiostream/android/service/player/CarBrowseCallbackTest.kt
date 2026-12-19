package com.adagiostream.android.service.player

import androidx.media3.session.LibraryResult
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.epgKey
import com.adagiostream.android.testutil.TestFixtures.makeChannel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
}
