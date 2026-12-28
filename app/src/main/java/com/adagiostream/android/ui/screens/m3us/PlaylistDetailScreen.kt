package com.adagiostream.android.ui.screens.m3us

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.ui.components.RetryableAsyncImage
import com.adagiostream.android.ui.components.reorderActions
import com.adagiostream.android.ui.screens.accounts.AccountsErrorText
import com.adagiostream.android.util.UrlSanitizer
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistDetailScreen(
    onBack: () -> Unit,
    viewModel: PlaylistDetailViewModel = hiltViewModel(),
) {
    val playlist by viewModel.playlist.collectAsStateWithLifecycle()
    val saveError by viewModel.saveError.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Saveable, so a rotation keeps an open dialog (z1na); groups by id, read from the stored playlist.
    var showAddGroupDialog by rememberSaveable { mutableStateOf(false) }
    var addEntryToGroupId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameGroupTargetId by rememberSaveable { mutableStateOf<String?>(null) }

    val currentPlaylist = playlist
    if (currentPlaylist == null) {
        onBack()
        return
    }
    val addEntryToGroup = currentPlaylist.groups.find { it.id == addEntryToGroupId }
    val renameGroupTarget = currentPlaylist.groups.find { it.id == renameGroupTargetId }
    // Nothing is deleted until confirmed, as on iOS (parity-ve8).
    var deleteGroupTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    val deleteGroupTarget = currentPlaylist.groups.find { it.id == deleteGroupTargetId }
    // While a dialog that saves is open, its failure shows in it alone (z1na).
    val shownError = saveError.takeIf { !showAddGroupDialog && addEntryToGroup == null && renameGroupTarget == null }
    // Shown at once while a drag stores each step, as Favorites; put back if a step could not be stored (aeie).
    var groups by remember(currentPlaylist.groups) { mutableStateOf(currentPlaylist.groups) }
    val scope = rememberCoroutineScope()
    fun moveEntry(groupId: String, from: Int, to: Int) {
        groups = groups.map { g ->
            if (g.id == groupId) g.copy(entries = g.entries.toMutableList().apply { add(to, removeAt(from)) }) else g
        }
        scope.launch { if (viewModel.moveEntries(from, to, groupId) != null) viewModel.playlist.value?.let { groups = it.groups } }
    }
    val lazyListState = rememberLazyListState()
    // Entries move within their own group only, as on iOS.
    val reorderState = rememberReorderableLazyListState(lazyListState) { from, to ->
        val group = groups.find { g -> g.entries.any { it.id == from.key } } ?: return@rememberReorderableLazyListState
        val toIndex = group.entries.indexOfFirst { it.id == to.key }
        if (toIndex >= 0) moveEntry(group.id, group.entries.indexOfFirst { it.id == from.key }, toIndex)
    }
    // A file with a login goes to another app only after Share here (parity-ycn).
    var showShareLoginsDialog by rememberSaveable { mutableStateOf(false) }
    fun share(m3u: String) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/x-mpegurl"
            putExtra(Intent.EXTRA_TEXT, m3u)
            putExtra(Intent.EXTRA_SUBJECT, "${currentPlaylist.name}.m3u")
        }
        context.startActivity(Intent.createChooser(shareIntent, "Share Playlist"))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(currentPlaylist.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showAddGroupDialog = true }) {
                        Icon(Icons.Default.CreateNewFolder, contentDescription = "Add group")
                    }
                    IconButton(onClick = {
                        // The file checked is the one shared, so none with a login gets past the dialog.
                        val m3u = viewModel.exportAsM3U()
                        if (CustomPlaylistManager.m3uHoldsLogin(m3u)) showShareLoginsDialog = true else share(m3u)
                    }) {
                        Icon(Icons.Default.Share, contentDescription = "Share as M3U")
                    }
                },
            )
        },
    ) { padding ->
        if (currentPlaylist.groups.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    shownError?.let { AccountsErrorText(it, Modifier.padding(16.dp)) }
                    Text("No groups yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(onClick = { showAddGroupDialog = true }) {
                        Icon(Icons.Default.CreateNewFolder, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Add Group")
                    }
                }
            }
        } else {
            LazyColumn(
                state = lazyListState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                shownError?.let {
                    item(key = "save_error") {
                        AccountsErrorText(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                }
                groups.forEachIndexed { groupIndex, group ->
                    item(key = "header_${group.id}") {
                        // As the playlists on My M3Us: Move Up / Move Down in the group's menu.
                        fun moveTo(to: Int) { scope.launch { viewModel.moveGroups(groupIndex, to) } }
                        GroupHeader(
                            group = group,
                            onAddEntry = { addEntryToGroupId = group.id },
                            onRename = { renameGroupTargetId = group.id },
                            onDelete = { deleteGroupTargetId = group.id },
                            onMoveUp = if (groupIndex > 0) { { moveTo(groupIndex - 1) } } else null,
                            onMoveDown = if (groupIndex < groups.lastIndex) { { moveTo(groupIndex + 1) } } else null,
                        )
                    }
                    itemsIndexed(group.entries, key = { _, e -> e.id }) { index, entry ->
                        ReorderableItem(reorderState, key = entry.id) {
                            EntryRow(
                                entry = entry,
                                onPlay = { viewModel.playEntry(entry) },
                                onDelete = { viewModel.removeEntry(entry.id, group.id) },
                                handle = Modifier.draggableHandle(),
                                modifier = Modifier.reorderActions(index, group.entries.lastIndex, { from, to ->
                                    moveEntry(group.id, from, to)
                                }),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddGroupDialog) {
        TextInputDialog(
            title = "New Group",
            label = "Group name",
            confirmText = "Create",
            onConfirm = { name -> viewModel.addGroup(name) },
            onDismiss = { showAddGroupDialog = false },
        )
    }

    renameGroupTarget?.let { group ->
        TextInputDialog(
            title = "Rename Group",
            label = "Group name",
            initialValue = group.name,
            confirmText = "Rename",
            onConfirm = { name -> viewModel.renameGroup(group.id, name) },
            onDismiss = { renameGroupTargetId = null },
        )
    }

    deleteGroupTarget?.let { group ->
        AlertDialog(
            onDismissRequest = { deleteGroupTargetId = null },
            title = { Text("Delete Group") },
            text = {
                Text(
                    "Are you sure you want to delete \"${group.name}\"? Its channels will be removed.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteGroup(group.id)
                    deleteGroupTargetId = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteGroupTargetId = null }) { Text("Cancel") }
            },
        )
    }

    if (showShareLoginsDialog) {
        AlertDialog(
            onDismissRequest = { showShareLoginsDialog = false },
            title = { Text("Share with Logins?") },
            text = { Text("This file includes your login for these streams. Only share it with people you trust.") },
            confirmButton = {
                TextButton(onClick = {
                    showShareLoginsDialog = false
                    share(viewModel.exportAsM3U())
                }) { Text("Share") }
            },
            dismissButton = {
                TextButton(onClick = { showShareLoginsDialog = false }) { Text("Cancel") }
            },
        )
    }

    addEntryToGroup?.let { group ->
        AddManualEntryDialog(
            groupName = group.name,
            onConfirm = { name, url, logoUrl -> viewModel.addManualEntry(name, url, logoUrl, group.id) },
            onDismiss = { addEntryToGroupId = null },
        )
    }
}

@Composable
private fun GroupHeader(
    group: CustomPlaylistGroup,
    onAddEntry: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
) {
    var showMenu by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = group.name,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        Text(
            text = "${group.entries.size}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = onAddEntry) {
            Icon(Icons.Default.Add, contentDescription = "Add stream to ${group.name}", modifier = Modifier.size(20.dp))
        }
        Box {
            IconButton(onClick = { showMenu = true }) {
                Icon(Icons.Default.Edit, contentDescription = "Options for ${group.name}", modifier = Modifier.size(20.dp))
            }
            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                DropdownMenuItem(
                    text = { Text("Rename") },
                    onClick = { showMenu = false; onRename() },
                )
                if (onMoveUp != null) {
                    DropdownMenuItem(
                        text = { Text("Move Up") },
                        onClick = { showMenu = false; onMoveUp() },
                        leadingIcon = { Icon(Icons.Default.KeyboardArrowUp, contentDescription = null) },
                    )
                }
                if (onMoveDown != null) {
                    DropdownMenuItem(
                        text = { Text("Move Down") },
                        onClick = { showMenu = false; onMoveDown() },
                        leadingIcon = { Icon(Icons.Default.KeyboardArrowDown, contentDescription = null) },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Delete Group") },
                    onClick = { showMenu = false; onDelete() },
                )
            }
        }
    }
}

@Composable
private fun EntryRow(
    entry: CustomPlaylistEntry,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
    /** Drags the row; TalkBack gets Move Up / Move Down on the row ([modifier]) instead. */
    handle: Modifier,
    modifier: Modifier,
) {
    Card(
        onClick = onPlay,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {}, modifier = handle.clearAndSetSemantics { }) {
                Icon(Icons.Default.DragHandle, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (entry.logoURL != null) {
                RetryableAsyncImage(
                    model = entry.logoURL,
                    contentDescription = null, // the name is read from the row
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    Icons.Default.Radio,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            ) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // The host alone: the full address can carry a user name, password or token (q0vo, matches iOS).
                UrlSanitizer.host(entry.streamURL)?.let { host ->
                    Text(
                        text = host,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // Visible, but never spoken (matches iOS).
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Remove ${entry.name}", modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** As [TextInputDialog]: closes once saved, else keeps every field and says why (p624, z1na, 70sd). */
@Composable
private fun AddManualEntryDialog(
    groupName: String,
    onConfirm: suspend (name: String, url: String, logoUrl: String?) -> String?,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var logoUrl by rememberSaveable { mutableStateOf("") }
    val save = rememberSave(onDismiss)

    AlertDialog(
        onDismissRequest = save.dismiss,
        title = { Text("Add Stream to $groupName") },
        text = {
            Column {
                // ponytail: the reason goes under the first field alone, so it is shown and spoken once.
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Stream name") },
                    singleLine = true,
                    isError = save.error != null,
                    supportingText = save.supportingText(),
                    modifier = Modifier.fillMaxWidth().then(save.errorSemantics()),
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Stream URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = logoUrl,
                    onValueChange = { logoUrl = it },
                    label = { Text("Logo URL (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { save.run { onConfirm(name.trim(), url.trim(), logoUrl.trim().ifBlank { null }) } },
                enabled = name.isNotBlank() && url.isNotBlank() && !save.busy,
            ) {
                Text("Add")
            }
        },
        dismissButton = {
            TextButton(onClick = save.dismiss, enabled = save.canClose) { Text("Cancel") }
        },
    )
}
