package com.adagiostream.android.service.player

import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup

internal const val ROOT_ID = "root"
internal const val FAVORITES_ID = "favorites"
/** The car's offline list of downloaded books and episodes (beads_adagio-97s8). */
internal const val DOWNLOADS_ID = "downloads"
internal const val CUSTOM_PLAYLIST_PREFIX = "custom_playlist_"
internal const val CUSTOM_GROUP_PREFIX = "custom_group_"

/**
 * Starts the id of a channel's row in Favorites. Any other row has the channel's own id, and each channel is
 * in only one other list, so the id alone says which list was tapped. Remembering the last list loaded
 * can't: the car loads lists nobody opened, and loads open ones again on a refresh.
 */
internal const val FAVORITE_ITEM_PREFIX = "favorites/"

/**
 * [id] for the debug log: our own browse ids as they are, anything else (an IPTV group name, a message row's
 * title) as a hash, so the same name still reads the same across lines (rko5).
 * ponytail: String.hashCode, enough to tell rows apart, not a secret; a group named like our ids shows as it is.
 */
internal fun browseIdForLog(id: String): String =
    if (id == ROOT_ID || id == FAVORITES_ID || id == DOWNLOADS_ID || id.startsWith(CUSTOM_PLAYLIST_PREFIX) || id.startsWith(CUSTOM_GROUP_PREFIX) ||
        id.startsWith(FAVORITE_ITEM_PREFIX) || MusicAutoMediaMapper.isMusicId(id) || AudiobookAutoMediaMapper.isAudiobookId(id) ||
        PodcastAutoMediaMapper.isPodcastId(id)
    ) {
        // fgnl: a Favorites row holds a channel ID, which is never logged.
        if (id.startsWith(FAVORITE_ITEM_PREFIX)) FAVORITE_ITEM_PREFIX + "#%08x".format(id.hashCode()) else id
    } else "#%08x".format(id.hashCode())

/**
 * The list next and previous step through once [channel] is chosen: favorites when tapped there, else the
 * one it is shown in, whatever the grouping (parity-t68.39).
 */
internal fun channelListFor(
    channel: Channel,
    fromFavorites: Boolean,
    groups: List<ChannelGroup>,
    channels: List<Channel>,
    playlists: List<CustomPlaylist>,
    favorites: List<Channel> = channels.filter { it.isFavorite },
): List<Channel> {
    fun List<Channel>.hasChannel() = any { it.id == channel.id }
    return favorites.takeIf { fromFavorites && it.hasChannel() }
        ?: playlists.flatMap { it.groups }.map { it.asChannels() }.find { it.hasChannel() }
        ?: groups.map { it.channels }.find { it.hasChannel() }
        ?: channels.filter { it.group == channel.group } // in a hidden group
}

private fun CustomPlaylistGroup.asChannels() = entries.map { it.asChannel(name) }

/**
 * What each radio list in the car shows, by the id it is browsed under (beads_adagio-aoq). The second line
 * of a channel (song, score, programme) is left out: it has its own, slower refresh. [groups] are
 * AccountManager.carGroups, [favorites] AccountManager.favoriteChannels.
 */
internal fun carLists(
    groups: List<ChannelGroup>,
    favorites: List<Channel>,
    playlists: List<CustomPlaylist>,
): Map<String, List<Any>> = buildMap {
    // The car doesn't mark favorites, so a new one must not refresh the group it is in.
    fun shown(list: List<Channel>) = list.map { it.copy(isFavorite = false) }
    groups.forEach { put(it.name, shown(it.channels)) }
    playlists.forEach { playlist ->
        playlist.groups.forEach { put("$CUSTOM_GROUP_PREFIX${it.id}", it.asChannels()) }
        // As onGetChildren: one group opens straight onto its entries.
        put(
            "$CUSTOM_PLAYLIST_PREFIX${playlist.id}",
            playlist.groups.singleOrNull()?.asChannels() ?: playlist.groups.filter { it.entries.isNotEmpty() },
        )
    }
    put(FAVORITES_ID, shown(favorites))
    // As onGetChildren's root, in CarPlay's order: Favorites, groups, playlists.
    put(
        ROOT_ID,
        listOf(favorites.size) +
            groups.map { it.name to it.channels.size } +
            playlists.map { playlist -> Triple(playlist.id, playlist.name, playlist.groups.sumOf { it.entries.size }) },
    )
}

/** The lists that differ between [old] and [new], with their new size: 0 for one that went away. */
internal fun changedLists(old: Map<String, List<Any>>, new: Map<String, List<Any>>): Map<String, Int> =
    (old.keys + new.keys).filter { old[it] != new[it] }.associateWith { new[it]?.size ?: 0 }

/**
 * The channel a play request asks for, by id only (beads_adagio-mg1w): ids carry their account
 * ("<accountId>:<id>"), and a name would reach into another account's channel of the same name.
 * As on CarPlay, which plays a channel by its id and provider, never by name.
 */
internal fun requestedChannel(mediaId: String, channels: List<Channel>, channelId: (String) -> String = { it }): Channel? =
    savedChannel(mediaId.removePrefix(FAVORITE_ITEM_PREFIX), channels, channelId)

/**
 * beads_adagio-fgnl: the channel of a [saved] ID, which may have been read before the channel-ID migration renamed
 * it; [channelId] is AccountManager.channelId.
 */
internal fun savedChannel(saved: String, channels: List<Channel>, channelId: (String) -> String): Channel? {
    val id = channelId(saved)
    return channels.find { it.id == id }
}
