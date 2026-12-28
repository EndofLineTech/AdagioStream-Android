package com.adagiostream.android.ui.screens.m3us

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.ui.screens.accounts.AccountsErrorText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.error
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyM3UsScreen(
    onPlaylistClick: (String) -> Unit,
    onEditAccount: (String) -> Unit,
    viewModel: MyM3UsViewModel = hiltViewModel(),
) {
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val m3uAccounts by viewModel.m3uAccounts.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()
    val isEmpty by viewModel.isEmpty.collectAsStateWithLifecycle()
    // Saveable, so a rotation keeps an open dialog (z1na); the playlist by id, read from the stored list.
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var renameTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    val renameTarget = playlists.find { it.id == renameTargetId }
    // Nothing is deleted until confirmed, as on iOS (parity-ve8).
    var deleteTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    val deleteTarget = playlists.find { it.id == deleteTargetId }
    // While a dialog that saves is open, its failure shows in it alone (z1na).
    val shownError = errorMessage.takeIf { !showCreateDialog && renameTarget == null }
    var deleteAccountTarget by remember { mutableStateOf<Account?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Custom M3Us") })
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreateDialog = true }) {
                Icon(Icons.Default.Add, contentDescription = "Create playlist")
            }
        },
    ) { padding ->
        if (isEmpty) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.AutoMirrored.Filled.PlaylistPlay,
                        contentDescription = null,
                        modifier = Modifier.height(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("No Playlists", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "Tap + to create a custom playlist or add an M3U.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    shownError?.let { AccountsErrorText(it, Modifier.padding(16.dp)) }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                shownError?.let {
                    item(key = "error_message") {
                        AccountsErrorText(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                }
                if (m3uAccounts.isNotEmpty()) {
                    item(key = "header_accounts") { SectionHeader("M3U Accounts") }
                    itemsIndexed(m3uAccounts, key = { _, a -> a.id }) { _, account ->
                        M3UAccountRow(
                            account = account,
                            onEdit = { onEditAccount(account.id) },
                            onDelete = { deleteAccountTarget = account },
                        )
                    }
                }
                if (playlists.isNotEmpty()) {
                    item(key = "header_playlists") { SectionHeader("Playlists") }
                    itemsIndexed(playlists, key = { _, p -> p.id }) { index, playlist ->
                        PlaylistRow(
                            playlist = playlist,
                            onClick = { onPlaylistClick(playlist.id) },
                            onRename = { renameTargetId = playlist.id },
                            onDelete = { deleteTargetId = playlist.id },
                            onMoveUp = if (index > 0) {
                                { viewModel.movePlaylists(index, index - 1) }
                            } else null,
                            onMoveDown = if (index < playlists.lastIndex) {
                                { viewModel.movePlaylists(index, index + 1) }
                            } else null,
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        TextInputDialog(
            title = "New Playlist",
            label = "Playlist name",
            confirmText = "Create",
            onConfirm = { name -> viewModel.createPlaylist(name) },
            onDismiss = { showCreateDialog = false },
        )
    }

    renameTarget?.let { playlist ->
        TextInputDialog(
            title = "Rename Playlist",
            label = "Playlist name",
            initialValue = playlist.name,
            confirmText = "Rename",
            onConfirm = { name -> viewModel.renamePlaylist(playlist.id, name) },
            onDismiss = { renameTargetId = null },
        )
    }

    deleteTarget?.let { playlist ->
        AlertDialog(
            onDismissRequest = { deleteTargetId = null },
            title = { Text("Delete Playlist") },
            text = {
                Text(
                    "Are you sure you want to delete \"${playlist.name}\"? This can't be undone.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deletePlaylist(playlist.id)
                    deleteTargetId = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargetId = null }) { Text("Cancel") }
            },
        )
    }

    deleteAccountTarget?.let { account ->
        AlertDialog(
            onDismissRequest = { deleteAccountTarget = null },
            title = { Text("Delete Account?") },
            text = {
                Text(
                    "\"${account.name}\" and its channels will be removed.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteAccount(account.id)
                    deleteAccountTarget = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteAccountTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
    )
}

@Composable
private fun M3UAccountRow(
    account: Account,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        onClick = onEdit,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Storage, contentDescription = null)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            ) {
                Text(
                    text = account.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    // MiddleEllipsis matches AccountsScreen — keeps both ends of
                    // hostname-style names readable (beads_adagio-bzx).
                    overflow = TextOverflow.MiddleEllipsis,
                )
                Text(
                    text = "M3U Playlist",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, contentDescription = "Edit ${account.name}")
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "Delete ${account.name}",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun PlaylistRow(
    playlist: CustomPlaylist,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
) {
    var showMenu by remember { mutableStateOf(false) }

    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Filled.PlaylistPlay, contentDescription = null)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            ) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val entryCount = playlist.groups.sumOf { it.entries.size }
                Text(
                    text = "${playlist.groups.size} groups, $entryCount channels",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(Icons.Default.Edit, contentDescription = "Options for ${playlist.name}")
                }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        onClick = { showMenu = false; onRename() },
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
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
                        text = { Text("Delete") },
                        onClick = { showMenu = false; onDelete() },
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                    )
                }
            }
        }
    }
}

/**
 * [onConfirm] answers null once saved, and the dialog closes through [onDismiss]; else why not, and it stays open
 * with what was typed and says so (p624). While that runs it can't be confirmed again, nor closed until the save has
 * run [SAVE_TIMEOUT_MS], so a failure is shown here, the only place it shows while the dialog is open (z1na). Closed
 * after that, a failure goes to [onLateFailure] (70sd); in [onConfirm], [DialogSave.closed] says so.
 */
@Composable
internal fun TextInputDialog(
    title: String,
    label: String,
    initialValue: String = "",
    confirmText: String = "OK",
    onConfirm: suspend DialogSave.(String) -> String?,
    onDismiss: () -> Unit,
    onLateFailure: (String) -> Unit = {},
) {
    var text by rememberSaveable { mutableStateOf(initialValue) }
    val save = rememberSave(onDismiss, onLateFailure)

    AlertDialog(
        onDismissRequest = save.dismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(label) },
                singleLine = true,
                isError = save.error != null,
                supportingText = save.supportingText(),
                modifier = Modifier.fillMaxWidth().then(save.errorSemantics()),
            )
        },
        confirmButton = {
            TextButton(onClick = { save.run { onConfirm(text.trim()) } }, enabled = text.isNotBlank() && !save.busy) {
                Text(confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = save.dismiss, enabled = save.canClose) { Text("Cancel") }
        },
    )
}

/** How long a save may hold its dialog open: after that, Cancel and Back close it again (70sd). */
internal const val SAVE_TIMEOUT_MS = 5_000L

/**
 * A dialog's save: [run] it, and it closes through onDismiss once stored, else shows [error] (p624, z1na). A save
 * that runs past [SAVE_TIMEOUT_MS] lets the dialog close; it goes on, and a failure goes to onLateFailure (70sd).
 * ponytail: a save can only be waited out, not stopped; the manager stores it or undoes it on its own.
 */
internal class DialogSave(
    /** The dialog's: gone with it. */
    private val scope: CoroutineScope,
    /** The save's: not cancelled with the dialog, so a late outcome is still heard. */
    private val saveScope: CoroutineScope,
    errorState: MutableState<String?>,
    private val onDismiss: () -> Unit,
    private val onLateFailure: (String) -> Unit,
) {
    /** Not saveable: a save cut off by a rotation must not leave the dialog stuck. */
    var busy by mutableStateOf(false)
        private set
    private var slow by mutableStateOf(false)
    var error by errorState
        private set
    /** One per save, so the same reason again is a new node, announced again (70sd). */
    private var attempt by mutableIntStateOf(0)
    /** Closed by the user: whatever the save answers now is the screen's, and nothing more is saved from here. */
    var closed = false
        private set

    /** Not while a save runs, so its failure is still shown in the dialog; unless it is slow (70sd). */
    val canClose get() = !busy || slow

    val dismiss = {
        if (canClose) {
            closed = true
            onDismiss()
        }
    }

    fun run(save: suspend DialogSave.() -> String?) {
        // Two taps in one frame, before the button is redrawn as disabled.
        if (busy || closed) return
        busy = true
        slow = false
        error = null
        attempt++
        val timer = scope.launch {
            delay(SAVE_TIMEOUT_MS)
            slow = true
        }
        saveScope.launch {
            val reason = save()
            timer.cancel()
            busy = false
            when {
                // A late success needs nothing; the dialog that is open now, if any, is another one.
                closed -> reason?.let(onLateFailure)
                reason == null -> onDismiss()
                else -> error = reason
            }
        }
    }

    /** The field's supportingText: the reason, as a new node each save so it is announced each time. */
    fun supportingText(): (@Composable () -> Unit)? = error?.let { reason -> { key(attempt) { SaveErrorText(reason) } } }

    /** The reason as the field's error, read instead of M3's "Invalid input" (70sd). */
    fun errorSemantics(): Modifier = error?.let { reason -> Modifier.semantics { error(reason) } } ?: Modifier
}

@Composable
internal fun rememberSave(onDismiss: () -> Unit, onLateFailure: (String) -> Unit = {}): DialogSave {
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    val lateFailure by rememberUpdatedState(onLateFailure)
    // The reason survives a rotation, as what was typed does.
    val error = rememberSaveable { mutableStateOf<String?>(null) }
    return remember {
        DialogSave(scope, CoroutineScope(scope.coroutineContext + Job()), error, { dismiss() }, { lateFailure(it) })
    }
}

/** Why a dialog's save failed, under its field, so what was typed is still there to try again (p624). */
@Composable
internal fun SaveErrorText(message: String) {
    Text(
        text = message,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
