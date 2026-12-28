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
        fromFavorites: Boolean = false,
        groups: List<ChannelGroup> = byAccount,
        channels: List<Channel> = all,
        playlists: List<CustomPlaylist> = emptyList(),
    ) = channelListFor(channel, fromFavorites, groups, channels, playlists)

    // parity-t68.39: by account or source, a list mixes real groups, so channel.group is the wrong filter.
    @Test
    fun `next and previous use the list the channel is shown in, in its order`() {
        assertEquals(listOf(news, jazz), queue(jazz))
        assertEquals(listOf(rock), queue(rock))
    }

    @Test
    fun `a channel in a hidden group keeps its own group`() {
        assertEquals(listOf(jazz, rock), queue(jazz, groups = listOf(ChannelGroup("Talk", listOf(news)))))
    }

    @Test
    fun `favorites are the list only when tapped there and still one`() {
        val starred = rock.copy(isFavorite = true)
        val channels = listOf(jazz, news, starred)
        assertEquals(listOf(starred), queue(starred, fromFavorites = true, channels = channels))
        assertEquals(listOf(rock), queue(starred, channels = channels))
        assertEquals(listOf(news, jazz), queue(jazz, fromFavorites = true, channels = channels))
    }

    @Test
    fun `a custom playlist entry uses the group it is in`() {
        fun group(id: String) = CustomPlaylistGroup(id, id, listOf(CustomPlaylistEntry(id = "e$id", name = id, streamURL = "http://$id")))
        val playlist = CustomPlaylist("p", "Mine", listOf(group("1"), group("2")), 0, 0)
        assertEquals(listOf("e2"), queue(playlist.groups[1].entries[0].asChannel("2"), playlists = listOf(playlist)).map { it.id })
    }

    // beads_adagio-aoq
    private fun lists(
        groups: List<ChannelGroup>,
        channels: List<Channel> = all,
        playlists: List<CustomPlaylist> = emptyList(),
    ) = carLists(groups, channels.filter { it.isFavorite }, playlists)

    @Test
    fun `hiding channels refreshes the open list they were in`() {
        val hidden = listOf(ChannelGroup("Account A", listOf(news)), ChannelGroup("Account B", listOf(rock)))
        assertEquals(mapOf("Account A" to 1), changedLists(lists(byAccount), lists(hidden)) - ROOT_ID)
    }

    @Test
    fun `swapping what is hidden refreshes even when every count stays the same`() {
        val a = listOf(ChannelGroup("Account A", listOf(jazz)))
        val b = listOf(ChannelGroup("Account A", listOf(news)))
        assertEquals(mapOf("Account A" to 1), changedLists(lists(a), lists(b)))
    }

    @Test
    fun `a list that went away is refreshed as empty, with the root`() {
        val changed = changedLists(lists(byAccount), lists(byAccount.take(1)))
        assertEquals(setOf(ROOT_ID, "Account B"), changed.keys)
        assertEquals(0, changed["Account B"])
    }

    @Test
    fun `a new favorite refreshes favorites and not the group it is in`() {
        val starred = news.copy(isFavorite = true)
        val groups = listOf(ChannelGroup("Account A", listOf(starred, jazz)), byAccount[1])
        assertEquals(mapOf(FAVORITES_ID to 1), changedLists(lists(byAccount), lists(groups, listOf(jazz, starred, rock))) - ROOT_ID)
    }

    @Test
    fun `an edited custom playlist refreshes its lists`() {
        val entry = CustomPlaylistEntry(id = "e", name = "One", streamURL = "http://one")
        val playlist = CustomPlaylist("p", "Mine", listOf(CustomPlaylistGroup("g", "G", listOf(entry))), 0, 0)
        val renamed = playlist.copy(groups = listOf(playlist.groups[0].copy(entries = listOf(entry.copy(name = "Two")))))
        assertEquals(
            setOf("custom_playlist_p", "custom_group_g"),
            changedLists(lists(byAccount, playlists = listOf(playlist)), lists(byAccount, playlists = listOf(renamed))).keys,
        )
    }

    @Test
    fun `the same content again refreshes nothing`() {
        assertEquals(emptyMap<String, Int>(), changedLists(lists(byAccount), lists(byAccount.map { it.copy() }, all.map { it.copy() })))
    }

    // beads_adagio-mg1w: a play request never reaches into another account by name.
    private val alicesNews = Channel(id = "acct-alice:7", name = "News", streamURL = "http://a.example/7", group = "Talk", accountId = "acct-alice")
    private val bobsNews = Channel(id = "acct-bob:7", name = "News", streamURL = "http://b.example/7", group = "Talk", accountId = "acct-bob")
    private val myCam = CustomPlaylistEntry(id = "entry-1", name = "News", streamURL = "http://c.example/1").asChannel("Mine")
    private val pool = listOf(alicesNews, bobsNews, myCam)

    @Test
    fun `an unknown id plays nothing, whatever its name`() {
        assertEquals(null, requestedChannel("acct-carol:7", pool))
        assertEquals(null, requestedChannel("7", pool))
        assertEquals(null, requestedChannel("${FAVORITE_ITEM_PREFIX}acct-carol:7", pool))
        assertEquals(null, requestedChannel("", pool))
    }

    @Test
    fun `an id plays that channel only`() {
        assertEquals(bobsNews, requestedChannel("acct-bob:7", pool))
        assertEquals(alicesNews, requestedChannel("${FAVORITE_ITEM_PREFIX}acct-alice:7", pool))
        assertEquals(myCam, requestedChannel("entry-1", pool))
    }

    // rko5: a group name or message row title is shown as a hash; our own ids stay readable.
    @Test
    fun `browseIdForLog hides names and keeps our own ids`() {
        for (id in listOf(ROOT_ID, FAVORITES_ID, DOWNLOADS_ID, "${CUSTOM_PLAYLIST_PREFIX}p1", "${CUSTOM_GROUP_PREFIX}g1",
            MusicAutoMediaMapper.MUSIC_ROOT_ID, "${MusicAutoMediaMapper.MUSIC_ALBUM_PREFIX}a1",
            AudiobookAutoMediaMapper.AUDIOBOOKS_ROOT_ID, "${PodcastAutoMediaMapper.PODCAST_SHOW_PREFIX}s1",
        )) assertEquals(id, browseIdForLog(id))
        val hidden = browseIdForLog("Alice's Sports")
        assertEquals(hidden, browseIdForLog("Alice's Sports"))
        assertEquals(false, "Alice" in hidden)
        assertEquals(true, hidden.startsWith("#"))
        // fgnl: a favourite row holds a channel ID, never logged.
        val favorite = browseIdForLog("${FAVORITE_ITEM_PREFIX}acct:c3e50abc-d4d8-36ec-8bc0-86344c6b30a0")
        assertEquals(false, "c3e50abc" in favorite || "acct" in favorite)
        assertEquals(true, favorite.startsWith("$FAVORITE_ITEM_PREFIX#"))
    }
}
