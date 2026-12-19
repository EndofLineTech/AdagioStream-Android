package com.adagiostream.android.service.playlist

import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.util.DebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CustomPlaylistManager @Inject constructor(
    private val persistenceService: PersistenceService,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _playlists = MutableStateFlow<List<CustomPlaylist>>(emptyList())
    val playlists: StateFlow<List<CustomPlaylist>> = _playlists.asStateFlow()
    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private val _saveError = MutableStateFlow<String?>(null)
    /** The last change that could not be stored, and so was undone. */
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    /** As last loaded or saved. */
    private var stored = emptyList<CustomPlaylist>()

    init {
        loadPlaylists()
    }

    private fun loadPlaylists() {
        _isLoaded.value = false
        _loadError.value = null
        scope.launch {
            try {
                persistenceService.loadCustomPlaylistsResult()
                    .onSuccess {
                        _playlists.value = it
                        stored = it
                    }
                    .onFailure { _loadError.value = "Custom channel groups could not be loaded." }
            } finally {
                _isLoaded.value = true
            }
        }
    }

    fun retryLoad() {
        if (!_isLoaded.value) return
        loadPlaylists()
    }

    private fun persist() {
        scope.launch {
            val updated = _playlists.value
            try {
                persistenceService.saveCustomPlaylists(updated)
                stored = updated
                _saveError.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Without the cause, which can quote an address.
                DebugLogger.log("Could not save playlists", DebugLogger.Category.GENERAL)
                _playlists.value = stored
                _saveError.value = "Could not save your playlists."
            }
        }
    }

    private inline fun mutate(block: MutableList<CustomPlaylist>.() -> Unit) {
        val list = _playlists.value.toMutableList()
        list.block()
        _playlists.value = list
        persist()
    }

    // Playlist operations

    fun createPlaylist(name: String): CustomPlaylist {
        val playlist = CustomPlaylist(name = name)
        mutate { add(playlist) }
        return playlist
    }

    fun renamePlaylist(playlistId: String, name: String) {
        mutate {
            val i = indexOfFirst { it.id == playlistId }
            if (i >= 0) this[i] = this[i].copy(name = name, updatedAt = System.currentTimeMillis())
        }
    }

    fun deletePlaylist(playlistId: String) {
        mutate { removeAll { it.id == playlistId } }
    }

    fun movePlaylists(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        mutate {
            val item = removeAt(fromIndex)
            add(toIndex, item)
        }
    }

    fun resetAll() {
        _playlists.value = emptyList()
        stored = emptyList()
        _saveError.value = null
        _loadError.value = null
    }

    // Group operations

    fun addGroup(name: String, playlistId: String): CustomPlaylistGroup? {
        val group = CustomPlaylistGroup(name = name)
        mutate {
            val i = indexOfFirst { it.id == playlistId }
            if (i >= 0) {
                val playlist = this[i]
                this[i] = playlist.copy(
                    groups = playlist.groups + group,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        return group
    }

    fun renameGroup(groupId: String, name: String, playlistId: String) {
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.map {
                if (it.id == groupId) it.copy(name = name) else it
            })
        }
    }

    fun deleteGroup(groupId: String, playlistId: String) {
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.filter { it.id != groupId })
        }
    }

    fun moveGroups(fromIndex: Int, toIndex: Int, playlistId: String) {
        if (fromIndex == toIndex) return
        mutatePlaylist(playlistId) { playlist ->
            val groups = playlist.groups.toMutableList()
            val item = groups.removeAt(fromIndex)
            groups.add(toIndex, item)
            playlist.copy(groups = groups)
        }
    }

    // Entry operations

    fun addEntry(entry: CustomPlaylistEntry, groupId: String, playlistId: String) {
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.map { group ->
                if (group.id == groupId) group.copy(entries = group.entries + entry) else group
            })
        }
    }

    fun removeEntry(entryId: String, groupId: String, playlistId: String) {
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.map { group ->
                if (group.id == groupId) group.copy(entries = group.entries.filter { it.id != entryId }) else group
            })
        }
    }

    fun moveEntries(fromIndex: Int, toIndex: Int, groupId: String, playlistId: String) {
        if (fromIndex == toIndex) return
        mutatePlaylist(playlistId) { playlist ->
            playlist.copy(groups = playlist.groups.map { group ->
                if (group.id == groupId) {
                    val entries = group.entries.toMutableList()
                    val item = entries.removeAt(fromIndex)
                    entries.add(toIndex, item)
                    group.copy(entries = entries)
                } else group
            })
        }
    }

    // Convenience

    fun addChannel(channel: Channel, groupId: String, playlistId: String) {
        addEntry(CustomPlaylistEntry(channel), groupId, playlistId)
    }

    // M3U Export

    fun exportAsM3U(playlistId: String): String {
        val playlist = _playlists.value.find { it.id == playlistId } ?: return ""
        val sb = StringBuilder("#EXTM3U\n")
        for (group in playlist.groups) {
            for (entry in group.entries) {
                val logo = entry.logoURL?.let { " tvg-logo=\"${sanitizeM3UAttribute(it)}\"" } ?: ""
                sb.append("#EXTINF:-1$logo group-title=\"${sanitizeM3UAttribute(group.name)}\",${sanitizeM3UValue(entry.name)}\n")
                sb.append("${sanitizeM3UValue(entry.streamURL)}\n")
            }
        }
        return sb.toString()
    }

    private fun sanitizeM3UAttribute(value: String): String =
        value.replace("\"", "").replace("\n", " ").replace("\r", " ")

    private fun sanitizeM3UValue(value: String): String =
        value.replace("\n", " ").replace("\r", " ")

    // Internal helper

    private inline fun mutatePlaylist(playlistId: String, transform: (CustomPlaylist) -> CustomPlaylist) {
        mutate {
            val i = indexOfFirst { it.id == playlistId }
            if (i >= 0) this[i] = transform(this[i]).copy(updatedAt = System.currentTimeMillis())
        }
    }
}
