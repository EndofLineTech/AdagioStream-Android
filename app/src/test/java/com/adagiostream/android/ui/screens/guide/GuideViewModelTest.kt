package com.adagiostream.android.ui.screens.guide

import com.adagiostream.android.testutil.TestFixtures
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.player.VLCPlayerWrapper
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.EPGEntry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GuideViewModelTest {

    private val now = 1_000_000L

    @Test
    fun `buildChannelInfo picks the entry airing at now as current`() {
        val channel = TestFixtures.makeChannel()
        val airing = TestFixtures.makeEPGEntry(title = "Airing Now", start = now - 1000, end = now + 1000)
        val past = TestFixtures.makeEPGEntry(title = "Already Over", start = now - 5000, end = now - 1000)

        val info = GuideViewModel.buildChannelInfo(channel, listOf(past, airing), now)

        assertEquals("Airing Now", info.current?.title)
    }

    @Test
    fun `buildChannelInfo current is null when nothing is airing`() {
        val channel = TestFixtures.makeChannel()
        val past = TestFixtures.makeEPGEntry(title = "Already Over", start = now - 5000, end = now - 1000)
        val future = TestFixtures.makeEPGEntry(title = "Later", start = now + 1000, end = now + 2000)

        val info = GuideViewModel.buildChannelInfo(channel, listOf(past, future), now)

        assertNull(info.current)
    }

    @Test
    fun `buildChannelInfo boundary — entry ending exactly at now is not current`() {
        val channel = TestFixtures.makeChannel()
        val justEnded = TestFixtures.makeEPGEntry(title = "Just Ended", start = now - 1000, end = now)

        val info = GuideViewModel.buildChannelInfo(channel, listOf(justEnded), now)

        assertNull(info.current)
    }

    @Test
    fun `buildChannelInfo boundary — entry starting exactly at now is current`() {
        val channel = TestFixtures.makeChannel()
        val startingNow = TestFixtures.makeEPGEntry(title = "Starting Now", start = now, end = now + 1000)

        val info = GuideViewModel.buildChannelInfo(channel, listOf(startingNow), now)

        assertEquals("Starting Now", info.current?.title)
    }

    @Test
    fun `buildChannelInfo upcoming is sorted by start time ascending`() {
        val channel = TestFixtures.makeChannel()
        val later = TestFixtures.makeEPGEntry(title = "Later", start = now + 5000, end = now + 6000)
        val sooner = TestFixtures.makeEPGEntry(title = "Sooner", start = now + 1000, end = now + 2000)

        val info = GuideViewModel.buildChannelInfo(channel, listOf(later, sooner), now)

        assertEquals(listOf("Sooner", "Later"), info.upcoming.map { it.title })
    }

    @Test
    fun `buildChannelInfo upcoming excludes past and currently-airing entries`() {
        val channel = TestFixtures.makeChannel()
        val past = TestFixtures.makeEPGEntry(title = "Past", start = now - 2000, end = now - 1000)
        val airing = TestFixtures.makeEPGEntry(title = "Airing", start = now - 500, end = now + 500)
        val next = TestFixtures.makeEPGEntry(title = "Next", start = now + 1000, end = now + 2000)

        val info = GuideViewModel.buildChannelInfo(channel, listOf(past, airing, next), now)

        assertEquals(listOf("Next"), info.upcoming.map { it.title })
    }

    @Test
    fun `buildChannelInfo upcoming is capped at UPCOMING_LIMIT`() {
        val channel = TestFixtures.makeChannel()
        val entries = (0 until GuideViewModel.UPCOMING_LIMIT + 5).map { i ->
            TestFixtures.makeEPGEntry(
                title = "Show $i",
                start = now + (i + 1) * 1000L,
                end = now + (i + 2) * 1000L,
            )
        }

        val info = GuideViewModel.buildChannelInfo(channel, entries, now)

        assertEquals(GuideViewModel.UPCOMING_LIMIT, info.upcoming.size)
    }

    @Test
    fun `buildChannelInfo with no entries returns null current and empty upcoming`() {
        val channel = TestFixtures.makeChannel()

        val info = GuideViewModel.buildChannelInfo(channel, emptyList(), now)

        assertNull(info.current)
        assertEquals(emptyList<Any>(), info.upcoming)
    }

    // parity-t68.28: next/previous must use the group that was tapped, not a lookup by channel.group.
    @Test
    fun `playChannel hands the player the tapped group's channels`() {
        val accountManager = mockk<AccountManager> {
            every { isLoading } returns MutableStateFlow(false)
            every { error } returns MutableStateFlow(null)
            every { groupsWithCustom } returns MutableStateFlow(emptyList())
            every { epgEntries } returns MutableStateFlow(emptyMap())
            every { loadError } returns MutableStateFlow(null)
            every { groupChannelCounts } returns MutableStateFlow(emptyMap())
        }
        val player = mockk<VLCPlayerWrapper>(relaxed = true)
        val viewModel = GuideViewModel(accountManager, player)
        val a = TestFixtures.makeChannel(id = "a", group = "News")
        val b = TestFixtures.makeChannel(id = "b", group = "News")
        val tapped = listOf(a, b) // e.g. a By Provider group whose name differs from channel.group

        viewModel.playChannel(b, tapped)

        verify { player.setChannelList(tapped) }
        verify { player.play(b) }
    }

    // beads_adagio-b4ud: the whole-guide rebuild runs off the main thread and gives the same rows.
    @Test
    fun `groups are built off the main thread with the same rows`() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val channel = TestFixtures.makeChannel(id = "a", group = "News", epgChannelID = "epg1")
            val airing = TestFixtures.makeEPGEntry(channelID = "epg1", title = "Now", start = 0, end = Long.MAX_VALUE)
            val readOn = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
            val epg = object : AbstractMap<String, List<EPGEntry>>() {
                override val entries get() = mapOf("epg1" to listOf(airing)).entries.also {
                    readOn += Thread.currentThread()
                }
            }
            val accountManager = mockk<AccountManager> {
                every { isLoading } returns MutableStateFlow(false)
                every { groupsWithCustom } returns MutableStateFlow(listOf(ChannelGroup("News", listOf(channel))))
                every { epgEntries } returns MutableStateFlow(epg)
                every { loadError } returns MutableStateFlow(null)
                every { groupChannelCounts } returns MutableStateFlow(emptyMap())
            }
            val viewModel = GuideViewModel(accountManager, mockk(relaxed = true))

            val groups = runBlocking { withTimeout(10_000) { viewModel.groups.first { it.isNotEmpty() } } }

            assertEquals(listOf(GuideGroup("News", listOf(GuideChannelInfo(channel, airing, emptyList())))), groups)
            assertTrue("read on the test thread", readOn.isNotEmpty() && Thread.currentThread() !in readOn)
            viewModel.viewModelScope.cancel()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
