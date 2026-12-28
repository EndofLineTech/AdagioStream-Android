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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

    /** As iOS edit mode (aeie). Answers null once stored, else why not. */
    suspend fun moveGroups(from: Int, to: Int): String? = playlistManager.moveGroups(from, to, playlistId).await()

    /**
     * The order a drag shows, from its start until its one save on drop has landed (iOS stores a drag in one onMove).
     * A playlists update during the drag does not reset it; one after the drag does.
     */
    private val dragged = MutableStateFlow<List<CustomPlaylistGroup>?>(null)
    private var dragging = false

    /** The groups to show: the stored ones, or a drag's. */
    val groups: StateFlow<List<CustomPlaylistGroup>> = combine(playlist, dragged) { p, d -> d ?: p?.groups.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), playlist.value?.groups.orEmpty())

    init {
        // [playlist], not the manager's list: cleared once what is shown holds the stored order, so it doesn't flash back.
        viewModelScope.launch { playlist.collect { if (!dragging) dragged.value = null } }
    }

    fun startDrag() {
        dragging = true
        if (dragged.value == null) dragged.value = playlist.value?.groups
    }

    /** Moves [fromId] to [toId]'s place, within their own group only (as iOS); shown, not stored. */
    fun dragEntry(fromId: Any, toId: Any) {
        dragged.update { groups ->
            groups?.map { g ->
                val from = g.entries.indexOfFirst { it.id == fromId }
                val to = g.entries.indexOfFirst { it.id == toId }
                if (from < 0 || to < 0) g else g.copy(entries = g.entries.toMutableList().apply { add(to, removeAt(from)) })
            }
        }
    }

    /** Stores the dragged order of [groupId] by entry ID. A failure shows the stored order again. */
    fun endDrag(groupId: String) {
        dragging = false
        val ids = dragged.value?.find { it.id == groupId }?.entries?.map { it.id } ?: return
        if (ids == playlist.value?.groups?.find { it.id == groupId }?.entries?.map { it.id }) {
            dragged.value = null
            return
        }
        val before = playlistManager.playlists.value
        viewModelScope.launch {
            val error = playlistManager.orderEntries(ids, groupId, playlistId).await()
            // Stored: the update clears the drag (init). Failed, or nothing stored (the group deleted meanwhile): no
            // update comes, so clear it here. Either way not a drag started since.
            if (!dragging && (error != null || playlistManager.playlists.value === before)) dragged.value = null
        }
    }

    /** TalkBack's Move Up / Move Down: [entryId] one place to [to] in its group, stored at once by ID. */
    fun moveEntry(entryId: String, to: Int, groupId: String) {
        val ids = groups.value.find { it.id == groupId }?.entries?.map { it.id }?.toMutableList() ?: return
        val from = ids.indexOf(entryId)
        if (from < 0 || to !in ids.indices) return
        ids.add(to, ids.removeAt(from))
        playlistManager.orderEntries(ids, groupId, playlistId)
    }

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
