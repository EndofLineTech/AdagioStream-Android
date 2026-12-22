package com.adagiostream.android.service.account

import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.SXMMetadataSource
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.metadata.SXMMetadataService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Talk-channel ad hold through the per-channel poll and the channel-list feed
 * (beads_adagio-ir7.5, iOS parity: SXMAdHoldTests).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountManagerSxmAdHoldTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val group = "SiriusXM"
    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val metadataService = mockk<SXMMetadataService>(relaxed = true)
    private val espn = mockk<ESPNScoreService>(relaxed = true)
    private val customManager = mockk<CustomPlaylistManager> {
        every { playlists } returns MutableStateFlow<List<CustomPlaylist>>(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow<String?>(null)
    }
    private var mappingCallback: (() -> Unit)? = null
    private var now = 1_000_000_000L

    private val talk = TestFixtures.makeChannel(id = "talk", name = "CNBC", group = group)
    private val music = TestFixtures.makeChannel(id = "music", name = "90s on 9", group = group)
    private val segment = TrackMetadata(artist = "Squawk Box", title = "Markets open")
    private val nextSegment = TrackMetadata(artist = "Squawk Box", title = "Fed preview")
    private val song = TrackMetadata(artist = "Ace of Base", title = "The Sign")

    private suspend fun manager(): AccountManager {
        val settings = AppSettings(sxmChannelGroups = setOf(group))
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.Loaded(settings)
        every { persistence.loadSettingsSync() } returns settings
        coEvery { persistence.loadAccounts() } returns emptyList()
        coEvery { persistence.loadFavoriteIds() } returns emptyList()
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        every { espn.gamesByChannel } returns MutableStateFlow(emptyMap())
        every { metadataService.onMappingBuilt = any() } answers { mappingCallback = firstArg() }
        every { metadataService.stationIdForChannel("talk") } returns "cnbc"
        every { metadataService.stationIdForChannel("music") } returns "8206"
        every { metadataService.isNonMusicChannel("talk") } returns true
        every { metadataService.isNonMusicChannel("music") } returns false
        return AccountManager(persistence, OkHttpClient(), metadataService, espn, customManager, io.mockk.mockk(relaxed = true), { io.mockk.mockk(relaxed = true) }).also {
            it.clock = { now }
            it.awaitInitialLoad()
        }
    }

    /**
     * The poll and feed loops never end on their own and share runTest's
     * scheduler, so cancel them before runTest drains it.
     */
    private fun adHoldTest(body: suspend TestScope.(AccountManager) -> Unit) = runTest {
        val manager = manager()
        try {
            body(manager)
        } finally {
            manager.sxmSourceChanged(SXMMetadataSource.XMPLAYLIST)
        }
    }

    /** One poll/feed cycle (both run on a 30s interval). */
    private fun TestScope.tick() {
        now += 30_000L
        advanceTimeBy(30_000L)
        runCurrent()
    }

    // MARK: - Per-channel poll

    @Test
    fun `non-music channel holds its segment through a spot`() = adHoldTest { manager ->
        coEvery { metadataService.getRecentTrack("cnbc") } returnsMany
            listOf(Result.success(segment), Result.success(null))

        manager.startTrackMetadataPolling(talk)
        runCurrent()
        tick()

        assertEquals(segment, manager.trackMetadata.value[talk.name])
    }

    @Test
    fun `music channel clears during a spot`() = adHoldTest { manager ->
        coEvery { metadataService.getRecentTrack("8206") } returnsMany
            listOf(Result.success(song), Result.success(null))

        manager.startTrackMetadataPolling(music)
        runCurrent()
        tick()

        assertNull(manager.trackMetadata.value[music.name])
    }

    @Test
    fun `ad on the first fetch shows nothing`() = adHoldTest { manager ->
        coEvery { metadataService.getRecentTrack("cnbc") } returns Result.success(null)

        manager.startTrackMetadataPolling(talk)
        runCurrent()

        assertNull(manager.trackMetadata.value[talk.name])
    }

    @Test
    fun `ad then a new segment shows the new segment`() = adHoldTest { manager ->
        coEvery { metadataService.getRecentTrack("cnbc") } returnsMany
            listOf(Result.success(segment), Result.success(null), Result.success(nextSegment))

        manager.startTrackMetadataPolling(talk)
        runCurrent()
        tick()
        tick()

        assertEquals(nextSegment, manager.trackMetadata.value[talk.name])
    }

    @Test
    fun `channel change clears the hold`() = adHoldTest { manager ->
        coEvery { metadataService.getRecentTrack("cnbc") } returnsMany
            listOf(Result.success(segment), Result.success(null))
        coEvery { metadataService.getRecentTrack("8206") } returns Result.success(song)

        manager.startTrackMetadataPolling(talk)
        runCurrent()
        manager.startTrackMetadataPolling(music)
        runCurrent()
        // Back to the talk channel inside the hold window, first fetch is an ad.
        manager.startTrackMetadataPolling(talk)
        runCurrent()

        assertNull(manager.trackMetadata.value[talk.name])
    }

    @Test
    fun `poll hold clears once the limit passes`() = adHoldTest { manager ->
        coEvery { metadataService.getRecentTrack("cnbc") } returnsMany
            listOf(Result.success(segment), Result.success(null))

        manager.startTrackMetadataPolling(talk)
        runCurrent()
        tick()
        assertEquals(segment, manager.trackMetadata.value[talk.name])

        now += 15 * 60_000L
        tick()
        assertNull(manager.trackMetadata.value[talk.name])
    }

    @Test
    fun `rejected stream-filename title does not refresh the poll hold`() = adHoldTest { manager ->
        // "stream" matches the fixture URL's filename, so it is rejected — it must
        // not count as a real track and extend the hold (beads_adagio-ir7.7).
        val filename = TrackMetadata(artist = "", title = "stream")
        coEvery { metadataService.getRecentTrack("cnbc") } returnsMany
            listOf(Result.success(segment), Result.success(filename), Result.success(null))

        manager.startTrackMetadataPolling(talk)
        runCurrent()
        now += 15 * 60_000L
        tick() // rejected filename, 15+ min after the segment
        tick() // spot: hold aged from the segment, so it has expired

        assertNull(manager.trackMetadata.value[talk.name])
    }

    // MARK: - Feed

    @Test
    fun `feed holds non-music row and clears music row during a spot`() = adHoldTest { manager ->
        every { metadataService.hasMappedChannels() } returns true
        coEvery { metadataService.getFeed() } returnsMany listOf(
            Result.success(mapOf("talk" to segment, "music" to song)),
            Result.success(emptyMap()),
        )

        mappingCallback?.invoke()
        runCurrent()
        assertEquals(2, manager.feedMetadata.value.size)
        tick()

        assertEquals(mapOf("talk" to segment), manager.feedMetadata.value)
    }

    @Test
    fun `feed hold clears once the limit passes`() = adHoldTest { manager ->
        every { metadataService.hasMappedChannels() } returns true
        coEvery { metadataService.getFeed() } returnsMany listOf(Result.success(mapOf("talk" to segment)), Result.success(emptyMap()))

        mappingCallback?.invoke()
        runCurrent()
        tick()
        assertEquals(segment, manager.feedMetadata.value["talk"])

        now += 15 * 60_000L
        tick()
        assertTrue(manager.feedMetadata.value.isEmpty())
    }

    // MARK: - Feed hold ages by the feed's own row (beads_adagio-ir7.6)

    @Test
    fun `feed does not hold a stale row refreshed only by the poll`() = adHoldTest { manager ->
        every { metadataService.hasMappedChannels() } returns true
        coEvery { metadataService.getFeed() } returnsMany listOf(Result.success(mapOf("talk" to segment)), Result.success(emptyMap()))
        // The poll keeps seeing real segments on the same channel the whole time.
        coEvery { metadataService.getRecentTrack("cnbc") } returns Result.success(nextSegment)

        mappingCallback?.invoke()
        manager.startTrackMetadataPolling(talk)
        runCurrent()
        repeat(31) { tick() } // 15.5 min of feed ad cuts

        assertNull(manager.feedMetadata.value["talk"])
        assertEquals(nextSegment, manager.trackMetadata.value[talk.name])
    }

    @Test
    fun `feed holds a row whose own last-seen is within the limit`() = adHoldTest { manager ->
        every { metadataService.hasMappedChannels() } returns true
        coEvery { metadataService.getFeed() } returnsMany listOf(Result.success(mapOf("talk" to segment)), Result.success(emptyMap()))
        coEvery { metadataService.getRecentTrack("cnbc") } returns Result.success(nextSegment)

        mappingCallback?.invoke()
        manager.startTrackMetadataPolling(talk)
        runCurrent()
        repeat(29) { tick() } // 14.5 min

        assertEquals(segment, manager.feedMetadata.value["talk"])
    }

    // MARK: - Stale feed rows on failure (beads_adagio-ir7.7)

    @Test
    fun `single feed failure within the limit keeps rows`() = adHoldTest { manager ->
        every { metadataService.hasMappedChannels() } returns true
        coEvery { metadataService.getFeed() } returnsMany listOf(
            Result.success(mapOf("talk" to segment, "music" to song)),
            Result.failure(Exception("HTTP 503")),
        )

        mappingCallback?.invoke()
        runCurrent()
        tick()

        assertEquals(mapOf("talk" to segment, "music" to song), manager.feedMetadata.value)
    }

    @Test
    fun `failing feed drops rows once they pass the limit`() = adHoldTest { manager ->
        every { metadataService.hasMappedChannels() } returns true
        coEvery { metadataService.getFeed() } returnsMany listOf(
            Result.success(mapOf("talk" to segment, "music" to song)),
            Result.failure(Exception("HTTP 503")),
        )

        mappingCallback?.invoke()
        runCurrent()
        repeat(29) { tick() } // 14.5 min of failures: rows survive
        assertEquals(2, manager.feedMetadata.value.size)
        repeat(2) { tick() } // past 15 min
        assertTrue(manager.feedMetadata.value.isEmpty())
    }
}
