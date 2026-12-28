package com.adagiostream.android.service.player

import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.model.epgKey
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Regression guard for the Play Store crash (beads_adagio-un5):
 * "Empty playlist only allowed in STATE_IDLE or STATE_ENDED". VLC can report
 * Playing while the session has no content (no channel, no queue); any
 * session command then forces SimpleBasePlayer to build state, which used
 * to throw. getState must coerce to STATE_IDLE instead.
 */
@RunWith(RobolectricTestRunner::class)
class VLCSessionPlayerTest {

    /** beads_adagio-abrl: the wrapper outlives the player; its flows must not keep updating a dead one. */
    @Test
    fun `a player that stops watching lets go of the wrapper's flows`() {
        val state = MutableStateFlow<PlaybackState>(PlaybackState.Playing)
        val player = VLCSessionPlayer(TestFixtures.vlcWrapper(playbackState = state))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, state.subscriptionCount.value)

        player.stopWatching()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, state.subscriptionCount.value)
    }

    /** beads_adagio-51j8: a Media3 controller's play comes after the items it set; a pause ends the wait for it. */
    @Test
    fun `only the play right after a set that found nothing is ignored`() {
        val wrapper = TestFixtures.vlcWrapper(playbackState = MutableStateFlow(PlaybackState.Paused))
        val player = VLCSessionPlayer(wrapper)
        shadowOf(Looper.getMainLooper()).idle()
        val gone = androidx.media3.common.MediaItem.Builder().setMediaId("gone").build()

        player.ignoresPlay = true
        player.setMediaItems(listOf(gone))
        player.ignoresPlay = false
        player.pause()
        player.play()
        io.mockk.verify(exactly = 1) { wrapper.resume() }
    }

    /** A player whose last set found nothing; [state] is the wrapper's. */
    private fun waitingToIgnorePlay(state: MutableStateFlow<PlaybackState>): Pair<VLCSessionPlayer, VLCPlayerWrapper> {
        val wrapper = TestFixtures.vlcWrapper(playbackState = state)
        val player = VLCSessionPlayer(wrapper)
        shadowOf(Looper.getMainLooper()).idle()
        player.ignoresPlay = true
        player.setMediaItems(listOf(androidx.media3.common.MediaItem.Builder().setMediaId("gone").build()))
        player.ignoresPlay = false
        return player to wrapper
    }

    /** beads_adagio-51j8 (PR #122 review): the phone plays straight through the wrapper, not the session. */
    @Test
    fun `a play from the phone ends the wait to ignore a play`() {
        val state = MutableStateFlow<PlaybackState>(PlaybackState.Paused)
        val (player, wrapper) = waitingToIgnorePlay(state)
        state.value = PlaybackState.Playing
        shadowOf(Looper.getMainLooper()).idle()
        state.value = PlaybackState.Paused
        shadowOf(Looper.getMainLooper()).idle()
        player.play()
        io.mockk.verify(exactly = 1) { wrapper.resume() }
    }

    /** beads_adagio-51j8 (PR #122 review) */
    @Test
    fun `a stop or a skip ends the wait to ignore a play`() {
        val (stopped, stoppedWrapper) = waitingToIgnorePlay(MutableStateFlow(PlaybackState.Paused))
        stopped.stop()
        stopped.play()
        io.mockk.verify(exactly = 1) { stoppedWrapper.resume() }

        val (skipped, skippedWrapper) = waitingToIgnorePlay(MutableStateFlow(PlaybackState.Paused))
        skipped.seekToNext()
        skipped.play()
        io.mockk.verify(exactly = 1) { skippedWrapper.resume() }
    }

    /** beads_adagio-51j8 (PR #122 review): a set that found something is a new request. */
    @Test
    fun `a set that found something ends the wait to ignore a play`() {
        val (player, wrapper) = waitingToIgnorePlay(MutableStateFlow(PlaybackState.Paused))
        player.setMediaItems(listOf(androidx.media3.common.MediaItem.Builder().setMediaId("a:1").build()))
        player.play()
        io.mockk.verify(exactly = 1) { wrapper.resume() }
    }

    @Test
    fun `playing state with no content reports IDLE instead of crashing`() {
        val wrapper = TestFixtures.vlcWrapper(
            playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
        )

        val player = VLCSessionPlayer(wrapper)
        // Run the Main-dispatcher collectors so currentPlaybackState becomes READY.
        shadowOf(Looper.getMainLooper()).idle()

        // Collector sanity: Playing must have propagated (playWhenReady true).
        assertEquals(true, player.playWhenReady)
        // Reading playbackState forces SimpleBasePlayer to build State —
        // pre-fix this threw IllegalArgumentException.
        assertEquals(Player.STATE_IDLE, player.playbackState)
    }

    /**
     * Regression guard for GH#9 (beads_adagio-268): two channels sharing an id
     * (same tvg-id via SXM matching) used to produce duplicate MediaItemData
     * UIDs — "Duplicate MediaItemData UID in playlist".
     */
    @Test
    fun `duplicate channel ids build a valid playlist instead of crashing`() {
        val dupA = Channel(id = "sxm-1", name = "The Highway", streamURL = "http://a", group = "SXM")
        val dupB = Channel(id = "sxm-1", name = "The Highway", streamURL = "http://b", group = "SXM")
        val wrapper = TestFixtures.vlcWrapper(
            playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
            currentChannel = MutableStateFlow<Channel?>(dupA),
            channelList = MutableStateFlow(listOf(dupA, dupB)),
        )

        val player = VLCSessionPlayer(wrapper)
        shadowOf(Looper.getMainLooper()).idle()

        // Forcing state build used to throw IllegalArgumentException.
        assertEquals(Player.STATE_READY, player.playbackState)
        assertEquals(2, player.mediaItemCount)
    }

    /** Twenty thousand stations, on every metadata and time-shift update. */
    @Test
    fun `the list is built again only when the channels change`() {
        val stations = List(3) { Channel(id = "c$it", name = "C$it", streamURL = "http://$it", group = "G") }
        val current = MutableStateFlow<Channel?>(stations[0])
        val list = MutableStateFlow(stations)
        val player = VLCSessionPlayer(TestFixtures.vlcWrapper(
            playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
            currentChannel = current,
            channelList = list,
        ))
        shadowOf(Looper.getMainLooper()).idle()
        val before = player.getMediaItemAt(2)

        current.value = stations[1]
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, player.currentMediaItemIndex)
        assertSame(before, player.getMediaItemAt(2))
        assertEquals(listOf("C0", "C1", "C2"), (0..2).map { player.getMediaItemAt(it).mediaMetadata.title.toString() })

        list.value = stations.drop(1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("c1", "c2"), (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
    }

    @Test
    fun `a station that is no longer in the list shows itself, not the first one`() {
        val stations = List(3) { Channel(id = "c$it", name = "C$it", streamURL = "http://$it", group = "G") }
        val player = VLCSessionPlayer(TestFixtures.vlcWrapper(
            playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
            currentChannel = MutableStateFlow<Channel?>(stations[0]),
            channelList = MutableStateFlow(stations.drop(1)),
        ))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("c0", player.currentMediaItem?.mediaId)
    }

    /**
     * beads_adagio-ir7.3 (port of iOS evf): a playback Error reaches the media
     * session as a PlaybackException carrying the message, so Android Auto and
     * the notification can show it. Same error is signalled once; a different
     * one replaces it; any non-Error state (every play start) clears it.
     */
    @Test
    fun `playback error is surfaced once, replaced by a new error, and cleared on play`() {
        val book = PlaybackSource.Audiobook("book-1", "Book", null, "Ch 1", 3600.0, null)
        val state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        val source = MutableStateFlow<PlaybackSource?>(book)
        val wrapper = TestFixtures.vlcWrapper(playbackSource = source, playbackState = state)
        val player = VLCSessionPlayer(wrapper)
        val errors = mutableListOf<PlaybackException?>()
        player.addListener(object : Player.Listener {
            override fun onPlayerErrorChanged(error: PlaybackException?) { errors += error }
        })
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(player.playerError)

        state.value = PlaybackState.Error("This stream couldn't be played.")
        shadowOf(Looper.getMainLooper()).idle()
        val first = player.playerError
        assertEquals("This stream couldn't be played.", first?.message)

        // Unrelated invalidation (metadata, source tick) must not re-signal it.
        source.value = book.copy(chapterTitle = "Ch 2")
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(first, player.playerError)

        state.value = PlaybackState.Error("Playback error")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Playback error", player.playerError?.message)

        state.value = PlaybackState.Buffering
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(player.playerError)

        assertEquals(listOf("This stream couldn't be played.", "Playback error", null), errors.map { it?.message })
    }

    @Test
    fun `session error mapping keeps the same exception for the same message`() {
        val prev = sessionPlayerError(null, PlaybackState.Error("a"))
        assertEquals("a", prev?.message)
        assertSame(prev, sessionPlayerError(prev, PlaybackState.Error("a")))
        assertEquals("b", sessionPlayerError(prev, PlaybackState.Error("b"))?.message)
        assertNull(sessionPlayerError(prev, PlaybackState.Buffering))
        assertNull(sessionPlayerError(prev, PlaybackState.Playing))
    }

    /** beads_adagio-6ir §7: the car / lock-screen subtitle carries the delay; the title stays what's airing. */
    @Test
    fun `behind live, the session subtitle is the status line, in 5 s steps while paused`() {
        val channel = Channel(id = "a", name = "Jazz FM", streamURL = "http://a", group = "Jazz")
        val state = MutableStateFlow<PlaybackState>(PlaybackState.Playing)
        val shift = MutableStateFlow<TimeShiftStatus?>(null)
        val wrapper = TestFixtures.vlcWrapper(
            playbackSource = MutableStateFlow(PlaybackSource.Radio(channel)),
            playbackState = state,
            timeShiftStatus = shift,
            currentChannel = MutableStateFlow<Channel?>(channel),
            channelList = MutableStateFlow(listOf(channel)),
        )
        val player = VLCSessionPlayer(wrapper)
        fun subtitle(): String {
            shadowOf(Looper.getMainLooper()).idle()
            return player.mediaMetadata.artist.toString()
        }
        assertEquals("Jazz", subtitle())
        state.value = PlaybackState.Paused
        assertEquals("Paused", subtitle())
        shift.value = TimeShiftStatus(TimeShiftStatus.Mode.Paused, 48_000)
        assertEquals("Paused \u00B7 0:45 saved", subtitle())
        state.value = PlaybackState.CatchingUp
        shift.value = TimeShiftStatus(TimeShiftStatus.Mode.Behind, 80_000)
        assertEquals("1:20 behind live", subtitle())
        assertEquals("Jazz FM", player.mediaMetadata.title.toString())
        assertEquals(true, player.playWhenReady)
    }

    /** parity-7ur: while a station connects with nothing to show, the subtitle says so, as on iOS. */
    @Test
    fun `a connecting station's subtitle is Loading, then its group`() {
        val channel = Channel(id = "a", name = "Jazz FM", streamURL = "http://a", group = "Jazz")
        val state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        val wrapper = TestFixtures.vlcWrapper(
            playbackSource = MutableStateFlow(PlaybackSource.Radio(channel)),
            playbackState = state,
            currentChannel = MutableStateFlow<Channel?>(channel),
            channelList = MutableStateFlow(listOf(channel)),
        )
        val player = VLCSessionPlayer(wrapper)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Loading...", player.mediaMetadata.artist.toString())
        assertEquals("Jazz FM", player.mediaMetadata.title.toString())
        state.value = PlaybackState.Playing
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Jazz", player.mediaMetadata.artist.toString())
    }

    /** parity-1yf: as on iOS, the lock screen shows chapter / author / book; with no chapter the title is the book. */
    @Test
    fun `a book's session title is the chapter, artist the author, album the book`() {
        val source = MutableStateFlow<PlaybackSource?>(PlaybackSource.Audiobook("b", "Book", "Author", "Ch 1", 3600.0, null))
        val player = VLCSessionPlayer(TestFixtures.vlcWrapper(playbackSource = source, playbackState = MutableStateFlow(PlaybackState.Playing)))
        fun shown(): List<String?> {
            shadowOf(Looper.getMainLooper()).idle()
            val m = player.mediaMetadata
            return listOf(m.title, m.artist, m.albumTitle).map { it?.toString() }
        }
        assertEquals(listOf("Ch 1", "Author", "Book"), shown())
        source.value = PlaybackSource.Audiobook("b", "Book", "Author", null, 3600.0, null)
        assertEquals(listOf("Book", "Author", "Book"), shown())
        // A podcast episode: the episode is the "book", the show the artist (the coordinator fills it so).
        source.value = PlaybackSource.Audiobook("show", "Episode 1", "The Show", null, 3600.0, null, episodeId = "e1")
        assertEquals(listOf("Episode 1", "The Show", "Episode 1"), shown())
    }

    /** parity-gyw: a book cut off is paused, not failed; the car and lock screen say why in the subtitle. */
    @Test
    fun `a paused book's reason is the session subtitle, with no player error`() {
        val book = PlaybackSource.Audiobook("b", "Book", "Author", "Ch 1", 3600.0, null)
        val message = MutableStateFlow<String?>(null)
        val wrapper = TestFixtures.vlcWrapper(
            playbackSource = MutableStateFlow(book),
            playbackState = MutableStateFlow(PlaybackState.Paused),
            pausedMessage = message,
        )
        val player = VLCSessionPlayer(wrapper)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Author", player.mediaMetadata.artist.toString())
        message.value = "Lost"
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Lost", player.mediaMetadata.artist.toString())
        assertEquals("Ch 1", player.mediaMetadata.title.toString())
        message.value = null
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Author", player.mediaMetadata.artist.toString())
        assertNull(player.playerError)
        assertEquals(Player.STATE_READY, player.playbackState)
        assertEquals(false, player.playWhenReady)
    }

    /** beads_adagio-uwh: the stream id stands in for a missing guide id, as in Live and the Guide. */
    @Test
    fun `the session title is the programme of a channel without a guide id`() {
        val channel = Channel(id = "x:7", name = "Jazz FM", streamURL = "http://a", group = "Jazz", xtreamStreamId = 7, accountId = "x")
        val now = System.currentTimeMillis()
        val show = EPGEntry("stream:7", "Late Night Jazz", null, now - 60_000, now + 600_000)
        val accounts = mockk<AccountManager>(relaxed = true) {
            every { epgEntries } returns MutableStateFlow(mapOf(channel.epgKey() to listOf(show)))
            every { trackMetadata } returns MutableStateFlow(emptyMap())
            every { appSettings } returns MutableStateFlow(AppSettings())
        }
        val wrapper = TestFixtures.vlcWrapper(
            playbackSource = MutableStateFlow(PlaybackSource.Radio(channel)),
            playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
            currentChannel = MutableStateFlow<Channel?>(channel),
            channelList = MutableStateFlow(listOf(channel)),
        )
        val player = VLCSessionPlayer(wrapper, accountManager = accounts)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Late Night Jazz", player.mediaMetadata.title.toString())
        assertEquals("Jazz FM", player.mediaMetadata.artist.toString())
    }

    /** beads_adagio-ang7 (parity-6kw): as iOS NowPlayingInfo, SiriusXM, then scores, then the stream's own title, then the guide. */
    @Test
    fun `the session shows the stream's title over the guide, and SiriusXM over both`() {
        val channel = Channel(id = "x:7", name = "Jazz FM", streamURL = "http://a", group = "Jazz", xtreamStreamId = 7, accountId = "x")
        val now = System.currentTimeMillis()
        val show = EPGEntry("stream:7", "Late Night Jazz", null, now - 60_000, now + 600_000)
        val tracks = MutableStateFlow<Map<String, TrackMetadata>>(emptyMap())
        val accounts = mockk<AccountManager>(relaxed = true) {
            every { epgEntries } returns MutableStateFlow(mapOf(channel.epgKey() to listOf(show)))
            every { trackMetadata } returns tracks
            every { appSettings } returns MutableStateFlow(AppSettings())
        }
        val streamTitle = MutableStateFlow<StreamTitle?>(StreamTitle("Song", "Artist"))
        val player = VLCSessionPlayer(
            TestFixtures.vlcWrapper(
                playbackSource = MutableStateFlow(PlaybackSource.Radio(channel)),
                playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
                currentChannel = MutableStateFlow<Channel?>(channel),
                channelList = MutableStateFlow(listOf(channel)),
                streamTitle = streamTitle,
            ),
            accountManager = accounts,
        )
        fun shown(): Pair<String, String> {
            shadowOf(Looper.getMainLooper()).idle()
            return player.mediaMetadata.title.toString() to player.mediaMetadata.artist.toString()
        }
        assertEquals("Song" to "Artist", shown())
        streamTitle.value = StreamTitle("Show", null)
        assertEquals("the station stands in for a missing artist", "Show" to "Jazz FM", shown())
        tracks.value = mapOf(channel.name to TrackMetadata(title = "SXM Song", artist = "SXM Artist"))
        assertEquals("SXM Song" to "SXM Artist", shown())
        tracks.value = emptyMap()
        streamTitle.value = null
        assertEquals("Late Night Jazz" to "Jazz FM", shown())
    }

    /** beads_adagio-b1va: the system logs the session's cover address, and every controller gets it. */
    @Test
    fun `no cover address in the session has a login`() {
        val logo = "http://h/live/user/secret/1.png"
        val channel = Channel(id = "a", name = "Jazz FM", streamURL = "http://a", group = "Jazz", logoURL = logo)
        val album = mapOf(channel.name to TrackMetadata(title = "T", artist = "A", albumArtURL = "http://h/cover?token=secret"))
        val music = mockk<MusicPlaybackCoordinator>(relaxed = true) {
            every { nowPlayingArtworkUrl } returns MutableStateFlow("http://h/rest/getCoverArt.view?u=me&t=secret&s=salt&id=1")
            every { nowPlayingAlbumTitle } returns MutableStateFlow(null)
        }
        fun cover(source: PlaybackSource, channel: Channel?, tracks: Map<String, TrackMetadata> = emptyMap()): String {
            val accounts = mockk<AccountManager>(relaxed = true) {
                every { epgEntries } returns MutableStateFlow(emptyMap())
                every { trackMetadata } returns MutableStateFlow(tracks)
                every { appSettings } returns MutableStateFlow(AppSettings())
            }
            val wrapper = TestFixtures.vlcWrapper(
                playbackSource = MutableStateFlow(source),
                playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Playing),
                currentChannel = MutableStateFlow(channel),
                channelList = MutableStateFlow(listOfNotNull(channel)),
            )
            val player = VLCSessionPlayer(wrapper, music, accounts)
            shadowOf(Looper.getMainLooper()).idle()
            return player.mediaMetadata.artworkUri.toString()
        }
        val book = PlaybackSource.Audiobook("b", "Book", null, null, 60.0, "http://h/api/items/b/cover?token=secret")
        val covers = listOf(
            cover(book, null),
            cover(PlaybackSource.Library(TestFixtures.makeTracks(1), 0), null),
            cover(PlaybackSource.Radio(channel), channel),
            cover(PlaybackSource.Radio(channel), channel, album),
        )
        covers.forEach { assertTrue(it, it.startsWith("content://")) }
        assertEquals(4, covers.toSet().size)
        // beads_adagio-hnkk: a downloaded book's cover, a file of the app, too; the car can't read the file.
        val downloaded = cover(book.copy(coverUrl = "file:/data/me/secret/abs_b_cover.webp"), null)
        assertTrue(downloaded, downloaded.startsWith("content://${CoverProvider.AUTHORITY}/"))
        // beads_adagio-pk4n B8: album art that gets no address gives the channel's logo, not no cover.
        for (art in listOf("ftp://h/art.png", "file:///sdcard/art.png")) {
            val noArt = mapOf(channel.name to TrackMetadata(title = "T", artist = "A", albumArtURL = art))
            assertEquals(art, cover(PlaybackSource.Radio(channel), channel), cover(PlaybackSource.Radio(channel), channel, noArt))
        }
    }

    /** beads_adagio-sb7a: the notification and lock screen show Pause while a station connects, as a tap pauses. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun `the notification button matches the app's in every state`() {
        val channel = Channel(id = "a", name = "Jazz FM", streamURL = "http://a", group = "Jazz")
        val state = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
        val player = VLCSessionPlayer(
            TestFixtures.vlcWrapper(
                playbackSource = MutableStateFlow(PlaybackSource.Radio(channel)),
                playbackState = state,
                currentChannel = MutableStateFlow<Channel?>(channel),
                channelList = MutableStateFlow(listOf(channel)),
            ),
        )
        val states = listOf(
            PlaybackState.Buffering, PlaybackState.Playing, PlaybackState.CatchingUp,
            PlaybackState.Paused, PlaybackState.Idle, PlaybackState.Error("e"),
        )
        for (s in states) {
            state.value = s
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("$s", PlaybackContract.buttonPauses(s), !androidx.media3.common.util.Util.shouldShowPlayButton(player))
        }
        state.value = PlaybackState.Buffering
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, androidx.media3.common.util.Util.shouldShowPlayButton(player))
    }
}
