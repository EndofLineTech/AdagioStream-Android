package com.adagiostream.android.ui.screens.m3us

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.player.VLCPlayerWrapper
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class PlaylistDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val playlistManager: CustomPlaylistManager,
    private val vlcPlayer: VLCPlayerWrapper,
) : ViewModel() {

    val playlistId: String = savedStateHandle["playlistId"] ?: ""

    val playlist: StateFlow<CustomPlaylist?> = playlistManager.playlists
        .map { list -> list.find { it.id == playlistId } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = playlistManager.playlists.value.find { it.id == playlistId },
        )

    /** A change made here that could not be saved, shown here (deuc.2). */
    val saveError: StateFlow<String?> = playlistManager.saveError

    /** These answer null once stored, else why not (p624). */
    suspend fun addGroup(name: String): String? =
        playlistManager.addGroup(CustomPlaylistGroup(name = name), playlistId).await()
    suspend fun renameGroup(groupId: String, name: String): String? =
        playlistManager.renameGroup(groupId, name, playlistId).await()
    fun deleteGroup(groupId: String) = playlistManager.deleteGroup(groupId, playlistId)

    suspend fun addManualEntry(name: String, url: String, logoUrl: String?, groupId: String): String? {
        val entry = CustomPlaylistEntry(
            name = name,
            streamURL = url.trim(),
            logoURL = logoUrl?.trim()?.ifEmpty { null },
        )
        return playlistManager.addEntry(entry, groupId, playlistId).await()
    }

    fun removeEntry(entryId: String, groupId: String) = playlistManager.removeEntry(entryId, groupId, playlistId)

    /** Reorders, as iOS edit mode (aeie). These answer null once stored, else why not. */
    suspend fun moveGroups(from: Int, to: Int): String? = playlistManager.moveGroups(from, to, playlistId).await()
    suspend fun moveEntries(from: Int, to: Int, groupId: String): String? =
        playlistManager.moveEntries(from, to, groupId, playlistId).await()

    fun playEntry(entry: CustomPlaylistEntry) {
        val groupName = playlist.value?.groups?.find { group -> group.entries.any { it.id == entry.id } }?.name ?: "Custom"
        val channel = entry.asChannel(groupName)
        // Build channel list from all entries in the playlist for next/prev
        val allChannels = playlist.value?.groups?.flatMap { g -> g.entries.map { it.asChannel(g.name) } } ?: listOf(channel)
        vlcPlayer.setChannelList(allChannels)
        vlcPlayer.play(channel)
    }

    fun exportAsM3U(): String = playlistManager.exportAsM3U(playlistId)
}
