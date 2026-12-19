package com.adagiostream.android.service.player

import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup

internal const val ROOT_ID = "root"
internal const val FAVORITES_ID = "favorites"
internal const val CUSTOM_PLAYLIST_PREFIX = "custom_playlist_"
internal const val CUSTOM_GROUP_PREFIX = "custom_group_"

/**
 * The list next and previous step through once [channel] is chosen in the car, where [browsedId] is the
 * list last asked for. That one only counts if the channel is in it: the car also loads lists nobody opened.
 * Otherwise it is the list the channel is shown in, whatever the grouping (parity-t68.39).
 */
internal fun channelListFor(
    channel: Channel,
    browsedId: String?,
    groups: List<ChannelGroup>,
    channels: List<Channel>,
    playlists: List<CustomPlaylist>,
): List<Channel> {
    fun List<Channel>.hasChannel() = any { it.id == channel.id }
    val favorites = channels.filter { it.isFavorite }
    val browsed = when {
        browsedId == null -> null
        browsedId == FAVORITES_ID -> favorites
        browsedId.startsWith(CUSTOM_PLAYLIST_PREFIX) ->
            playlists.find { it.id == browsedId.removePrefix(CUSTOM_PLAYLIST_PREFIX) }?.groups?.flatMap { it.asChannels() }
        browsedId.startsWith(CUSTOM_GROUP_PREFIX) ->
            playlists.flatMap { it.groups }.find { it.id == browsedId.removePrefix(CUSTOM_GROUP_PREFIX) }?.asChannels()
        else -> groups.find { it.name == browsedId }?.channels
    }
    return browsed?.takeIf { it.hasChannel() }
        ?: favorites.takeIf { browsedId != null && it.hasChannel() }
        ?: playlists.map { list -> list.groups.flatMap { it.asChannels() } }.find { it.hasChannel() }
        ?: groups.map { it.channels }.find { it.hasChannel() }
        ?: channels.filter { it.group == channel.group } // in a hidden group
}

private fun CustomPlaylistGroup.asChannels() = entries.map { it.asChannel(name) }
