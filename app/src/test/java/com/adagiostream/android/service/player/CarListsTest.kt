package com.adagiostream.android.service.player

import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.testutil.TestFixtures.makeChannel
import org.junit.Assert.assertEquals
import org.junit.Test

class CarListsTest {
    private val jazz = makeChannel(id = "1", name = "Jazz", group = "Music")
    private val news = makeChannel(id = "2", name = "News", group = "Talk")
    private val rock = makeChannel(id = "3", name = "Rock", group = "Music")

    private val all = listOf(jazz, news, rock)
    private val byAccount = listOf(ChannelGroup("Account A", listOf(news, jazz)), ChannelGroup("Account B", listOf(rock)))

    private fun queue(
        channel: Channel,
        browsedId: String?,
        groups: List<ChannelGroup> = byAccount,
        channels: List<Channel> = all,
        playlists: List<CustomPlaylist> = emptyList(),
    ) = channelListFor(channel, browsedId, groups, channels, playlists)

    // parity-t68.39: by account or source, a list mixes real groups, so channel.group is the wrong filter.
    @Test
    fun `next and previous use the list the channel is shown in, in its order`() {
        for (browsedId in listOf(null, "Account A", "Account B", "music_root")) {
            assertEquals(browsedId, listOf(news, jazz), queue(jazz, browsedId))
            assertEquals(browsedId, listOf(rock), queue(rock, browsedId))
        }
    }

    @Test
    fun `a channel in a hidden group keeps its own group`() {
        assertEquals(listOf(jazz, rock), queue(jazz, null, groups = listOf(ChannelGroup("Talk", listOf(news)))))
    }

    @Test
    fun `favorites count when browsed, and not for a channel that isn't one`() {
        val starred = rock.copy(isFavorite = true)
        val channels = listOf(jazz, news, starred)
        assertEquals(listOf(starred), queue(starred, FAVORITES_ID, channels = channels))
        assertEquals(listOf(news, jazz), queue(jazz, FAVORITES_ID, channels = channels))
    }

    @Test
    fun `a custom playlist or group counts when the channel is in it`() {
        fun group(id: String) = CustomPlaylistGroup(id, id, listOf(CustomPlaylistEntry(id = "e$id", name = id, streamURL = "http://$id")))
        val playlist = CustomPlaylist("p", "Mine", listOf(group("1"), group("2")), 0, 0)
        val entry = playlist.groups[1].entries[0].asChannel("2")
        fun ids(channel: Channel, browsedId: String) = queue(channel, browsedId, playlists = listOf(playlist)).map { it.id }
        assertEquals(listOf("e1", "e2"), ids(entry, "custom_playlist_p"))
        assertEquals(listOf("e2"), ids(entry, "custom_group_2"))
        assertEquals(listOf("e1", "e2"), ids(entry, "Account A"))
        assertEquals(listOf("2", "1"), ids(jazz, "custom_playlist_p"))
    }
}
