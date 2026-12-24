package com.adagiostream.android.ui.screens.accounts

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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading

@Composable
fun AccountsScreen(
    onAddAccount: () -> Unit,
    onEditAccount: (String) -> Unit,
    onBack: (() -> Unit)? = null,
    viewModel: AccountsViewModel = hiltViewModel(),
) {
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val accountsError by viewModel.accountsError.collectAsStateWithLifecycle()
    val pendingDelete by viewModel.pendingDelete.collectAsStateWithLifecycle()
    val offersStartOver by viewModel.offersStartOver.collectAsStateWithLifecycle()
    val confirmingStartOver by viewModel.confirmingStartOver.collectAsStateWithLifecycle()

    if (confirmingStartOver) {
        AlertDialog(
            onDismissRequest = viewModel::cancelStartOver,
            title = { Text("Start over with accounts only?") },
            text = { Text(START_OVER_MESSAGE, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = viewModel::confirmStartOver) {
                    Text("Start Over", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelStartOver) { Text("Cancel") }
            },
        )
    }

    pendingDelete?.let { account ->
        AlertDialog(
            onDismissRequest = viewModel::cancelDelete,
            title = { Text("Delete Account?") },
            text = { Text(deleteAccountMessage(account), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = viewModel::confirmDelete) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelDelete) { Text("Cancel") }
            },
        )
    }

    Scaffold(
        floatingActionButton = {
            FloatingActionButton(onClick = onAddAccount) {
                Icon(Icons.Default.Add, contentDescription = "Add Account")
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                    Text(
                        text = "Accounts",
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                IconButton(onClick = { viewModel.reload() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Reload")
                }
            }

            accountsError?.let { AccountsErrorText(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            if (offersStartOver) {
                TextButton(onClick = viewModel::requestStartOver, modifier = Modifier.padding(horizontal = 4.dp)) {
                    Text("Start over with accounts only")
                }
            }

            // With an error above, an empty list does not mean there are no accounts.
            if (accounts.isEmpty() && accountsError == null) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No accounts configured",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Tap + to add an account",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(accounts, key = { it.id }) { account ->
                        AccountCard(
                            account = account,
                            onEdit = { onEditAccount(account.id) },
                            onDelete = { viewModel.requestDelete(account) },
                            onToggleEnabled = { viewModel.toggleAccountEnabled(account.id) },
                        )
                    }
                    if (accounts.isNotEmpty()) item {
                        Text(
                            text = "Tap the pencil icon to edit an account. Tap the trash icon to delete.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AccountsErrorText(message: String, modifier: Modifier = Modifier) {
    Text(
        text = message,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** parity-t68.67: the old accounts file is kept as a copy, but nothing reads it, so they are added again. */
internal const val START_OVER_MESSAGE = "Your saved accounts will be removed, and you can add them again. " +
    "Your favorites, loved songs, playlists, settings and downloads stay."

/** Deleting an ABS account also removes its downloads (beads_adagio-295 PO decision), so say so. */
internal fun deleteAccountMessage(account: Account): String =
    if (account.type is AccountType.Audiobookshelf) {
        "\"${account.name}\" will be removed. Its downloaded audiobooks and podcast episodes will also be removed from this device."
    } else {
        "\"${account.name}\" will be removed."
    }

@Composable
private fun AccountCard(
    account: Account,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleEnabled: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .alpha(if (account.isEnabled) 1f else 0.5f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Switch(
                checked = account.isEnabled,
                onCheckedChange = { onToggleEnabled() },
                modifier = Modifier.semantics { contentDescription = "Enable ${account.name}" },
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            ) {
                Text(
                    text = account.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    // Middle ellipsis keeps both ends of hostname-style names
                    // readable, e.g. "navidrome.end…line.tech" (beads_adagio-bzx).
                    overflow = TextOverflow.MiddleEllipsis,
                )
                Text(
                    text = when (account.type) {
                        is AccountType.M3U -> "M3U Playlist"
                        is AccountType.XtreamCodes -> "Xtream Codes"
                        is AccountType.Subsonic -> "Navidrome / Subsonic"
                        is AccountType.Audiobookshelf -> "Audiobookshelf"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onEdit) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "Edit ${account.name}",
                )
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
