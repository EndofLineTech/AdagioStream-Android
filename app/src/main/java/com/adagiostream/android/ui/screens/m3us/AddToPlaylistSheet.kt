package com.adagiostream.android.ui.screens.m3us

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToPlaylistSheet(
    channel: Channel,
    playlistManager: CustomPlaylistManager,
    playlists: List<CustomPlaylist>,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // By id, read from the stored list, so a group added here shows up.
    var selectedId by remember { mutableStateOf<String?>(null) }
    val selectedPlaylist = playlists.find { it.id == selectedId }
    var showCreatePlaylist by remember { mutableStateOf(false) }
    var showCreateGroup by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // ponytail: as on the share-in screen, taps are blocked while a local save runs, with no spinner.
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    /** Goes on only once [save] is stored; else says so and stays open (deuc.2). */
    fun whenSaved(save: () -> Deferred<String?>, then: () -> Unit) {
        // Two taps in one frame, before the list is redrawn as disabled (z1na).
        if (busy) return
        busy = true
        error = null
        scope.launch {
            // The manager's reason for this save: also why, when the stored playlists can't be read (deuc.1).
            error = save().await()
            busy = false
            if (error == null) then()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Text(
                text = "Add \"${channel.name}\" to playlist",
                style = MaterialTheme.typography.titleMedium,
            )
            // While a dialog that saves is open, its failure shows in it alone (z1na).
            error?.takeIf { !showCreatePlaylist && !showCreateGroup }?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Spacer(modifier = Modifier.height(16.dp))

            val playlist = selectedPlaylist
            if (playlist == null) {
                // Step 1: Pick a playlist
                Text("Select playlist:", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn {
                    items(playlists) { p ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) { selectedId = p.id }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.AutoMirrored.Filled.PlaylistPlay, contentDescription = null)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(p.name, modifier = Modifier.weight(1f))
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) { showCreatePlaylist = true }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("New Playlist", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            } else {
                // Step 2: Pick a group
                Text("Select group in \"${playlist.name}\":", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = { selectedId = null }, enabled = !busy) {
                    Text("< Back to playlists", modifier = Modifier.semantics { contentDescription = "Back to playlists" })
                }
                LazyColumn {
                    items(playlist.groups) { group ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) {
                                    whenSaved({ playlistManager.addChannel(channel, group.id, playlist.id) }, onDismiss)
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(group.name, modifier = Modifier.weight(1f))
                            Text(
                                "${group.entries.size}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) { showCreateGroup = true }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text("New Group", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (showCreatePlaylist) {
        TextInputDialog(
            title = "New Playlist",
            label = "Playlist name",
            confirmText = "Create",
            // Waits for the save, so a failure keeps the typed name in the dialog (z1na).
            onConfirm = { name ->
                val created = CustomPlaylist(name = name)
                playlistManager.addPlaylist(created).await().also {
                    // Not once closed: the screen may have moved on (70sd).
                    if (it == null && !closed) {
                        selectedId = created.id
                        error = null
                    }
                }
            },
            onDismiss = { showCreatePlaylist = false },
            onLateFailure = { error = it },
        )
    }

    if (showCreateGroup) {
        val playlist = selectedPlaylist
        if (playlist != null) {
            TextInputDialog(
                title = "New Group",
                label = "Group name",
                confirmText = "Create",
                // The group first, so a failure keeps the typed name in the dialog. Once it is stored the dialog
                // closes and the channel is added as from the list, so a retry can't add the group twice (z1na).
                onConfirm = { name ->
                    val group = CustomPlaylistGroup(name = name)
                    val failure = playlistManager.addGroup(group, playlist.id).await()
                    // Not once closed: the add was given up with it (70sd).
                    if (failure == null && !closed) whenSaved({ playlistManager.addChannel(channel, group.id, playlist.id) }, onDismiss)
                    failure
                },
                onDismiss = { showCreateGroup = false },
                onLateFailure = { error = it },
            )
        }
    }
}
